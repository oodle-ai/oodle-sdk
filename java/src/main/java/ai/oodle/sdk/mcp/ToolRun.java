// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

/** The {@code execute_tool} helper span and a way to record its result. */
public final class ToolRun {

    private final Span span;
    private final CoreBase core;

    ToolRun(Span span, CoreBase core) {
        this.span = span;
        this.core = core;
    }

    public Span span() {
        return span;
    }

    /** Record the value the tool gave back, redacted and cut, when content capture is on. */
    public void setResult(Object value) {
        if (core.settings.captureContent()) {
            span.setAttribute(Semconv.GEN_AI_TOOL_CALL_RESULT, core.content(value));
        }
    }

    /**
     * Mark the run as failed without an exception.
     *
     * <p>For a wrapper that catches the tool's exception and returns an error payload: the span
     * still needs {@code error.type} and the error status.
     */
    public void setError(String errorType, String description) {
        span.setAttribute(Semconv.ERROR_TYPE, errorType);
        span.setStatus(StatusCode.ERROR, description == null ? "" : description);
    }
}
