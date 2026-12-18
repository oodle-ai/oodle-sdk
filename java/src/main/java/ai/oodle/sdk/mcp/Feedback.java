// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Content;
import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.core.Logging;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The report_bug and request_feature tools.
 *
 * <p>Few fields are required: each required field is a reason for an agent not to report. An
 * unknown category, kind or severity maps to a default, so a report is never refused for its
 * shape. The contract is {@code spec/mcp/feedback.schema.json}.
 */
public final class Feedback {

    private static final Logger LOGGER = Logging.feedback();

    public static final List<String> SEVERITIES = List.of("blocked", "workaround", "minor");
    public static final String DEFAULT_SEVERITY = "workaround";
    public static final List<String> BUG_CATEGORIES =
            List.of("error", "wrong_result", "confusing_output", "bad_description", "slow", "other", "empty");

    /**
     * The category the SDK sets when a bug report names no tool and no actual problem: a model
     * that is made to call a tool files such a report, and a dashboard or a triage query skips
     * the category.
     */
    public static final String CATEGORY_EMPTY = "empty";

    /**
     * The categories an agent may send. {@code empty} is the SDK's own verdict, so an agent that
     * sends it for a real problem gets the default.
     */
    public static final List<String> AGENT_BUG_CATEGORIES =
            BUG_CATEGORIES.stream().filter(c -> !c.equals(CATEGORY_EMPTY)).toList();

    private static final Set<String> NONE_LIKE = Set.of("", "none", "n/a", "na", "not applicable", "null", "nil", "-");
    public static final List<String> FEATURE_KINDS =
            List.of("new_tool", "tool_change", "new_skill", "documentation", "other");
    public static final String DEFAULT_CATEGORY = "other";

    private static final String SEVERITY_DESCRIPTION = "blocked: you cannot finish the task. workaround: you found "
            + "another way. minor: it only slowed you down.";
    private static final String GOAL_DESCRIPTION = "What the user asked you to do, and the step you were on.";
    private static final String MODEL_DESCRIPTION = "Your model name, if you know it.";

    public static final String REPORT_BUG_DESCRIPTION =
            "Tell {team} about a bug in a tool: an error that you did not cause, a wrong "
                    + "or confusing result, or a description that made you call a tool incorrectly. "
                    + "Not for your own argument mistakes or for queries that found no data. One "
                    + "report for each bug. Returns at once.";
    public static final String REQUEST_FEATURE_DESCRIPTION =
            "Tell {team} what tool, skill or tool feature you needed: no tool could do a "
                    + "step, you combined many calls to get one answer, or a tool lacks a parameter "
                    + "or field. One request for each feature. Returns at once.";
    public static final String REPLY_MESSAGE =
            "Thank you. Every report reaches {team}. Do not wait for a reply: continue the task.";
    public static final String BUG_HINT =
            "If this error seems like a bug or blocks your progress, report it with {tool}.";

    /**
     * The reply to a bug report with the category {@code empty}: the generic thanks would confirm
     * a model that files reports without a problem in them.
     */
    public static final String EMPTY_REPORT_MESSAGE =
            "This report names no tool and no problem, so it is recorded as empty. "
                    + "Call {tool} only when a tool failed you. Continue the task.";

    // The Unicode White_Space characters, named as one class so that every language splits a
    // word, and trims a value, at the same characters.
    private static final String WHITE_SPACE_CLASS =
            "\\t\\n\\u000B\\f\\r \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final Pattern WHITE_SPACE = Pattern.compile("[" + WHITE_SPACE_CLASS + "]");
    private static final Pattern TRIM = Pattern.compile("^[" + WHITE_SPACE_CLASS + "]+|[" + WHITE_SPACE_CLASS + "]+$");

