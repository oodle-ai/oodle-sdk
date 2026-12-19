// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.HttpInfo;
import ai.oodle.sdk.mcp.InboundMessage;
import ai.oodle.sdk.mcp.ServerCore;
import ai.oodle.sdk.mcp.SessionState;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * The server hook for the session transports of the 2025-11-25 ("legacy") API: stdio and the
 * legacy SSE transport.
 *
 * <p>The server gives the transport a factory for its sessions. The hook gives the transport a
 * factory of its own, whose session passes each incoming message through the core before the
 * server's session handles it, and whose transport passes each reply through the core before it
 * goes to the client.
 */
public final class LegacySessionProvider implements McpServerTransportProvider, ServerHook {

    private static final Logger LOGGER = Logging.mcp();

    private final McpServerTransportProvider delegate;
    private final ServerCore core;
    private final Codec codec;
    private final boolean stdio;

    public LegacySessionProvider(McpServerTransportProvider delegate, ServerCore core, Codec codec) {
        this.delegate = delegate;
        this.core = core;
        this.codec = codec;
        this.stdio = delegate instanceof StdioServerTransportProvider;
        Reactive.installScheduleHook();
    }

    /** The provider this one wraps. */
    public McpServerTransportProvider delegate() {
        return delegate;
    }

    @Override
    public void setSessionFactory(McpServerSession.Factory factory) {
        delegate.setSessionFactory(transport -> {
            Replies replies = new Replies(transport);
            McpServerSession inner = factory.create(replies);
            return new Session(inner, replies);
        });
    }

    @Override
    public Mono<Void> notifyClients(String method, Object params) {
        return delegate.notifyClients(method, params);
    }

    @Override
    public Mono<Void> notifyClient(String sessionId, String method, Object params) {
        return delegate.notifyClient(sessionId, method, params);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully();
    }

    @Override
    public void close() {
        delegate.close();
    }

    @Override
    public List<String> protocolVersions() {
        return delegate.protocolVersions();
    }

    private TransportInfo transportOf(McpTransportContext context, SessionState state) {
        if (stdio) {
            return TransportInfo.stdio(state);
        }
        HttpInfo http = HttpContext.of(context);
        return TransportInfo.http(http != null ? http : new HttpInfo(Map.of(), null, null, null), state);
    }

    /** The session's transport: each reply to a traced request passes through the core. */
    private final class Replies implements McpServerTransport {
        private final McpServerTransport transport;
        private final Map<Object, InboundMessage> pending = new ConcurrentHashMap<>();

        Replies(McpServerTransport transport) {
            this.transport = transport;
        }

        @Override
        public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
            if (message instanceof McpSchema.JSONRPCResponse response && response.id() != null) {
                InboundMessage inbound = pending.remove(response.id());
                if (inbound != null) {
                    try {
                        Map<String, Object> out = inbound.complete(codec.toMap(response));
                        if (out != null) {
                            return transport.sendMessage(codec.toResponse(out, response.id()));
                        }
                    } catch (RuntimeException e) {
                        Faults.report(LOGGER, "complete", e);
                    }
                }
            }
            return transport.sendMessage(message);
        }

        @Override
        public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
            return transport.unmarshalFrom(data, typeRef);
        }

        @Override
        public Mono<Void> closeGracefully() {
            return transport.closeGracefully();
        }

        @Override
        public void close() {
            transport.close();
        }

        @Override
        public List<String> protocolVersions() {
            return transport.protocolVersions();
        }
    }

    /** The server's session, with each incoming message passed through the core first. */
    private final class Session extends McpServerSession {
        private final McpServerSession inner;
        private final Replies replies;
        private final SessionState state = new SessionState();
        private final double started = System.nanoTime() / 1e9;
        private volatile boolean ended;

        Session(McpServerSession inner, Replies replies) {
            super(inner.getId(), Duration.ZERO, replies, null, Map.of(), Map.of());
            this.inner = inner;
            this.replies = replies;
        }

        @Override
        public Mono<Void> handle(McpSchema.JSONRPCMessage message) {
            if (message instanceof McpSchema.JSONRPCResponse) {
                // A reply to a request the server sent (sampling, elicitation, ping).
                return inner.handle(message);
            }
            return Mono.deferContextual(view -> {
                McpTransportContext context = view.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
                if (message instanceof McpSchema.JSONRPCRequest request) {
                    return request(request, context);
                }
                if (message instanceof McpSchema.JSONRPCNotification notification) {
                    return notification(notification, context);
                }
                return inner.handle(message);
            });
        }

        private Mono<Void> request(McpSchema.JSONRPCRequest request, McpTransportContext context) {
            InboundMessage inbound;
            McpSchema.JSONRPCRequest dispatch;
            try {
                inbound = core.receive(codec.toMap(request), transportOf(context, state));
                if (inbound.dispatch() == null) {
                    Map<String, Object> reply = inbound.complete(null);
                    return replies.transport.sendMessage(codec.toResponse(reply, request.id()));
                }
                dispatch = codec.toRequest(inbound.dispatch(), request.id());
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "receive", e);
                return inner.handle(request);
            }
            replies.pending.put(request.id(), inbound);
            return Reactive.subscribeIn(inbound.context(), inner.handle(dispatch))
                    .doOnError(error -> {
                        replies.pending.remove(request.id());
                        Faults.fail(inbound, error);
                    });
        }

        private Mono<Void> notification(McpSchema.JSONRPCNotification notification, McpTransportContext context) {
            InboundMessage inbound;
            McpSchema.JSONRPCNotification dispatch;
            try {
                inbound = core.receive(codec.toMap(notification), transportOf(context, state));
                dispatch = codec.toNotification(inbound.dispatch());
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "receive", e);
                return inner.handle(notification);
            }
            return Reactive.subscribeIn(inbound.context(), inner.handle(dispatch))
                    .doOnError(error -> Faults.fail(inbound, error))
                    .doOnSuccess(ignored -> Faults.run("complete", () -> inbound.complete(null)));
        }

        private void end() {
            if (ended) {
                return;
            }
            ended = true;
            try {
                core.recordSessionEnd(
                        transportOf(McpTransportContext.EMPTY, state), System.nanoTime() / 1e9 - started, null);
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "session end", e);
            }
        }

        @Override
        public String getId() {
            return inner.getId();
        }

        @Override
        public void init(McpSchema.ClientCapabilities capabilities, McpSchema.Implementation clientInfo) {
            inner.init(capabilities, clientInfo);
        }

        @Override
        public void setMinLoggingLevel(McpSchema.LoggingLevel level) {
            inner.setMinLoggingLevel(level);
        }

        @Override
        public boolean isNotificationForLevelAllowed(McpSchema.LoggingLevel level) {
            return inner.isNotificationForLevelAllowed(level);
        }

        @Override
        public <T> Mono<T> sendRequest(String method, Object params, TypeRef<T> typeRef) {
            return inner.sendRequest(method, params, typeRef);
        }

        @Override
        public Mono<Void> sendNotification(String method, Object params) {
            return inner.sendNotification(method, params);
        }

        @Override
        public Mono<Void> closeGracefully() {
            return inner.closeGracefully().doFinally(signal -> end());
        }

        @Override
        public void close() {
            end();
            inner.close();
        }
    }

    @Override
    public ServerCore core() {
        return core;
    }
}
