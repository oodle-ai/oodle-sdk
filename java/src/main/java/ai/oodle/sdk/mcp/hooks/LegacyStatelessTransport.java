// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.InboundMessage;
import ai.oodle.sdk.mcp.ServerCore;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * The server hook for the stateless streamable HTTP server of the 2025-11-25 ("legacy") API.
 *
 * <p>The server gives the transport one handler for every message; the hook wraps that handler, so
 * it sees each request with its id and each reply as the client gets it.
 */
public final class LegacyStatelessTransport implements McpStatelessServerTransport, ServerHook {

    private static final Logger LOGGER = Logging.mcp();

    private final McpStatelessServerTransport delegate;
    private final ServerCore core;
    private final Codec codec;

    public LegacyStatelessTransport(McpStatelessServerTransport delegate, ServerCore core, Codec codec) {
        this.delegate = delegate;
        this.core = core;
        this.codec = codec;
        Reactive.installScheduleHook();
    }

    /** The transport this one wraps. */
    public McpStatelessServerTransport delegate() {
        return delegate;
    }

    @Override
    public void setMcpHandler(McpStatelessServerHandler handler) {
        delegate.setMcpHandler(new Handler(handler));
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

    private final class Handler implements McpStatelessServerHandler {
        private final McpStatelessServerHandler next;

        Handler(McpStatelessServerHandler next) {
            this.next = next;
        }

        @Override
        public Mono<McpSchema.JSONRPCResponse> handleRequest(
                McpTransportContext context, McpSchema.JSONRPCRequest request) {
            return Mono.defer(() -> {
                InboundMessage inbound;
                McpSchema.JSONRPCRequest dispatch;
                try {
                    inbound = core.receive(codec.toMap(request), transportOf(context));
                    if (inbound.dispatch() == null) {
                        return Mono.just(codec.toResponse(inbound.complete(null), request.id()));
                    }
                    dispatch = codec.toRequest(inbound.dispatch(), request.id());
                } catch (RuntimeException e) {
                    Faults.report(LOGGER, "receive", e);
                    return next.handleRequest(context, request);
                }
                return Reactive.subscribeIn(inbound.context(), next.handleRequest(context, dispatch))
                        .map(response -> Faults.call(
                                "complete",
                                () -> {
                                    Map<String, Object> out = inbound.complete(codec.toMap(response));
                                    return out == null ? response : codec.toResponse(out, request.id());
                                },
                                response))
                        .doOnError(error -> Faults.fail(inbound, error));
            });
        }

        @Override
        public Mono<Void> handleNotification(McpTransportContext context, McpSchema.JSONRPCNotification notification) {
            return Mono.defer(() -> {
                InboundMessage inbound;
                McpSchema.JSONRPCNotification dispatch;
                try {
                    inbound = core.receive(codec.toMap(notification), transportOf(context));
                    dispatch = codec.toNotification(inbound.dispatch());
                } catch (RuntimeException e) {
                    Faults.report(LOGGER, "receive", e);
                    return next.handleNotification(context, notification);
                }
                return Reactive.subscribeIn(inbound.context(), next.handleNotification(context, dispatch))
                        .doOnError(error -> Faults.fail(inbound, error))
                        .doOnSuccess(ignored -> Faults.run("complete", () -> inbound.complete(null)));
            });
        }
    }

    static TransportInfo transportOf(McpTransportContext context) {
        ai.oodle.sdk.mcp.HttpInfo http = HttpContext.of(context);
        return TransportInfo.http(
                http != null ? http : new ai.oodle.sdk.mcp.HttpInfo(Map.of(), null, null, null), null);
    }

    @Override
    public ServerCore core() {
        return core;
    }
}