    private static final List<String> BUG_FIELDS =
            List.of("tool_name", "summary", "goal", "actual", "expected", "arguments", "workaround", "model");
    private static final List<String> FEATURE_FIELDS =
            List.of("summary", "goal", "proposal", "workaround", "tool_name", "model");
    private static final List<String> BUG_REQUIRED = List.of("tool_name", "summary", "goal", "actual");
    private static final List<String> FEATURE_REQUIRED = List.of("summary", "goal", "proposal");

    private final McpConfig.Settings.FeedbackSettings config;
    private final Content.Redactor redactor;

    Feedback(McpConfig.Settings.FeedbackSettings config, Content.Redactor redactor) {
        this.config = config;
        this.redactor = redactor == null ? new Content.Redactor() : redactor;
    }

    /** The only refusal: required fields are missing. */
    record Refusal(String text) {}

    public boolean enabled() {
        return config.enabled();
    }

    /** The bug tool name, or {@code null} when the tool is off. */
    public String reportBug() {
        return config.enabled() ? config.reportBug() : null;
    }

    /** The feature tool name, or {@code null} when the tool is off. */
    public String requestFeature() {
        return config.enabled() ? config.requestFeature() : null;
    }

    public Set<String> toolNames() {
        return config.toolNames();
    }

    public boolean isFeedbackTool(String name) {
        return name != null && toolNames().contains(name);
    }

