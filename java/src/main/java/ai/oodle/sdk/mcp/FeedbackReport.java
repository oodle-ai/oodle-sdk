// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Content;
import ai.oodle.sdk.core.Json;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One accepted report: what the {@code onFeedback} hook receives and what the log line holds.
 *
 * <p>Empty fields are empty strings. {@code attributes} holds the domain attributes of the request
 * ({@code spec/mcp/attributes.md}, section 9).
 */
public record FeedbackReport(
        String id,
        String type,
        String category,
        String severity,
        String summary,
        String intent,
        String toolName,
        String actual,
        String expected,
        String arguments,
        String proposal,
        String workaround,
        String model,
        String client,
        String traceId,
        Map<String, Object> attributes) {

    /**
     * The log line is cut, the span is not: one very long line is hard to read and a log pipeline
     * can drop it, while a span attribute is one record.
     */
    public static final int MAX_FIELD_CHARS = 8000;

    public static final Map<String, Integer> MAX_SHORT_CHARS = Map.of("summary", 500, "tool_name", 128, "model", 128);

    private static final List<String> FIELD_ORDER = List.of(
            "id",
            "type",
            "category",
            "severity",
            "tool_name",
            "summary",
            "intent",
            "actual",
            "expected",
            "arguments",
            "proposal",
            "workaround",
            "model",
            "client",
            "trace_id");

    // Report field -> span attribute. `goal` is the same concept as the intent of a tool call,
    // so it takes that name; `client` is already on the span as mcp.client.name and gets no copy.
    private static final List<Map.Entry<String, String>> FIELD_ATTRIBUTES = List.of(
            Map.entry("id", Semconv.GEN_AI_FEEDBACK_ID),
            Map.entry("type", Semconv.GEN_AI_FEEDBACK_TYPE),
            Map.entry("category", Semconv.GEN_AI_FEEDBACK_CATEGORY),
            Map.entry("severity", Semconv.GEN_AI_FEEDBACK_SEVERITY),
            Map.entry("summary", Semconv.GEN_AI_FEEDBACK_SUMMARY),
            Map.entry("intent", Semconv.GEN_AI_TOOL_CALL_INTENT),
            Map.entry("actual", Semconv.GEN_AI_FEEDBACK_ACTUAL),
            Map.entry("expected", Semconv.GEN_AI_FEEDBACK_EXPECTED),
            Map.entry("arguments", Semconv.GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS),
            Map.entry("proposal", Semconv.GEN_AI_FEEDBACK_PROPOSAL),
            Map.entry("workaround", Semconv.GEN_AI_FEEDBACK_WORKAROUND),
            Map.entry("model", Semconv.GEN_AI_FEEDBACK_MODEL),
            Map.entry("tool_name", Semconv.GEN_AI_FEEDBACK_TOOL_NAME));

    public FeedbackReport {
        attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes == null ? Map.of() : attributes));
    }

    private String field(String key) {
        String value =
                switch (key) {
                    case "id" -> id;
                    case "type" -> type;
                    case "category" -> category;
                    case "severity" -> severity;
                    case "tool_name" -> toolName;
                    case "summary" -> summary;
                    case "intent" -> intent;
                    case "actual" -> actual;
                    case "expected" -> expected;
                    case "arguments" -> arguments;
                    case "proposal" -> proposal;
                    case "workaround" -> workaround;
                    case "model" -> model;
                    case "client" -> client;
                    case "trace_id" -> traceId;
                    default -> "";
                };
        return value == null ? "" : value;
    }

    /** The set fields, in schema order, without the empty ones ({@code trace_id} stays). */
    public Map<String, Object> fields() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : FIELD_ORDER) {
            String value = field(key);
            if (!value.isEmpty() || key.equals("trace_id")) {
                out.put(key, value);
            }
        }
        if (!attributes.isEmpty()) {
            out.put("attributes", new LinkedHashMap<>(attributes));
        }
        return out;
    }

    /** The span and event attributes of the report: every set field, then the domain attributes. */
    public Map<String, Object> spanAttributes() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : FIELD_ATTRIBUTES) {
            String value = field(entry.getKey());
            if (!value.isEmpty()) {
                out.put(entry.getValue(), value);
            }
        }
        out.putAll(attributes);
        return out;
    }

    /** The log line: one compact JSON object, each text field cut to its limit. */
    public String logLine() {
        Map<String, Object> cutFields = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : fields().entrySet()) {
            String key = entry.getKey();
            if (key.equals("attributes")) {
                cutFields.put(key, entry.getValue());
                continue;
            }
            String text = String.valueOf(entry.getValue());
            int limit = MAX_SHORT_CHARS.getOrDefault(key, MAX_FIELD_CHARS);
            int length = Content.charCount(text);
            if (length > limit) {
                text = Content.take(text, limit) + "... [cut from " + length + " chars]";
            }
            cutFields.put(key, text);
        }
        return "MCP agent feedback: " + Json.dumps(cutFields);
    }
}
