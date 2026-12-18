// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Content;
import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.core.JsonValue;
import ai.oodle.sdk.core.Logging;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.util.Map;

/** The span, timing and context handling of one message, shared by both sides. */
public abstract class Operation {

    final CoreBase core;
    final Span span;
    Context runContext;
    final MessageFacts facts;
    final TransportInfo transport;
    final boolean traced;
    volatile String errorType;
    // The sizes of the request and of the reply in bytes, as they are on the wire. null until
    // measured; a notification has no reply.
    volatile Long requestSize;
    volatile Long responseSize;
    // The duration runs from the moment the SDK saw the message, before the provider ran and the
    // span started.
    private final double started;
    // The five caller-error codes are not failures of a server, but a client did send a request
    // that failed, so the client counts them.
    private final boolean callerCodesAreErrors;
    private boolean done;

    Operation(
            CoreBase core,
            MessageFacts facts,
            Span span,
            Context context,
            TransportInfo transport,
            boolean traced,
            double started,
            boolean callerCodesAreErrors) {
        this.core = core;
        this.facts = facts;
        this.span = span;
        this.runContext = context;
        this.transport = transport;
        this.traced = traced;
        this.started = started;
        this.callerCodesAreErrors = callerCodesAreErrors;
    }

    /** The context the handler (or the transport call) must run in. */
    public Context context() {
        return runContext;
    }

    /** The span of the message; an invalid span when the message is not traced. */
    public Span span() {
        return span;
    }

    /** The transport the message came on or goes out on. */
    public TransportInfo transport() {
        return transport;
    }

    /** The MCP method of the message. */
    public String method() {
        return facts.method;
    }

    /** The tool name of a tools/call, else {@code null}. */
    public String toolName() {
        return facts.toolName;
    }

    /** True once the span has ended. */
    public synchronized boolean isDone() {
        return done;
    }

    /** An exception reached the SDK: name its class and end the span. */
    public void fail(Throwable error) {
        if (!begin()) {
            return;
        }
        setError(Logging.errorType(error), Logging.errorMessage(error));
        finish();
    }

    void setError(String type, String description) {
        this.errorType = type;
        facts.attributes.put(Semconv.ERROR_TYPE, type);
        span.setAttribute(Semconv.ERROR_TYPE, type);
        span.setStatus(StatusCode.ERROR, description);
    }

    /** Measure the request as it is on the wire and put the size on the span. */
    void setRequestSize(Map<String, Object> message) {
        if (!traced) {
            return;
        }
        long size = Json.byteSize(message);
        requestSize = size;
        span.setAttribute(Semconv.MCP_REQUEST_SIZE, size);
    }

    /** Measure the reply as the client sees it. A notification has none. */
    void recordResponseSize(Map<String, Object> reply) {
        if (reply == null) {
            return;
        }
        long size = Json.byteSize(reply);
        responseSize = size;
        span.setAttribute(Semconv.MCP_RESPONSE_SIZE, size);
    }

    /** Put the error of a JSON-RPC reply on the span, if it holds one. */
    void recordReply(Map<String, Object> reply) {
        if (reply == null) {
            return;
        }
        Map<String, Object> error = JsonValue.asObject(reply.get("error"));
        Long code = error == null ? null : integerCode(error.get("code"));
        if (error != null && code != null) {
            String text = String.valueOf(code);
            facts.attributes.put(Semconv.RPC_STATUS_CODE, text);
            span.setAttribute(Semconv.RPC_STATUS_CODE, text);
            if (!Semconv.NOT_SERVER_ERROR_CODES.contains(code) || callerCodesAreErrors) {
                String message = JsonValue.asStr(error.get("message"));
                setError(text, message == null ? "" : message);
            }
            return;
        }
        Map<String, Object> result = JsonValue.asObject(reply.get("result"));
        if (result != null && Boolean.TRUE.equals(result.get("isError"))) {
            String text = Content.firstText(result.get("content"));
            setError(Semconv.TOOL_ERROR, Content.take(text, Content.STATUS_DESCRIPTION_CHARS));
        }
    }

    private static Long integerCode(Object code) {
        if (code instanceof Long || code instanceof Integer || code instanceof Short || code instanceof Byte) {
            return ((Number) code).longValue();
        }
        if (code instanceof Double number && number == Math.rint(number) && Double.isFinite(number)) {
            return number.longValue();
        }
        return null;
    }

    void recordResultContent(Map<String, Object> reply) {
        if (reply == null || !core.settings.captureContent()) {
            return;
        }
        Map<String, Object> result = JsonValue.asObject(reply.get("result"));
        if (result == null) {
            return;
        }
        if (facts.method.equals(Semconv.METHOD_TOOLS_CALL)) {
            span.setAttribute(Semconv.GEN_AI_TOOL_CALL_RESULT, core.content(result));
        } else if (facts.method.equals(Semconv.METHOD_RESOURCES_READ) && result.containsKey("contents")) {
            span.setAttribute(Semconv.MCP_RESOURCE_CONTENTS, core.content(result.get("contents")));
        }
    }

    /**
     * Claim the end of the operation; false when it is not traced or another call already ended
     * it. A reply and a transport failure can race on two threads; only one of them ends the span.
     */
    synchronized boolean begin() {
        if (!traced || done) {
            return false;
        }
        done = true;
        return true;
    }

    /** Record the metrics and end the span. Call after {@link #begin()} returned true. */
    void finish() {
        double duration = CoreBase.now() - started;
        core.recordMetrics(this, duration);
        span.end();
    }
}
