// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.core.Content;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Options of the MCP module.
 *
 * <p>Code options win over environment variables, which win over defaults. An option that is not
 * set takes the environment, then the default. The names and defaults are the contract in {@code
 * spec/mcp}; they are the names of the other languages in camel case.
 *
 * <pre>{@code
 * McpConfig config = McpConfig.builder()
 *     .metricAttributes(List.of("example.tenant"))
 *     .attributesProvider(request -> Map.of("example.tenant", tenantOf(request.headers())))
 *     .build();
 * }</pre>
 */
public final class McpConfig {

    public static final String ENV_INTENT = "OODLE_MCP_INTENT";
    public static final String ENV_FEEDBACK = "OODLE_MCP_FEEDBACK";
    public static final String ENV_CAPTURE_CONTENT = "OODLE_MCP_CAPTURE_CONTENT";
    public static final String ENV_OTEL_CAPTURE_CONTENT = "OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT";
    public static final String ENV_MAX_CONTENT_CHARS = "OODLE_MCP_MAX_CONTENT_CHARS";
    public static final String ENV_CAPTURE_TOOL_DEFINITIONS = "OODLE_MCP_CAPTURE_TOOL_DEFINITIONS";

    public static final String DEFAULT_INTENT_DESCRIPTION =
            "Why you call this: the user's goal. Example: 'find why checkout errors rose'.";
    public static final String DEFAULT_TEAM = "the maintainers of this server";
    public static final String REPORT_BUG = "report_bug";
    public static final String REQUEST_FEATURE = "request_feature";

    private static final Set<String> FALSE = Set.of("false", "0", "no", "off");
    private static final Set<String> TRUE = Set.of("true", "1", "yes", "on");

    /**
     * Gives the domain attributes of one message. It runs before the span starts, so it must be
     * synchronous and fast. A {@code null} return, an exception or a value that is not an
     * attribute type leaves the attributes out; the call still runs.
     */
    @FunctionalInterface
    public interface AttributesProvider {
        Map<String, ?> attributes(ProviderRequest request);
    }

    final Boolean captureContent;
    final Boolean captureToolDefinitions;
    final Integer maxContentChars;
    final List<String> redactKeys;
    final List<String> keepKeys;
    final Boolean traceNotifications;
    final Boolean augmentInstructions;
    final IntentConfig intent;
    final FeedbackConfig feedback;
    final Map<String, Object> attributes;
    final AttributesProvider attributesProvider;
    final List<String> baggageAttributes;
    final List<String> metricAttributes;

