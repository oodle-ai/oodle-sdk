// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.Version;
import ai.oodle.sdk.core.Content;
import ai.oodle.sdk.core.Logging;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapPropagator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/** The parts that the server core and the client core share. */
public abstract class CoreBase {

    /** The name of the tracer and of the meter. */
    public static final String TRACER_NAME = "oodle_sdk.mcp";

    final McpConfig.Settings settings;
    final Content.Redactor redactor;
    final DomainAttributes domain;
    final Feedback feedback;
    final Intent intent;
    private final CoreOptions options;
    private volatile Telemetry telemetry;

    /** The tracer, the instruments and the propagator, read at the first use. */
    record Telemetry(Tracer tracer, Instruments instruments, TextMapPropagator propagator) {}

    CoreBase(McpConfig.Settings settings, CoreOptions options) {
        this.settings = settings;
        this.options = options == null ? CoreOptions.global() : options;
        this.redactor = new Content.Redactor(settings.redactKeys(), settings.keepKeys());
        this.domain = new DomainAttributes(settings);
        this.feedback = new Feedback(settings.feedback(), redactor);
        this.intent = new Intent(settings.intent(), feedback.toolNames());
    }

    static McpConfig.Settings settingsOf(McpConfig config) {
        return (config == null ? McpConfig.defaults() : config).resolve();
    }

    /** The resolved options. */
    public McpConfig.Settings settings() {
        return settings;
    }

    /** The intent rules, for a wrapper tool that takes an intent out of nested arguments. */
    public Intent intent() {
        return intent;
    }

    /** The feedback tools of this core. */
    public Feedback feedback() {
        return feedback;
    }

    static double now() {
        return System.nanoTime() / 1e9;
    }

    Telemetry telemetry() {
        Telemetry value = telemetry;
        if (value == null) {
            synchronized (this) {
                value = telemetry;
                if (value == null) {
                    OpenTelemetry otel = options.openTelemetry();
                    value = new Telemetry(
                            otel.getTracerProvider()
                                    .tracerBuilder(TRACER_NAME)
                                    .setInstrumentationVersion(Version.VERSION)
                                    .build(),
                            new Instruments(otel.getMeterProvider()),
                            otel.getPropagators().getTextMapPropagator());
                    telemetry = value;
                }
            }
        }
        return value;
    }

    Tracer tracer() {
        return telemetry().tracer();
    }

    Instruments instruments() {
        return telemetry().instruments();
    }

    TextMapPropagator propagator() {
        return telemetry().propagator();
    }

    String content(Object value) {
        return Content.contentAttribute(value, redactor, settings.maxContentChars());
    }

    /** Record the duration and the sizes of one finished message. */
    abstract void recordMetrics(Operation op, double seconds);

    // -- shared attribute building -------------------------------------------

