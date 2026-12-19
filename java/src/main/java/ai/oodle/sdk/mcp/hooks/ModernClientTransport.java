// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.ClientCore;
import ai.oodle.sdk.mcp.HttpInfo;
import ai.oodle.sdk.mcp.OutboundMessage;
import ai.oodle.sdk.mcp.SessionState;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpTransportRequest;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.util.concurrent.CancellationException;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;

/**
 * The client hook for the 2026-07-28 ("modern") MCP client of the Java SDK.
 *
 * <p>It wraps the transport, so it sees each request as it goes on the wire and each reply as it
 * comes back. The CLIENT span is a child of the context current when the call is made, and the
 * configured propagator writes its context into {@code params._meta}.
 */
public final class ModernClientTransport implements McpClientTransport {

    private static final Logger LOGGER = Logging.mcp();

    private final McpClientTransport delegate;
    private final ClientCore core;
    private final ModernCodec codec;
    private final TransportInfo transport;

    /**
     * @param serverUrl the URL of the server on an HTTP transport, for {@code server.address} and
     *     {@code server.port}; {@code null} when unknown
     * @param kind the kind of the transport; {@code null} to tell it from the transport's class
     */
    public ModernClientTransport(
            McpClientTransport delegate, ClientCore core, Codec codec, String serverUrl, TransportInfo.Kind kind) {
        this.delegate = delegate;
        this.core = core;
        this.codec = new ModernCodec(codec);
        // The client keeps one state for every call: it learns the listings, so the metric guard
        // knows the server's tool names.
        SessionState state = new SessionState();
        this.transport = (kind != null ? kind == TransportInfo.Kind.STDIO : delegate instanceof StdioMcpClientTransport)
                ? TransportInfo.stdio(state)
                : TransportInfo.http(HttpInfo.forUrl(serverUrl), state);
        Reactive.installScheduleHook();
    }

    /** The transport this one wraps. */
    public McpClientTransport delegate() {
        return delegate;
    }

    @Override
    public boolean mirrorsToolParams() {
        return delegate.mirrorsToolParams();
    }

    @Override
    public Flux<JsonRpc.JSONRPCMessage> exchange(McpTransportRequest request) {
        return Flux.defer(() -> {
            OutboundMessage outbound;
            McpTransportRequest wire;
            JsonRpc.JSONRPCRequest message = request.message();
            try {
                outbound = core.send(codec.toMap(message), transport, false);
                wire = McpTransportRequest.builder(
                                codec.toRequest(outbound.wire(), message.id()), request.protocolVersion())
                        .name(request.name())
                        .paramHeaders(request.paramHeaders())
                        .roundTimeout(request.roundTimeout())
                        .build();
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "send", e);
                return delegate.exchange(request);
            }
            return Reactive.subscribeIn(outbound.context(), delegate.exchange(wire))
                    .doOnNext(reply -> {
                        if (reply instanceof JsonRpc.JSONRPCResponse response
                                && message.id().equals(response.id())) {
                            Faults.run("complete", () -> outbound.complete(codec.toMap(response)));
                        }
                    })
                    .doOnError(error -> Faults.fail(outbound, error))
                    .doOnCancel(() -> Faults.fail(outbound, new CancellationException("cancelled")));
        });
    }
}
