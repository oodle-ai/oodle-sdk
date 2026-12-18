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
