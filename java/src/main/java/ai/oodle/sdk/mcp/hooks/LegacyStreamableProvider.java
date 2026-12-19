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
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpRequestHandler;
import io.modelcontextprotocol.spec.DefaultMcpStreamableServerSessionFactory;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStreamableServerSession;
import io.modelcontextprotocol.spec.McpStreamableServerTransport;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The server hook for the stateful streamable HTTP server of the 2025-11-25 ("legacy") API.
 *
 * <p>This transport gives no single place that sees a request before the server's handler and its
 * reply after it, so the hook joins three:
 *
 * <ul>
 *   <li>The server's request handlers, which the session factory holds, are wrapped: the wrapper
 *       opens the span, removes the intent and answers the feedback tools before the handler runs.
 *   <li>Each session is wrapped, so each per-request transport is wrapped: the reply passes
 *       through the core there, with its JSON-RPC id, before it goes to the client.
 *   <li>The {@code initialize} request, which the factory answers itself, gets its span in the
 *       factory.
 * </ul>
 *
 * <p>The handler and the transport of one request meet through the stream of that request, which
 * the exchange holds. The library keeps the handlers and the stream in fields with no accessor;
 * the hook reads them by reflection, and the live tests prove it on each supported release. When a
 * field moves, the hook logs once and lets every message through without a span.
 */
public final class LegacyStreamableProvider implements McpStreamableServerTransportProvider, ServerHook {

    private static final Logger LOGGER = Logging.mcp();
    private static final Field FACTORY_HANDLERS =
            field(DefaultMcpStreamableServerSessionFactory.class, "requestHandlers");
    private static final Field EXCHANGE_SESSION = field(McpAsyncServerExchange.class, "session");

    private final McpStreamableServerTransportProvider delegate;
    private final ServerCore core;
    private final Codec codec;
    private final Map<String, SessionState> states = new ConcurrentHashMap<>();
    // The per-request transport of each response stream, by stream. A stream that the library
    // drops leaves the map with it.
    private final Map<Object, Replies> streams = Collections.synchronizedMap(new WeakHashMap<>());

    public LegacyStreamableProvider(McpStreamableServerTransportProvider delegate, ServerCore core, Codec codec) {
        this.delegate = delegate;
        this.core = core;
        this.codec = codec;
        Reactive.installScheduleHook();
    }

    /** The provider this one wraps. */
    public McpStreamableServerTransportProvider delegate() {
        return delegate;
    }

    private static Field field(Class<?> type, String name) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    @Override
    public void setSessionFactory(McpStreamableServerSession.Factory factory) {
        wrapHandlers(factory);
        delegate.setSessionFactory(request -> startSession(factory, request));
    }

