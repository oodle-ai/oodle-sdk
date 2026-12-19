// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One message the server received.
 *
 * <p>{@link #dispatch()} is the request the handler must see, or {@code null} when the core
 * answered it itself (a feedback tool) and {@link #answer()} holds the reply. Run the handler in
 * {@link #context()}, then give its reply to {@link #complete}.
 */
public final class InboundMessage extends Operation {

    // The inbound message of the current request, for the execute_tool helper.
    static final ContextKey<InboundMessage> KEY = ContextKey.named("oodle_sdk.mcp.inbound");

    private final ServerCore server;
    Map<String, Object> dispatch;
    Map<String, Object> answer;
    // The message as received, to measure it again when the id arrives late.
    Map<String, Object> received;

    InboundMessage(
            ServerCore server,
            MessageFacts facts,
            Span span,
            Context context,
            TransportInfo transport,
            Map<String, Object> dispatch,
            boolean traced,
            double started) {
        super(server, facts, span, context, transport, traced, started, false);
        this.server = server;
        this.dispatch = dispatch;
        if (traced) {
            // The execute_tool helper finds the request it runs under here.
            this.runContext = context.with(KEY, this);
        }
    }

    /** The message whose handler runs in the current context, if any. */
    public static InboundMessage current() {
        return Context.current().get(KEY);
    }

    /** The request the handler must see; {@code null} when the core answered it itself. */
    public Map<String, Object> dispatch() {
        return dispatch;
    }

    /** The reply the core made itself (a feedback tool), else {@code null}. */
    public Map<String, Object> answer() {
        return answer;
    }

    /**
     * Give the JSON-RPC id of the request when the library shows it to the hook only with the
     * reply. The hook gave {@link ServerCore#receive} the message with an {@code id} of {@code
     * null}; this puts the real id on the span and measures the request again with it. Call it
     * before {@link #complete}.
     */
    public void setRequestId(Object id) {
        if (!traced || isDone() || id == null || received == null) {
            return;
        }
        Map<String, Object> message = new LinkedHashMap<>(received);
        message.put("id", id);
        String requestId = Messages.requestId(message);
        facts.attributes.put(ai.oodle.sdk.Semconv.JSONRPC_REQUEST_ID, requestId);
        span.setAttribute(ai.oodle.sdk.Semconv.JSONRPC_REQUEST_ID, requestId);
        setRequestSize(message);
    }

    /**
     * Record the reply and give the reply the client must see. A {@code null} reply means nothing
     * came back (a notification); the core then uses its own answer, if it has one.
     */
    public Map<String, Object> complete(Map<String, Object> reply) {
        if (!begin()) {
            return reply == null ? null : new LinkedHashMap<>(reply);
        }
        Map<String, Object> seen = reply != null ? reply : answer;
        recordReply(seen);
        recordResultContent(seen);
        Map<String, Object> out = server.rewriteReply(this, seen);
        recordResponseSize(out);
        finish();
        return out;
    }
}