    Map<String, Object> targetAttributes(MessageFacts facts, TransportInfo transport) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put(Semconv.MCP_METHOD_NAME, facts.method);
        if (facts.toolName != null) {
            attrs.put(Semconv.GEN_AI_TOOL_NAME, facts.toolName);
            attrs.put(Semconv.GEN_AI_OPERATION_NAME, Semconv.OPERATION_EXECUTE_TOOL);
        }
        if (facts.promptName != null) {
            attrs.put(Semconv.GEN_AI_PROMPT_NAME, facts.promptName);
        }
        if (Semconv.RESOURCE_URI_METHODS.contains(facts.method) && facts.params.get("uri") instanceof String uri) {
            attrs.put(Semconv.MCP_RESOURCE_URI, uri);
        }
        if (facts.intent != null) {
            attrs.put(Semconv.GEN_AI_TOOL_CALL_INTENT, Content.take(facts.intent, settings.maxContentChars()));
        }
        if (settings.captureContent()) {
            Object args = facts.params.get("arguments");
            if (facts.method.equals(Semconv.METHOD_TOOLS_CALL) && args != null) {
                attrs.put(Semconv.GEN_AI_TOOL_CALL_ARGUMENTS, content(args));
            }
            if (facts.method.equals(Semconv.METHOD_PROMPTS_GET) && args != null) {
                attrs.put(Semconv.GEN_AI_PROMPT_VARIABLES, content(args));
            }
        }
        attrs.put(Semconv.NETWORK_TRANSPORT, transport.networkTransport());
        if (transport.isHttp()) {
            attrs.put(Semconv.NETWORK_PROTOCOL_NAME, Semconv.PROTOCOL_HTTP);
            HttpInfo http = transport.http();
            if (http != null
                    && http.httpVersion() != null
                    && !http.httpVersion().isEmpty()) {
                attrs.put(Semconv.NETWORK_PROTOCOL_VERSION, http.httpVersion());
            }
        }
        String sessionId = transport.session().sessionId();
        if (sessionId != null && !sessionId.isEmpty()) {
            attrs.put(Semconv.MCP_SESSION_ID, sessionId);
        }
        if (facts.clientName != null && !facts.clientName.isEmpty()) {
            attrs.put(Semconv.MCP_CLIENT_NAME, facts.clientName);
        }
        if (facts.clientVersion != null && !facts.clientVersion.isEmpty()) {
            attrs.put(Semconv.MCP_CLIENT_VERSION, facts.clientVersion);
        }
        return attrs;
    }

    static String spanName(MessageFacts facts) {
        String target = facts.toolName != null ? facts.toolName : facts.promptName;
        return target != null && !target.isEmpty() ? facts.method + " " + target : facts.method;
    }

    static void requestIdAttr(Map<String, Object> message, Map<String, Object> attrs) {
        String rid = Messages.requestId(message);
        if (rid != null) {
            attrs.put(Semconv.JSONRPC_REQUEST_ID, rid);
        }
    }

    // -- the execute_tool helper ----------------------------------------------

    /** The work the {@code execute_tool} helper runs. */
    @FunctionalInterface
    public interface ToolFunction<T, E extends Exception> {
        T apply(ToolRun run) throws E;
    }

    /**
     * Run {@code fn} inside an {@code execute_tool {tool}} span under the current context.
     *
     * <p>A host that runs tools behind a wrapper tool uses this for each real tool run. The span
     * copies the intent, the client identity and the domain attributes of the enclosing request,
     * so a query on the tool span finds them. A {@link CompletionStage} that {@code fn} returns
     * keeps the span open until it completes. An exception sets {@code error.type} to its class
     * name and the status to ERROR, and goes on to the caller.
     */
    public <T, E extends Exception> T toolSpan(String toolName, Map<String, Object> args, ToolFunction<T, E> fn)
            throws E {
        Map<String, Object> attrs = new LinkedHashMap<>();
        InboundMessage inbound = Context.current().get(InboundMessage.KEY);
        if (inbound != null) {
            attrs.putAll(inbound.facts.domain);
            for (String key :
                    List.of(Semconv.GEN_AI_TOOL_CALL_INTENT, Semconv.MCP_CLIENT_NAME, Semconv.MCP_CLIENT_VERSION)) {
                Object value = inbound.facts.attributes.get(key);
                if (value != null) {
                    attrs.put(key, value);
                }
            }
        }
        attrs.put(Semconv.GEN_AI_OPERATION_NAME, Semconv.OPERATION_EXECUTE_TOOL);
        attrs.put(Semconv.GEN_AI_TOOL_NAME, toolName);
        if (args != null && settings.captureContent()) {
            attrs.put(Semconv.GEN_AI_TOOL_CALL_ARGUMENTS, content(args));
        }
        Span span = tracer().spanBuilder(Semconv.OPERATION_EXECUTE_TOOL + " " + toolName)
                .setSpanKind(SpanKind.INTERNAL)
                .setAllAttributes(Attrs.toOtel(attrs))
                .startSpan();
        ToolRun run = new ToolRun(span, this);
        T result;
        try (Scope ignored = Context.current().with(span).makeCurrent()) {
            result = fn.apply(run);
        } catch (Exception | Error e) {
            failed(span, e);
            span.end();
            throw e;
        }
        if (result instanceof CompletionStage<?> stage) {
            stage.whenComplete((value, error) -> {
                if (error != null) {
                    failed(span, unwrap(error));
                }
                span.end();
            });
            return result;
        }
        span.end();
        return result;
    }

    private static Throwable unwrap(Throwable error) {
        if (error instanceof java.util.concurrent.CompletionException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private static void failed(Span span, Throwable error) {
        span.setAttribute(Semconv.ERROR_TYPE, Logging.errorType(error));
        span.setStatus(StatusCode.ERROR, Logging.errorMessage(error));
    }
}