    @SuppressWarnings("unchecked")
    private void wrapHandlers(McpStreamableServerSession.Factory factory) {
        try {
            if (factory instanceof DefaultMcpStreamableServerSessionFactory && FACTORY_HANDLERS != null) {
                Object handlers = FACTORY_HANDLERS.get(factory);
                if (handlers instanceof Map<?, ?> map && !(handlers instanceof HandlerMap)) {
                    FACTORY_HANDLERS.set(factory, new HandlerMap((Map<String, McpRequestHandler<?>>) map));
                    return;
                }
                if (handlers instanceof HandlerMap) {
                    return;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Faults.report(LOGGER, "wrapping the request handlers", e);
            return;
        }
        Logging.warn(
                LOGGER,
                "the session factory of the streamable HTTP transport is not the library's default;"
                        + " requests on it get no span");
    }

    private McpStreamableServerSession.McpStreamableServerSessionInit startSession(
            McpStreamableServerSession.Factory factory, McpSchema.InitializeRequest request) {
        SessionState state = new SessionState();
        InboundMessage inbound = null;
        try {
            // The library answers initialize in the factory and gives it neither the id nor the
            // HTTP request: the span has no jsonrpc.request.id, and the HTTP parent is the
            // ambient context.
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("jsonrpc", "2.0");
            message.put("id", null);
            message.put("method", McpSchema.METHOD_INITIALIZE);
            message.put("params", codec.toMap(request));
            inbound = core.receive(message, TransportInfo.http(emptyHttp(), state));
        } catch (RuntimeException e) {
            Faults.report(LOGGER, "receive", e);
        }
        McpStreamableServerSession.McpStreamableServerSessionInit init = factory.startSession(request);
        String id = init.session().getId();
        state.setSessionId(id);
        states.put(id, state);
        Session session = new Session(init.session(), state);
        if (inbound == null) {
            return new McpStreamableServerSession.McpStreamableServerSessionInit(session, init.initResult());
        }
        InboundMessage started = inbound;
        Mono<McpSchema.InitializeResult> result = Reactive.subscribeIn(started.context(), init.initResult())
                .map(value -> Faults.call(
                        "complete",
                        () -> {
                            Map<String, Object> reply = new LinkedHashMap<>();
                            reply.put("jsonrpc", "2.0");
                            reply.put("id", null);
                            reply.put("result", codec.toMap(value));
                            Map<String, Object> out = started.complete(reply);
                            return codec.convert(out.get("result"), McpSchema.InitializeResult.class);
                        },
                        value))
                .doOnError(error -> Faults.fail(started, error));
        return new McpStreamableServerSession.McpStreamableServerSessionInit(session, result);
    }

    private static HttpInfo emptyHttp() {
        return new HttpInfo(Map.of(), null, null, null);
    }

    private TransportInfo transportOf(McpTransportContext context, SessionState state) {
        HttpInfo http = HttpContext.of(context);
        return TransportInfo.http(http != null ? http : emptyHttp(), state);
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

    // -- requests: the server's handlers ---------------------------------------

    /** The server's handlers, each one wrapped; a method with no handler gets one that refuses. */
    private final class HandlerMap extends AbstractMap<String, McpRequestHandler<?>> {
        private final Map<String, McpRequestHandler<?>> original;
        private final Map<String, McpRequestHandler<?>> wrapped = new ConcurrentHashMap<>();

        HandlerMap(Map<String, McpRequestHandler<?>> original) {
            this.original = original;
        }

        @Override
        public McpRequestHandler<?> get(Object key) {
            if (!(key instanceof String method)) {
                return original.get(key);
            }
            McpRequestHandler<?> handler = original.get(method);
            if (handler == null) {
                // Not cached: a client can send any method name, and each would stay.
                return wrap(method, null);
            }
            return wrapped.computeIfAbsent(method, m -> wrap(m, handler));
        }

        @Override
        public boolean containsKey(Object key) {
            return original.containsKey(key);
        }

        @Override
        public Set<Entry<String, McpRequestHandler<?>>> entrySet() {
            return Collections.unmodifiableMap(original).entrySet();
        }
    }

    private McpRequestHandler<Object> wrap(String method, McpRequestHandler<?> handler) {
        return (exchange, params) -> Mono.defer(() -> handle(method, handler, exchange, params));
    }

    private Mono<Object> handle(
            String method, McpRequestHandler<?> handler, McpAsyncServerExchange exchange, Object params) {
        InboundMessage inbound;
        Replies replies;
        try {
            SessionState state = states.computeIfAbsent(exchange.sessionId(), SessionState::new);
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("jsonrpc", "2.0");
            // The id comes with the reply; see InboundMessage.setRequestId.
            message.put("id", null);
            message.put("method", method);
            if (params != null) {
                message.put("params", codec.toMap(params));
            }
            inbound = core.receive(message, transportOf(exchange.transportContext(), state));
            replies = repliesOf(exchange);
            if (replies != null) {
                replies.inbound = inbound;
            }
        } catch (RuntimeException e) {
            Faults.report(LOGGER, "receive", e);
            return handler == null
                    ? Mono.error(methodNotFound(method))
                    : handler.handle(exchange, params).map(r -> r);
        }
        if (inbound.dispatch() == null) {
            Object result = inbound.answer().get("result");
            if (replies == null) {
                Faults.run("complete", () -> inbound.complete(null));
            }
            return Mono.just(result);
        }
        Mono<Object> run = handler == null
                ? Mono.error(methodNotFound(method))
                : Reactive.subscribeIn(
                        inbound.context(),
                        handler.handle(exchange, inbound.dispatch().get("params"))
                                .map(r -> r));
        if (replies != null) {
            return run;
        }
        // No stream to meet the reply at: end the span here, without the id.
        InboundMessage alone = inbound;
        return run.map(result -> Faults.call(
                        "complete",
                        () -> {
                            Map<String, Object> reply = new LinkedHashMap<>();
                            reply.put("jsonrpc", "2.0");
                            reply.put("id", null);
                            reply.put("result", codec.toMap(result));
                            Map<String, Object> out = alone.complete(reply);
                            return out == null ? result : out.get("result");
                        },
                        result))
                .doOnError(error -> Faults.run("complete", () -> alone.complete(errorReply(error))));
    }

    private static McpError methodNotFound(String method) {
        return McpError.builder(McpSchema.ErrorCodes.METHOD_NOT_FOUND)
                .message("Method not found: " + method)
                .build();
    }

    private static Map<String, Object> errorReply(Throwable error) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (error instanceof McpError mcpError && mcpError.getJsonRpcError() != null) {
            body.put("code", mcpError.getJsonRpcError().code());
            body.put("message", mcpError.getJsonRpcError().message());
        } else {
            body.put("code", McpSchema.ErrorCodes.INTERNAL_ERROR);
            body.put("message", error.getMessage() == null ? "Internal error" : error.getMessage());
        }
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", null);
        reply.put("error", body);
        return reply;
    }

    private Replies repliesOf(McpAsyncServerExchange exchange) {
        if (EXCHANGE_SESSION == null) {
            return null;
        }
        try {
            return streams.get(EXCHANGE_SESSION.get(exchange));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    // -- replies: the per-request transports -------------------------------------

    /** The transport of one response stream: its reply passes through the core. */
    private final class Replies implements McpStreamableServerTransport {
        private final McpStreamableServerTransport transport;
        volatile InboundMessage inbound;

        Replies(McpStreamableServerTransport transport) {
            this.transport = transport;
        }

        private McpSchema.JSONRPCMessage complete(McpSchema.JSONRPCMessage message) {
            InboundMessage open = inbound;
            if (!(message instanceof McpSchema.JSONRPCResponse response) || open == null) {
                return message;
            }
            inbound = null;
            try {
                open.setRequestId(response.id());
                Map<String, Object> out = open.complete(codec.toMap(response));
                return out == null ? message : codec.toResponse(out, response.id());
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "complete", e);
                return message;
            }
        }

        @Override
        public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
            return transport.sendMessage(complete(message));
        }

        @Override
        public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message, String messageId) {
            return transport.sendMessage(complete(message), messageId);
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

    // -- the session -------------------------------------------------------------

    /** The server's session, with a wrapped transport for each request and traced notifications. */
    private final class Session extends McpStreamableServerSession {
        private final McpStreamableServerSession inner;
        private final SessionState state;
        private final double started = System.nanoTime() / 1e9;
        private volatile boolean ended;

        Session(McpStreamableServerSession inner, SessionState state) {
            super(inner.getId(), null, null, Duration.ZERO, Map.of(), Map.of());
            this.inner = inner;
            this.state = state;
        }

        private void end() {
            if (ended) {
                return;
            }
            ended = true;
            states.remove(inner.getId());
            try {
                core.recordSessionEnd(TransportInfo.http(emptyHttp(), state), System.nanoTime() / 1e9 - started, null);
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "session end", e);
            }
        }

        @Override
        public String getId() {
            return inner.getId();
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
        public Mono<Void> delete() {
            return inner.delete().doFinally(signal -> end());
        }

        @Override
        public boolean hasListeningStream() {
            return inner.hasListeningStream();
        }

        @Override
        public boolean hasOpenStream() {
            return inner.hasOpenStream();
        }

        @Override
        public McpStreamableServerSessionStream listeningStream(McpStreamableServerTransport transport) {
            return inner.listeningStream(transport);
        }

        @Override
        public void releaseListeningStream() {
            inner.releaseListeningStream();
        }

        @Override
        public Flux<McpSchema.JSONRPCMessage> replay(Object lastEventId) {
            return inner.replay(lastEventId);
        }

        @Override
        public McpStreamableServerSessionStream responseStream(McpStreamableServerTransport transport) {
            Replies replies = new Replies(transport);
            McpStreamableServerSessionStream stream = inner.responseStream(replies);
            streams.put(stream, replies);
            return stream;
        }

        @Override
        public Mono<Void> accept(McpSchema.JSONRPCNotification notification) {
            return Mono.deferContextual(view -> {
                McpTransportContext context = view.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
                InboundMessage inbound;
                McpSchema.JSONRPCNotification dispatch;
                try {
                    inbound = core.receive(codec.toMap(notification), transportOf(context, state));
                    dispatch = codec.toNotification(inbound.dispatch());
                } catch (RuntimeException e) {
                    Faults.report(LOGGER, "receive", e);
                    return inner.accept(notification);
                }
                return Reactive.subscribeIn(inbound.context(), inner.accept(dispatch))
                        .doOnError(error -> Faults.fail(inbound, error))
                        .doOnSuccess(ignored -> Faults.run("complete", () -> inbound.complete(null)));
            });
        }

        @Override
        public Mono<Void> accept(McpSchema.JSONRPCResponse response) {
            return inner.accept(response);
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
