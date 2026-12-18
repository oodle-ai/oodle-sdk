// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One message the client sends. {@link #wire()} is the message to put on the wire: the request
 * with the trace context in {@code params._meta}.
 */
public final class OutboundMessage extends Operation {

    private final ClientCore client;
    private final Map<String, Object> wire;

    OutboundMessage(
            ClientCore client,
            MessageFacts facts,
            Span span,
            Context context,
            TransportInfo transport,
            Map<String, Object> wire,
            boolean traced,
            double started) {
        super(client, facts, span, context, transport, traced, started, true);
        this.client = client;
        this.wire = wire;
    }

    public Map<String, Object> wire() {
        return wire;
    }

    /** Record the reply the server sent and give it to the caller unchanged. */
    public Map<String, Object> complete(Map<String, Object> reply) {
        if (!begin()) {
            return reply == null ? null : new LinkedHashMap<>(reply);
        }
        client.learnFromReply(this, reply);
        recordReply(reply);
        recordResultContent(reply);
        recordResponseSize(reply);
        finish();
        return reply == null ? null : new LinkedHashMap<>(reply);
    }

    /** The HTTP response ended the request without a JSON-RPC message. */
    public void failHttp(int status, String reason) {
        if (!begin()) {
            return;
        }
        setError(String.valueOf(status), reason == null || reason.isEmpty() ? "HTTP " + status : reason);
        finish();
    }
}
