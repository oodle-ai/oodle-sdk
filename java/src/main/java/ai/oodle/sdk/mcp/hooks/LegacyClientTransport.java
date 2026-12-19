// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.ClientCore;
import ai.oodle.sdk.mcp.HttpInfo;
import ai.oodle.sdk.mcp.OutboundMessage;
import ai.oodle.sdk.mcp.SessionState;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;
import reactor.core.publisher.Mono;

/**
 * The client hook for the 2025-11-25 ("legacy") MCP client of the Java SDK.
 *
 * <p>It wraps the client's transport: each request gets a CLIENT span and the configured
 * propagator writes the span's context into {@code params._meta} before the request goes on the
 * wire; the reply that comes back with the same id ends the span.
 */
public final class LegacyClientTransport implements McpClientTransport {

    private static final Logger LOGGER = Logging.mcp();

    /**
     * A request whose reply does not come in this time is ended as failed, so a client that times
     * out its calls does not keep their spans. The library's own timeout is shorter by default.
     */
    static final long STALE_NANOS = 10L * 60 * 1_000_000_000L;

    private final McpClientTransport delegate;
    private final ClientCore core;
    private final Codec codec;
    private final TransportInfo transport;
    private final Map<Object, Pending> pending = new ConcurrentHashMap<>();
    private volatile double started = Double.NaN;

    private record Pending(OutboundMessage outbound, long sentAt) {}

    /**
     * @param serverUrl the URL of the server on an HTTP transport, for {@code server.address} and
     *     {@code server.port}; {@code null} when unknown
     * @param kind the kind of the transport; {@code null} to tell it from the transport's class
     */
    public LegacyClientTransport(
            McpClientTransport delegate, ClientCore core, Codec codec, String serverUrl, TransportInfo.Kind kind) {
        this.delegate = delegate;
        this.core = core;
        this.codec = codec;
        SessionState state = new SessionState();
        this.transport = (kind != null ? kind == TransportInfo.Kind.STDIO : delegate instanceof StdioClientTransport)
                ? TransportInfo.stdio(state)
                : TransportInfo.http(HttpInfo.forUrl(serverUrl), state);
        Reactive.installScheduleHook();
    }

    /** The transport this one wraps. */
    public McpClientTransport delegate() {
        return delegate;
    }

    @Override
    public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        started = System.nanoTime() / 1e9;
        return delegate.connect(incoming -> handler.apply(incoming.doOnNext(this::received)));
    }

    private void received(McpSchema.JSONRPCMessage message) {
        if (!(message instanceof McpSchema.JSONRPCResponse response) || response.id() == null) {
            return;
        }
        Pending sent = pending.remove(response.id());
        if (sent == null) {
            return;
        }
        try {
            sent.outbound().complete(codec.toMap(response));
        } catch (RuntimeException e) {
            Faults.report(LOGGER, "complete", e);
        }
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCResponse) {
            // The client's reply to a request of the server (sampling, elicitation, roots).
            return delegate.sendMessage(message);
        }
        return Mono.defer(() -> {
            OutboundMessage outbound;
            McpSchema.JSONRPCMessage wire;
            Object id = message instanceof McpSchema.JSONRPCRequest request ? request.id() : null;
            try {
                sweep();
                outbound = core.send(codec.toMap(message), transport);
                wire = id != null ? codec.toRequest(outbound.wire(), id) : codec.toNotification(outbound.wire());
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "send", e);
                return delegate.sendMessage(message);
            }
            if (id != null) {
                pending.put(id, new Pending(outbound, System.nanoTime()));
            }
            return Reactive.subscribeIn(outbound.context(), delegate.sendMessage(wire))
                    .doOnError(error -> {
                        if (id != null) {
                            pending.remove(id);
                        }
                        Faults.fail(outbound, error);
                    })
                    .doOnSuccess(ignored -> {
                        if (id == null) {
                            Faults.run("complete", () -> outbound.complete(null));
                        }
                    });
        });
    }

    /** End the spans of requests whose reply never came. */
    private void sweep() {
        long now = System.nanoTime();
        List<Object> stale = new ArrayList<>();
        pending.forEach((id, sent) -> {
            if (now - sent.sentAt() > STALE_NANOS) {
                stale.add(id);
            }
        });
        for (Object id : stale) {
            Pending sent = pending.remove(id);
            if (sent != null) {
                Faults.fail(sent.outbound(), new TimeoutException("no reply came"));
            }
        }
    }

    private void end() {
        for (Object id : new ArrayList<>(pending.keySet())) {
            Pending sent = pending.remove(id);
            if (sent != null) {
                Faults.fail(sent.outbound(), new CancellationException("the transport closed"));
            }
        }
        double begin = started;
        started = Double.NaN;
        if (!Double.isNaN(begin)) {
            try {
                core.recordSessionEnd(transport, System.nanoTime() / 1e9 - begin, null);
            } catch (RuntimeException e) {
                Faults.report(LOGGER, "session end", e);
            }
        }
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully().doFinally(signal -> end());
    }

    @Override
    public void close() {
        end();
        delegate.close();
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        delegate.setExceptionHandler(handler);
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return delegate.unmarshalFrom(data, typeRef);
    }

    @Override
    public List<String> protocolVersions() {
        return delegate.protocolVersions();
    }
}