    private McpConfig(Builder b) {
        this.captureContent = b.captureContent;
        this.captureToolDefinitions = b.captureToolDefinitions;
        this.maxContentChars = b.maxContentChars;
        this.redactKeys = List.copyOf(b.redactKeys);
        this.keepKeys = List.copyOf(b.keepKeys);
        this.traceNotifications = b.traceNotifications;
        this.augmentInstructions = b.augmentInstructions;
        this.intent = b.intent;
        this.feedback = b.feedback;
        this.attributes = new LinkedHashMap<>(b.attributes);
        this.attributesProvider = b.attributesProvider;
        this.baggageAttributes = List.copyOf(b.baggageAttributes);
        this.metricAttributes = List.copyOf(b.metricAttributes);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Every option at its default. */
    public static McpConfig defaults() {
        return builder().build();
    }

    /** Resolve the options against the process environment. */
    public Settings resolve() {
        return resolve(System::getenv);
    }

    /** Resolve the options against the given environment. */
    public Settings resolve(Function<String, String> environment) {
        return new Settings(
                captureContent(environment),
                // Its own switch, not captureContent: a tool definition is what the server gives
                // every client, not data of a user.
                enabledAfterEnvironment(
                        captureToolDefinitions == null || captureToolDefinitions,
                        environment,
                        ENV_CAPTURE_TOOL_DEFINITIONS),
                maxContentChars(environment),
                redactKeys,
                keepKeys,
                traceNotifications != null && traceNotifications,
                augmentInstructions == null || augmentInstructions,
                (intent == null ? IntentConfig.builder().build() : intent).resolve(environment),
                (feedback == null ? FeedbackConfig.builder().build() : feedback).resolve(environment),
                // Not Map.copyOf: a host can give a null value, which the domain rules drop.
                Collections.unmodifiableMap(new LinkedHashMap<>(attributes)),
                attributesProvider,
                baggageAttributes,
                Set.copyOf(metricAttributes));
    }

    private boolean captureContent(Function<String, String> environment) {
        // Code wins. Then the SDK switch. Then the standard OpenTelemetry switch, which can only
        // turn capture off: a user who set it asked for less data, never for more than the SDK
        // switch allows.
        if (captureContent != null) {
            return captureContent;
        }
        if (Boolean.FALSE.equals(envFlag(environment, ENV_CAPTURE_CONTENT))) {
            return false;
        }
        return !Boolean.FALSE.equals(envFlag(environment, ENV_OTEL_CAPTURE_CONTENT));
    }

    private int maxContentChars(Function<String, String> environment) {
        if (maxContentChars != null) {
            return maxContentChars;
        }
        String raw = environment.apply(ENV_MAX_CONTENT_CHARS);
        if (raw != null && raw.trim().matches("\\d+")) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                return Content.DEFAULT_MAX_CONTENT_CHARS;
            }
        }
        return Content.DEFAULT_MAX_CONTENT_CHARS;
    }

    /** Read a boolean environment variable; {@code null} when unset or unreadable. */
    static Boolean envFlag(Function<String, String> environment, String name) {
        String raw = environment.apply(name);
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (FALSE.contains(value)) {
            return false;
        }
        if (TRUE.contains(value)) {
            return true;
        }
        return null;
    }

    static boolean enabledAfterEnvironment(boolean enabled, Function<String, String> environment, String name) {
        // The environment turns a feature off, never on: an operator can quiet a deployment,
        // but code that asked for a feature off stays off.
        return Boolean.FALSE.equals(envFlag(environment, name)) ? false : enabled;
    }

    /** Builds an {@link McpConfig}. Every option is optional. */
    public static final class Builder {
        private Boolean captureContent;
        private Boolean captureToolDefinitions;
        private Integer maxContentChars;
        private final List<String> redactKeys = new ArrayList<>();
        private final List<String> keepKeys = new ArrayList<>();
        private Boolean traceNotifications;
        private Boolean augmentInstructions;
        private IntentConfig intent;
        private FeedbackConfig feedback;
        private final Map<String, Object> attributes = new LinkedHashMap<>();
        private AttributesProvider attributesProvider;
        private final List<String> baggageAttributes = new ArrayList<>();
        private final List<String> metricAttributes = new ArrayList<>();

        private Builder() {}

        /** Record tool arguments, results, prompt arguments and resource contents. On by default. */
        public Builder captureContent(boolean value) {
            this.captureContent = value;
            return this;
        }

        /**
         * Record the tools of each {@code tools/list} reply as {@code gen_ai.tool.definitions} on its
         * span. On by default; not turned off by {@link #captureContent(boolean)}.
         */
        public Builder captureToolDefinitions(boolean value) {
            this.captureToolDefinitions = value;
            return this;
        }

        /** The limit of each content attribute, in Unicode code points. Default 4000. */
        public Builder maxContentChars(int value) {
            this.maxContentChars = value;
            return this;
        }

        /** More credential-like keys to redact. */
        public Builder redactKeys(Iterable<String> keys) {
            keys.forEach(redactKeys::add);
            return this;
        }

        /** Keys the credential rule must keep, such as pagination tokens. */
        public Builder keepKeys(Iterable<String> keys) {
            keys.forEach(keepKeys::add);
            return this;
        }

        /** Give notifications a span. Off by default, to keep traces small. */
        public Builder traceNotifications(boolean value) {
            this.traceNotifications = value;
            return this;
        }

        /** Append the intent and feedback text to the server instructions. On by default. */
        public Builder augmentInstructions(boolean value) {
            this.augmentInstructions = value;
            return this;
        }

        /** Turn the intent argument on or off. */
        public Builder intent(boolean enabled) {
            this.intent = IntentConfig.builder().enabled(enabled).build();
            return this;
        }

        public Builder intent(IntentConfig value) {
            this.intent = value;
            return this;
        }

        /** Turn the feedback tools on or off. */
        public Builder feedback(boolean enabled) {
            this.feedback = FeedbackConfig.builder().enabled(enabled).build();
            return this;
        }

        public Builder feedback(FeedbackConfig value) {
            this.feedback = value;
            return this;
        }

        /** Static domain attributes, added to every span the SDK opens. */
        public Builder attributes(Map<String, ?> values) {
            attributes.putAll(values);
            return this;
        }

        /** Domain attributes for each message. See {@link AttributesProvider}. */
        public Builder attributesProvider(AttributesProvider provider) {
            this.attributesProvider = provider;
            return this;
        }

        /** Baggage keys to copy onto each span. */
        public Builder baggageAttributes(Iterable<String> keys) {
            keys.forEach(baggageAttributes::add);
            return this;
        }

        /** Domain keys that also go on the metrics. Each value is a new series. */
        public Builder metricAttributes(Iterable<String> keys) {
            keys.forEach(metricAttributes::add);
            return this;
        }

        public McpConfig build() {
            return new McpConfig(this);
        }
    }

    /** The optional intent argument on each tool ({@code spec/mcp/intent.md}). */
    public static final class IntentConfig {
        final Boolean enabled;
        final String property;
        final String description;
        final List<String> excludeTools;
        final List<String> recoverFromJsonArgs;

        private IntentConfig(IntentBuilder b) {
            this.enabled = b.enabled;
            this.property = b.property;
            this.description = b.description;
            this.excludeTools = List.copyOf(b.excludeTools);
            this.recoverFromJsonArgs = List.copyOf(b.recoverFromJsonArgs);
        }

        public static IntentBuilder builder() {
            return new IntentBuilder();
        }

        Settings.IntentSettings resolve(Function<String, String> environment) {
            return new Settings.IntentSettings(
                    enabledAfterEnvironment(enabled == null || enabled, environment, ENV_INTENT),
                    property == null ? "intent" : property,
                    description == null ? DEFAULT_INTENT_DESCRIPTION : description,
                    Set.copyOf(excludeTools),
                    recoverFromJsonArgs);
        }
    }

    /** Builds an {@link IntentConfig}. */
    public static final class IntentBuilder {
        private Boolean enabled;
        private String property;
        private String description;
        private final List<String> excludeTools = new ArrayList<>();
        private final List<String> recoverFromJsonArgs = new ArrayList<>();

        private IntentBuilder() {}

        public IntentBuilder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        /** The name of the argument. Default {@code intent}. */
        public IntentBuilder property(String value) {
            this.property = value;
            return this;
        }

        /** The description sent in each tool schema. */
        public IntentBuilder description(String value) {
            this.description = value;
            return this;
        }

        /** Tools that do not get the argument. */
        public IntentBuilder excludeTools(Iterable<String> tools) {
            tools.forEach(excludeTools::add);
            return this;
        }

        /** String arguments that hold JSON, in which an intent is looked for. */
        public IntentBuilder recoverFromJsonArgs(Iterable<String> names) {
            names.forEach(recoverFromJsonArgs::add);
            return this;
        }

        public IntentConfig build() {
            return new IntentConfig(this);
        }
    }

    /**
     * The report_bug and request_feature tools ({@code spec/mcp/feedback.schema.json}).
     *
     * <p>{@code reportBug} and {@code requestFeature} hold the tool names; {@code null} turns one
     * tool off. {@code team} fills the {@code {team}} slot of the default descriptions and the
     * reply; a per-tool description replaces the default text as a whole.
     */
    public static final class FeedbackConfig {
        final Boolean enabled;
        final String reportBug;
        final boolean reportBugSet;
        final String requestFeature;
        final boolean requestFeatureSet;
        final String team;
        final String reportBugDescription;
        final String requestFeatureDescription;
        final String emptyReportMessage;
        final Boolean bugHint;
        final Boolean logReports;
        final Consumer<FeedbackReport> onFeedback;
        final Predicate<Map<String, Object>> shouldHint;

        private FeedbackConfig(FeedbackBuilder b) {
            this.enabled = b.enabled;
            this.reportBug = b.reportBug;
            this.reportBugSet = b.reportBugSet;
            this.requestFeature = b.requestFeature;
            this.requestFeatureSet = b.requestFeatureSet;
            this.team = b.team;
            this.reportBugDescription = b.reportBugDescription;
            this.requestFeatureDescription = b.requestFeatureDescription;
            this.emptyReportMessage = b.emptyReportMessage;
            this.bugHint = b.bugHint;
            this.logReports = b.logReports;
            this.onFeedback = b.onFeedback;
            this.shouldHint = b.shouldHint;
        }

        public static FeedbackBuilder builder() {
            return new FeedbackBuilder();
        }

        Settings.FeedbackSettings resolve(Function<String, String> environment) {
            return new Settings.FeedbackSettings(
                    enabledAfterEnvironment(enabled == null || enabled, environment, ENV_FEEDBACK),
                    reportBugSet ? reportBug : REPORT_BUG,
                    requestFeatureSet ? requestFeature : REQUEST_FEATURE,
                    team == null ? DEFAULT_TEAM : team,
                    reportBugDescription,
                    requestFeatureDescription,
                    emptyReportMessage,
                    bugHint == null || bugHint,
                    logReports == null || logReports,
                    onFeedback,
                    shouldHint);
        }
    }

    /** Builds a {@link FeedbackConfig}. */
    public static final class FeedbackBuilder {
        private Boolean enabled;
        private String reportBug;
        private boolean reportBugSet;
        private String requestFeature;
        private boolean requestFeatureSet;
        private String team;
        private String reportBugDescription;
        private String requestFeatureDescription;
        private String emptyReportMessage;
        private Boolean bugHint;
        private Boolean logReports;
        private Consumer<FeedbackReport> onFeedback;
        private Predicate<Map<String, Object>> shouldHint;

        private FeedbackBuilder() {}

        public FeedbackBuilder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        /** The name of the bug tool; {@code null} turns the tool off. */
        public FeedbackBuilder reportBug(String name) {
            this.reportBug = name == null || name.isEmpty() ? null : name;
            this.reportBugSet = true;
            return this;
        }

        /** The name of the feature tool; {@code null} turns the tool off. */
        public FeedbackBuilder requestFeature(String name) {
            this.requestFeature = name == null || name.isEmpty() ? null : name;
            this.requestFeatureSet = true;
            return this;
        }

        /** Who gets the reports, for the tool descriptions and the reply. */
        public FeedbackBuilder team(String value) {
            this.team = value;
            return this;
        }

        public FeedbackBuilder reportBugDescription(String value) {
            this.reportBugDescription = value;
            return this;
        }

        public FeedbackBuilder requestFeatureDescription(String value) {
            this.requestFeatureDescription = value;
            return this;
        }

        /**
         * The reply to a bug report with the category {@code empty} (no tool, no problem). {@code
         * {tool}} takes the report_bug name and {@code {team}} the team.
         */
        public FeedbackBuilder emptyReportMessage(String value) {
            this.emptyReportMessage = value;
            return this;
        }

        /** Add a line that names the bug tool to each failed tool result. On by default. */
        public FeedbackBuilder bugHint(boolean value) {
            this.bugHint = value;
            return this;
        }

        /** Write each report to the {@code oodle_sdk.mcp.feedback} logger. On by default. */
        public FeedbackBuilder logReports(boolean value) {
            this.logReports = value;
            return this;
        }

        /** Called once for each accepted report. */
        public FeedbackBuilder onFeedback(Consumer<FeedbackReport> hook) {
            this.onFeedback = hook;
            return this;
        }

        /** Add the bug hint to a result that is not {@code isError}. */
        public FeedbackBuilder shouldHint(Predicate<Map<String, Object>> hook) {
            this.shouldHint = hook;
            return this;
        }

        public FeedbackConfig build() {
            return new FeedbackConfig(this);
        }
    }

    /** The options after resolution: no unset option and no shorthand. */
    public record Settings(
            boolean captureContent,
            boolean captureToolDefinitions,
            int maxContentChars,
            List<String> redactKeys,
            List<String> keepKeys,
            boolean traceNotifications,
            boolean augmentInstructions,
            IntentSettings intent,
            FeedbackSettings feedback,
            Map<String, Object> attributes,
            AttributesProvider attributesProvider,
            List<String> baggageAttributes,
            Set<String> metricAttributes) {

        /** The resolved intent options. */
        public record IntentSettings(
                boolean enabled,
                String property,
                String description,
                Set<String> excludeTools,
                List<String> recoverFromJsonArgs) {}

        /** The resolved feedback options. A tool name of {@code null} means the tool is off. */
        public record FeedbackSettings(
                boolean enabled,
                String reportBug,
                String requestFeature,
                String team,
                String reportBugDescription,
                String requestFeatureDescription,
                String emptyReportMessage,
                boolean bugHint,
                boolean logReports,
                Consumer<FeedbackReport> onFeedback,
                Predicate<Map<String, Object>> shouldHint) {

            /** The names of the feedback tools that are on. */
            public Set<String> toolNames() {
                if (!enabled) {
                    return Set.of();
                }
                Set<String> names = new LinkedHashSet<>();
                if (reportBug != null) {
                    names.add(reportBug);
                }
                if (requestFeature != null) {
                    names.add(requestFeature);
                }
                return names;
            }
        }
    }
}