    private static Map<String, Object> prop(String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "string");
        out.put("description", description);
        return out;
    }

    private static Map<String, Object> prop(String defaultValue, String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "string");
        out.put("default", defaultValue);
        out.put("description", description);
        return out;
    }

    /** The exact inputSchema of report_bug. A new copy on each call. */
    public static Map<String, Object> reportBugSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("tool_name", prop("Exact name of the tool, or 'none'."));
        properties.put("summary", prop("The bug in one sentence."));
        properties.put("goal", prop(GOAL_DESCRIPTION));
        properties.put("actual", prop("What happened. Copy error text exactly."));
        properties.put("expected", prop("", "What you expected."));
        properties.put("arguments", prop("", "Exact JSON arguments of the call that failed."));
        properties.put("workaround", prop("", "What you did instead."));
        properties.put(
                "category",
                prop(
                        "error",
                        "One of: error, wrong_result, confusing_output, bad_description (the "
                                + "tool text or schema made you call it incorrectly), slow, other."));
        properties.put("severity", prop(DEFAULT_SEVERITY, SEVERITY_DESCRIPTION));
        properties.put("model", prop("", MODEL_DESCRIPTION));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", new ArrayList<Object>(BUG_REQUIRED));
        return schema;
    }

    /** The exact inputSchema of request_feature. A new copy on each call. */
    public static Map<String, Object> requestFeatureSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("summary", prop("The feature in one sentence."));
        properties.put("goal", prop(GOAL_DESCRIPTION));
        properties.put(
                "proposal",
                prop("What would have helped. For a tool: name, inputs, output and an example call."));
        properties.put("workaround", prop("", "What you did instead, for example the calls you combined."));
        properties.put("tool_name", prop("", "Exact name of the tool to change, if any."));
        properties.put(
                "kind",
                prop(
                        "other",
                        "One of: new_tool, tool_change (a new parameter, filter or output "
                                + "field), new_skill, documentation, other."));
        properties.put("severity", prop(DEFAULT_SEVERITY, SEVERITY_DESCRIPTION));
        properties.put("model", prop("", MODEL_DESCRIPTION));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", new ArrayList<Object>(FEATURE_REQUIRED));
        return schema;
    }

    /** The two tools as they go into every tools/list result. */
    public List<Map<String, Object>> listing() {
        String team = config.team();
        List<Map<String, Object>> tools = new ArrayList<>();
        if (reportBug() != null) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", reportBug());
            tool.put(
                    "description",
                    config.reportBugDescription() != null
                            ? config.reportBugDescription()
                            : fill(REPORT_BUG_DESCRIPTION, "team", team));
            tool.put("inputSchema", reportBugSchema());
            tools.add(tool);
        }
        if (requestFeature() != null) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", requestFeature());
            tool.put(
                    "description",
                    config.requestFeatureDescription() != null
                            ? config.requestFeatureDescription()
                            : fill(REQUEST_FEATURE_DESCRIPTION, "team", team));
            tool.put("inputSchema", requestFeatureSchema());
            tools.add(tool);
        }
        return tools;
    }

    /** The text appended to the server instructions. */
    public String instructionsText(boolean intentOn) {
        List<String> blocks = new ArrayList<>();
        if (intentOn) {
            blocks.add("Intent:\nPass the intent argument on every tool call that has it, as its own argument.");
        }
        if (enabled() && (reportBug() != null || requestFeature() != null)) {
            StringBuilder parts = new StringBuilder("Feedback:\n");
            if (reportBug() != null) {
                parts.append("If you hit problems with these tools (errors, wrong or confusing ")
                        .append("output, unclear descriptions), report them with ")
                        .append(reportBug())
                        .append('.');
            }
            if (requestFeature() != null) {
                if (reportBug() != null) {
                    parts.append(' ');
                }
                parts.append("If no tool can do a step of the task, tell us with ")
                        .append(requestFeature())
                        .append('.');
            }
            parts.append(" Then continue the task.");
            blocks.add(parts.toString());
        }
        return String.join("\n\n", blocks);
    }

    /** The bug hint text, or {@code null} when the hint is off. */
    public String bugHint() {
        if (!config.bugHint() || reportBug() == null) {
            return null;
        }
        return fill(BUG_HINT, "tool", reportBug());
    }

    boolean wantsHint(Map<String, Object> result) {
        if (Boolean.TRUE.equals(result.get("isError"))) {
            return true;
        }
        Predicate<Map<String, Object>> hook = config.shouldHint();
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(result);
        } catch (RuntimeException e) {
            Logging.warn(LOGGER, "should_hint failed: " + Logging.describe(e));
            return false;
        }
    }

    /** Turn the arguments of a feedback call into a report, or refuse it. */
    Object build(
            String tool,
            Map<String, Object> args,
            String client,
            String traceId,
            Map<String, Object> domain,
            Set<String> knownTools) {
        boolean isBug = tool.equals(reportBug());
        List<String> required = isBug ? BUG_REQUIRED : FEATURE_REQUIRED;
        // "none" is what the schema offers an agent that reports no tool; as a tool name it, or
        // any other none-like text, would mislead a dashboard, unless the server did register a
        // tool by that name.
        String toolText = trim(textOf(args.get("tool_name")));
        boolean noTool = noneLike(toolText) && !(knownTools != null && knownTools.contains(toolText));
        // A bug report that says "no tool" and names no actual problem is the shape a model that
        // is made to call a tool files. It is kept as a report with the category `empty`, not
        // refused: an `actual` that is empty, none-like or one word is then not a missing field.
        // A report without any `tool_name` is still refused for that field.
        boolean emptyReport = isBug && !toolText.isEmpty() && noTool && namesNoProblem(args.get("actual"));
        List<String> missing = new ArrayList<>();
        for (String key : required) {
            if (trim(textOf(args.get(key))).isEmpty() && !(emptyReport && key.equals("actual"))) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            return new Refusal("Missing required arguments: " + String.join(", ", missing));
        }
        String kind;
        String category;
        List<String> fields;
        if (isBug) {
            kind = Semconv.FEEDBACK_TYPE_BUG;
            category = oneOf(
                    args.containsKey("category") ? args.get("category") : "error",
                    AGENT_BUG_CATEGORIES,
                    DEFAULT_CATEGORY);
            if (emptyReport) {
                category = CATEGORY_EMPTY;
            }
            fields = BUG_FIELDS;
        } else {
            kind = Semconv.FEEDBACK_TYPE_FEATURE_REQUEST;
            category = oneOf(args.containsKey("kind") ? args.get("kind") : "other", FEATURE_KINDS, DEFAULT_CATEGORY);
            fields = FEATURE_FIELDS;
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : fields) {
            values.put(key, textOf(args.get(key)));
        }
        if (noTool && values.containsKey("tool_name")) {
            values.put("tool_name", "");
        }
        String arguments = values.getOrDefault("arguments", "");
        if (!arguments.isEmpty()) {
            values.put("arguments", redactArguments(arguments));
        }
        return new FeedbackReport(
                UUID.randomUUID().toString().replace("-", ""),
                kind,
                category,
                oneOf(args.get("severity"), SEVERITIES, DEFAULT_SEVERITY),
                values.getOrDefault("summary", ""),
                values.getOrDefault("goal", ""),
                values.getOrDefault("tool_name", ""),
                values.getOrDefault("actual", ""),
                values.getOrDefault("expected", ""),
                values.getOrDefault("arguments", ""),
                values.getOrDefault("proposal", ""),
                values.getOrDefault("workaround", ""),
                values.getOrDefault("model", ""),
                client == null ? "" : client,
                traceId,
                domain);
    }

    /** The failed call's arguments are content; redact them like any other. */
    private String redactArguments(String text) {
        Object parsed;
        try {
            parsed = Json.parse(text);
        } catch (IllegalArgumentException e) {
            return text;
        }
        return Json.dumps(redactor.redact(parsed));
    }

    /**
     * The {@code tools/call} result of an accepted report. A bug report with the category {@code
     * empty} gets the empty-report message instead of the thanks, on every path that records a
     * report.
     */
    Map<String, Object> reply(FeedbackReport report) {
        String template = report.category().equals(CATEGORY_EMPTY)
                ? (config.emptyReportMessage() != null ? config.emptyReportMessage() : EMPTY_REPORT_MESSAGE)
                : REPLY_MESSAGE;
        String message = fill(
                fill(template, "team", config.team()),
                "tool",
                reportBug() != null ? reportBug() : McpConfig.REPORT_BUG);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("report_id", report.id());
        body.put("message", message);
        return textResult(Json.dumps(body), false);
    }

    static Map<String, Object> textResult(String text, boolean isError) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "text");
        item.put("text", text);
        List<Object> content = new ArrayList<>();
        content.add(item);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", content);
        if (isError) {
            result.put("isError", true);
        }
        return result;
    }

    /** Send the report to the log and the hook. */
    void publish(FeedbackReport report) {
        if (config.logReports()) {
            Logging.info(LOGGER, report.logLine());
        }
        Consumer<FeedbackReport> hook = config.onFeedback();
        if (hook != null) {
            try {
                hook.accept(report);
            } catch (RuntimeException e) {
                Logging.warn(LOGGER, "on_feedback failed: " + Logging.describe(e));
            }
        }
    }

    private static String fill(String template, String slot, String value) {
        return template.replace("{" + slot + "}", value);
    }

    private static String oneOf(Object value, List<String> allowed, String fallback) {
        String text = value instanceof String s ? s : value != null ? Json.dumps(value) : "";
        text = trim(text).toLowerCase(Locale.ROOT);
        return allowed.contains(text) ? text : fallback;
    }

    /** Empty, or a word an agent writes for "no value" (none, n/a, null, -). */
    private static boolean noneLike(String value) {
        return NONE_LIKE.contains(trim(value).toLowerCase(Locale.ROOT));
    }

    /**
     * An {@code actual} that describes nothing: none-like, or one word. An agent that is made to
     * call a tool fills the field with one token (a placeholder, a stand-in word); a problem it
     * saw takes a sentence.
     */
    private static boolean namesNoProblem(Object value) {
        String text = trim(textOf(value));
        return NONE_LIKE.contains(text.toLowerCase(Locale.ROOT))
                || !WHITE_SPACE.matcher(text).find();
    }

    private static String trim(String text) {
        return TRIM.matcher(text).replaceAll("");
    }

    private static String textOf(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        return Json.dumps(value);
    }
}
