// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.HttpInfo;
import ai.oodle.sdk.mcp.InboundMessage;
import ai.oodle.sdk.mcp.ServerCore;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.server.McpHeaders;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * The server hook for the 2026-07-28 ("modern") MCP server of the Java SDK.
 *
 * <p>It wraps the {@link McpRequestManager} that the transports call, so it sees every request and
 * notification with its JSON-RPC id, and every reply as the client gets it. A modern server keeps
 * no session: each request carries the protocol version and the client in its {@code _meta}.
 */
public final class ModernRequestManager implements McpRequestManager, ServerHook {

    private static final Logger LOGGER = Logging.mcp();

    private final McpRequestManager delegate;
    private final ServerCore core;
    private final ModernCodec codec;

    public ModernRequestManager(McpRequestManager delegate, ServerCore core, Codec codec) {
        this.delegate = delegate;
        this.core = core;
        this.codec = new ModernCodec(codec);
        Reactive.installScheduleHook();
    }

    /** The manager this one wraps. */
    public McpRequestManager delegate() {
        return delegate;
    }

    @Override
    public Mono<McpTransportResponse> handle(McpTransportContext context, JsonRpc.JSONRPCRequest request) {
        return around(context, request, delegate::handle);
    }

    @Override
    public Mono<McpTransportResponse> handleBlocking(McpTransportContext context, JsonRpc.JSONRPCRequest request) {
        return around(context, request, delegate::handleBlocking);
    }

    static TransportInfo transportOf(McpTransportContext context) {
        HttpInfo http = HttpContext.of(context);
        if (http != null) {
            return TransportInfo.http(http, null);
        }
        Object headers = context == null ? null : context.get(McpHeaders.TRANSPORT_CONTEXT_KEY);
        // The stdio transport marks its context; any other transport is HTTP.
        if (headers == McpHeaders.NOT_MIRRORED) {
            return TransportInfo.stdio(null);
        }
        return TransportInfo.http(new HttpInfo(Map.of(), null, null, null), null);
    }

    private Mono<McpTransportResponse> around(
            McpTransportContext context,
            JsonRpc.JSONRPCRequest request,
            BiFunction<McpTransportContext, JsonRpc.JSONRPCRequest, Mono<McpTransportResponse>> next) {
        return Mono.defer(() -> {
            InboundMessage inbound;
            JsonRpc.JSONRPCRequest dispatch;
            try {
                inbound = core.receive(codec.toMap(request), transportOf(context));
                if (inbound.dispatch() == null) {
                    Map<String, Object> reply = inbound.complete(null);
                    return Mono.just(McpTransportResponse.result(codec.toResponse(reply, request.id())));
                }
                dispatch = codec.toRequest(inbound.dispatch(), request.id());
            } catch (RuntimeException e) {
                // A fault in the SDK must not fail the call: the message goes through unchanged.
                Faults.report(LOGGER, "receive", e);
                return next.apply(context, request);
            }
            return Reactive.subscribeIn(inbound.context(), next.apply(context, dispatch))
                    .map(response -> reply(inbound, request, response))
                    .doOnError(error -> Faults.fail(inbound, error))
                    .doOnCancel(
                            () -> Faults.fail(inbound, new java.util.concurrent.CancellationException("cancelled")));
        });
    }

    private McpTransportResponse reply(
            InboundMessage inbound, JsonRpc.JSONRPCRequest request, McpTransportResponse response) {
        try {
            if (response instanceof McpTransportResponse.Result result) {
                return McpTransportResponse.result(complete(inbound, request, result.response()));
            }
            if (response instanceof McpTransportResponse.Error error) {
                return McpTransportResponse.error(complete(inbound, request, error.response()));
            }
            if (response instanceof McpTransportResponse.Streaming streaming) {
                return McpTransportResponse.streaming(streaming
                        .messages()
                        .map(message -> message instanceof JsonRpc.JSONRPCResponse reply
                                        && request.id().equals(reply.id())
                                ? Faults.call("complete", () -> complete(inbound, request, reply), message)
                                : message)
                        .doOnError(error -> Faults.fail(inbound, error)));
            }
        } catch (RuntimeException e) {
            Faults.report(LOGGER, "complete", e);
        }
        return response;
    }

    private JsonRpc.JSONRPCResponse complete(
            InboundMessage inbound, JsonRpc.JSONRPCRequest request, JsonRpc.JSONRPCResponse response) {
        Map<String, Object> out = inbound.complete(codec.toMap(response));
        return out == null ? response : codec.toResponse(out, request.id());
    }

    @Override
    public Mono<Void> handleNotification(McpTransportContext context, JsonRpc.JSONRPCNotification notification) {
        return Mono.defer(() -> {
            InboundMessage inbound;
            JsonRpc.JSONRPCNotification dispatch;
            try {
                inbound = core.receive(codec.toMap(notification), transportOf(context));
                dispatch = codec.toNotification(inbound.dispatch());
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "receive", e);
                return delegate.handleNotification(context, notification);
            }
            return Reactive.subscribeIn(inbound.context(), delegate.handleNotification(context, dispatch))
                    .doOnError(error -> Faults.fail(inbound, error))
                    .doOnSuccess(ignored -> Faults.run("complete", () -> inbound.complete(null)));
        });
    }

    @Override
    public ServerCore core() {
        return core;
    }
}
