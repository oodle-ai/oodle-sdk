// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Content;
import ai.oodle.sdk.core.JsonValue;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The server side of the MCP module: one JSON-RPC message in, spans, metrics and rewrites out.
 *
 * <p>The core never touches an MCP library. A library hook gives it the message and the transport
 * facts, dispatches the request the core hands back, and gives the core the reply. The golden
 * fixtures in {@code spec/fixtures} drive the core the same way, so they hold for every library
 * version.
 *
 * <pre>{@code
 * InboundMessage inbound = core.receive(message, transport);
 * Map<String, Object> reply = null;
 * if (inbound.dispatch() != null) {
 *     try (Scope scope = inbound.context().makeCurrent()) {
 *         reply = handler.handle(inbound.dispatch());
 *     }
 * }
 * Map<String, Object> wireReply = inbound.complete(reply);
 * }</pre>
 */
public final class ServerCore extends CoreBase {

    private final ServerRegistry registry;
    final Instruments.ClientNames clientNames = new Instruments.ClientNames();
    final ToolCatalog toolCatalog = new ToolCatalog();
    private volatile boolean catalogObserved;

    public ServerCore() {
        this((McpConfig) null, null, null);
    }

    public ServerCore(McpConfig config) {
        this(config, null, null);
    }

    public ServerCore(McpConfig config, ServerRegistry registry, CoreOptions options) {
        this(settingsOf(config), registry, options);
    }

    public ServerCore(McpConfig.Settings settings, ServerRegistry registry, CoreOptions options) {
        super(settings, options);
        this.registry = registry == null ? new ServerRegistry() : registry;
    }

    public ServerRegistry registry() {
        return registry;
    }

    // -- receive ---------------------------------------------------------------

    /** Start the handling of one message. See the class comment. */
    public InboundMessage receive(Map<String, Object> message, TransportInfo transport) {
        double started = now();
        String method = message.get("method") instanceof String text ? text : "";
        boolean notification = Messages.isNotification(message);
        if (notification && !settings.traceNotifications()) {
            return new InboundMessage(
                    this,
                    new MessageFacts(method),
                    Span.getInvalid(),
                    Context.current(),
                    transport,
                    new LinkedHashMap<>(message),
                    false,
                    started);
        }

        Map<String, Object> params = Messages.paramsOf(message);
        Map<String, Object> meta = Messages.metaOf(params);
        SessionState session = transport.session();
        learnFromRequest(method, params, session);

        String toolName = method.equals(Semconv.METHOD_TOOLS_CALL) ? JsonValue.asStr(params.get("name")) : null;
        String promptName = method.equals(Semconv.METHOD_PROMPTS_GET) ? JsonValue.asStr(params.get("name")) : null;

        String intentValue = null;
        Map<String, Object> args = JsonValue.asObject(params.get("arguments"));
        if (toolName != null && args != null) {
            intentValue = intent.take(toolName, args);
            params.put("arguments", args);
        }

        String[] client = clientIdentity(method, params, meta, transport);
        Parent parent = parentOf(meta, transport);

        MessageFacts facts = new MessageFacts(method);
        facts.params = params;
        facts.meta = meta;
        facts.toolName = toolName;
        facts.promptName = promptName;
        facts.intent = intentValue;
        facts.clientName = client[0];
        facts.clientVersion = client[1];
        ProviderRequest request = new ProviderRequest(
                method,
                java.util.Collections.unmodifiableMap(params),
                java.util.Collections.unmodifiableMap(meta),
                toolName,
                promptName,
                client[0],
                client[1],
                session.sessionId(),
                transport.http() != null ? transport.http().headers() : Map.of());
        facts.domain = domain.forMessage(request, parent.context);

        Map<String, Object> attrs = new LinkedHashMap<>(facts.domain);
        attrs.putAll(targetAttributes(facts, transport));
        requestIdAttr(message, attrs);
        String version = protocolVersion(params, meta, transport);
        if (version != null && !version.isEmpty()) {
            attrs.put(Semconv.MCP_PROTOCOL_VERSION, version);
        }
        HttpInfo http = transport.http();
        if (http != null) {
            String address = http.clientAddress();
            if (address != null && !address.isEmpty()) {
                attrs.put(Semconv.CLIENT_ADDRESS, address);
            }
            String userAgent = http.header("user-agent");
            if (userAgent != null && !userAgent.isEmpty()) {
                attrs.put(Semconv.USER_AGENT_ORIGINAL, userAgent);
            }
        }
        facts.attributes.putAll(attrs);

        SpanBuilder builder = tracer().spanBuilder(spanName(facts))
                .setSpanKind(SpanKind.SERVER)
                .setParent(parent.context)
                .setAllAttributes(Attrs.toOtel(attrs));
        for (SpanContext link : parent.links) {
            builder.addLink(link);
        }
        Span span = builder.startSpan();
        Context context = parent.context.with(span);

        Map<String, Object> dispatch = new LinkedHashMap<>(message);
        if (!params.isEmpty() || message.containsKey("params")) {
            dispatch.put("params", params);
        }
        InboundMessage inbound = new InboundMessage(this, facts, span, context, transport, dispatch, true, started);
        // The message as received: with the intent and the _meta, which the handler does not
        // see.
        inbound.received = message;
        inbound.setRequestSize(message);
        if (toolName != null && feedback.isFeedbackTool(toolName)) {
            inbound.dispatch = null;
            inbound.answer = answerFeedback(inbound, message, toolName, params);
        }
        return inbound;
    }

    // -- feedback --------------------------------------------------------------

    private Map<String, Object> answerFeedback(
            InboundMessage inbound, Map<String, Object> message, String toolName, Map<String, Object> params) {
        Map<String, Object> args = JsonValue.asObject(params.get("arguments"));
        Map<String, Object> result;
        // The report reads the request from the context the handler would have run in.
        try (Scope ignored = inbound.context().makeCurrent()) {
            result = recordFeedback(toolName, args == null ? new LinkedHashMap<>() : args, null);
        }
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        if (message.containsKey("id")) {
            reply.put("id", message.get("id"));
        }
        reply.put("result", result);
        return reply;
    }

    /**
     * Record a feedback report and give the {@code tools/call} result for it.
     *
     * <p>For a host that receives a feedback call through its own code: a wrapper tool that
     * dispatches to the real tools, a code runner, or an agent path outside MCP. {@code toolName}
     * is the configured name of the feedback tool ({@code report_bug} or {@code request_feature}).
     * An explicit {@code client} wins; otherwise the report names the client of the current
     * request. Inside a request the report joins its trace and takes its domain attributes;
     * outside one the trace id is empty and the domain comes from the provider, the baggage and the
     * static attributes. The result is the reply the SDK gives to a direct call: the report id and
     * a message, or a refusal with {@code isError} when a required argument is missing.
     *
     * @throws IllegalArgumentException when {@code toolName} is not a feedback tool of this server
     */
    public Map<String, Object> recordFeedback(String toolName, Map<String, Object> args, String client) {
        if (!feedback.isFeedbackTool(toolName)) {
            throw new IllegalArgumentException(toolName + " is not a feedback tool of this server");
        }
        InboundMessage inbound = InboundMessage.current();
        Span span = inbound != null ? inbound.span : Span.current();
        SpanContext spanContext = span.getSpanContext();
        String traceId = spanContext.isValid() && spanContext.isSampled() ? spanContext.getTraceId() : "";
        String reportClient = client != null ? client : inbound != null ? inbound.facts.clientName : null;
        Map<String, Object> reportDomain = inbound != null
                ? inbound.facts.domain
                : domain.forMessage(
                        new ProviderRequest(
                                Semconv.METHOD_TOOLS_CALL,
                                java.util.Collections.unmodifiableMap(args),
                                Map.of(),
                                toolName,
                                null,
                                reportClient,
                                null,
                                null,
                                Map.of()),
                        Context.current());
        Object built = feedback.build(toolName, args, reportClient, traceId, reportDomain, registry.knownTools());
        if (built instanceof Feedback.Refusal refusal) {
            return Feedback.textResult(refusal.text(), true);
        }
        return publishFeedback(toolName, args, (FeedbackReport) built);
    }

    /**
     * Record the intent of the current request after the fact.
     *
     * <p>A wrapper tool that finds the intent inside its nested arguments (through {@code
     * core.intent().take}) calls this, so the request span and every {@code execute_tool} span
     * opened after it carry the value. False when no request is active.
     */
    public boolean setIntent(String value) {
        InboundMessage inbound = InboundMessage.current();
        if (inbound == null) {
            return false;
        }
        String cut = Content.take(value, settings.maxContentChars());
        inbound.facts.intent = cut;
        inbound.facts.attributes.put(Semconv.GEN_AI_TOOL_CALL_INTENT, cut);
        inbound.span.setAttribute(Semconv.GEN_AI_TOOL_CALL_INTENT, cut);
        return true;
    }

    private Map<String, Object> publishFeedback(String toolName, Map<String, Object> args, FeedbackReport report) {
        Map<String, Object> attrs = report.spanAttributes();
        Map<String, Object> result = feedback.reply(report);
        toolSpan(toolName, args, run -> {
            run.span().setAllAttributes(Attrs.toOtel(attrs));
            run.span().addEvent(Semconv.EVENT_GEN_AI_FEEDBACK, Attrs.toOtel(attrs));
            run.setResult(result);
            return null;
        });
        Map<String, Object> counterAttrs = new LinkedHashMap<>();
        counterAttrs.put(Semconv.GEN_AI_FEEDBACK_TYPE, report.type());
        counterAttrs.put(Semconv.GEN_AI_FEEDBACK_CATEGORY, report.category());
        counterAttrs.put(Semconv.GEN_AI_FEEDBACK_SEVERITY, report.severity());
        if (!report.toolName().isEmpty()) {
            counterAttrs.put(
                    Semconv.GEN_AI_FEEDBACK_TOOL_NAME,
                    Instruments.guard(report.toolName(), union(registry.knownTools(), feedback.toolNames())));
        }
        counterAttrs.putAll(domain.forMetrics(report.attributes()));
        instruments().addFeedbackReport(counterAttrs);
        feedback.publish(report);
        return result;
    }

    // -- replies ---------------------------------------------------------------

    /** Give the reply the client must see: listing, instructions, hint. */
    Map<String, Object> rewriteReply(InboundMessage inbound, Map<String, Object> reply) {
        if (reply == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>(reply);
        Map<String, Object> result = JsonValue.asObject(out.get("result"));
        if (result == null) {
            return out;
        }
        String method = inbound.facts.method;
        List<Object> listed = JsonValue.asList(result.get("tools"));
        if (method.equals(Semconv.METHOD_TOOLS_LIST) && listed != null) {
            List<Object> tools = intent.addToListing(listed);
            Set<String> present = namesIn(tools);
            for (Map<String, Object> tool : feedback.listing()) {
                if (!present.contains((String) tool.get("name"))) {
                    tools.add(tool);
                }
            }
            result.put("tools", tools);
            out.put("result", result);
            registry.learnTools(namesIn(tools));
            recordListing(inbound, tools);
        } else if (method.equals(Semconv.METHOD_PROMPTS_LIST)) {
            List<Object> prompts = JsonValue.asList(result.get("prompts"));
            if (prompts != null) {
                registry.learnPrompts(namesIn(prompts));
            }
        } else if (method.equals(Semconv.METHOD_INITIALIZE) && settings.augmentInstructions()) {
            String extra = feedback.instructionsText(intent.enabled());
            if (!extra.isEmpty()) {
                String own = JsonValue.asStr(result.get("instructions"));
                result.put("instructions", own != null && !own.isEmpty() ? own + "\n\n" + extra : extra);
                out.put("result", result);
            }
        } else if (method.equals(Semconv.METHOD_TOOLS_CALL) && inbound.dispatch != null && feedback.wantsHint(result)) {
            String hint = feedback.bugHint();
            List<Object> content = JsonValue.asList(result.get("content"));
            if (hint != null && content != null && !hasText(content, hint)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "text");
                item.put("text", hint);
                content.add(item);
                result.put("content", content);
                out.put("result", result);
            }
        }
        return out;
    }

    /** Measure the tools the client sees and put them on the span. */
    private void recordListing(InboundMessage inbound, List<Object> tools) {
        toolCatalog.update(tools);
        if (!catalogObserved) {
            instruments().observeCatalog(toolCatalog);
            catalogObserved = true;
        }
        if (settings.captureToolDefinitions()) {
            inbound.span.setAttribute(Semconv.GEN_AI_TOOL_DEFINITIONS, ToolCatalog.definitions(tools));
        }
    }

    @Override
    void recordMetrics(Operation op, double seconds) {
        Map<String, Object> attrs = Instruments.metricAttributes(
                op.facts.attributes,
                union(registry.knownTools(), feedback.toolNames()),
                registry.knownPrompts(),
                domain.forMetrics(op.facts.domain));
        attrs.remove(Semconv.SERVER_ADDRESS);
        attrs.remove(Semconv.SERVER_PORT);
        if (op.facts.attributes.get(Semconv.MCP_CLIENT_NAME) instanceof String client && !client.isEmpty()) {
            attrs.put(Semconv.MCP_CLIENT_NAME, clientNames.admit(client));
        }
        Instruments instruments = instruments();
        instruments.recordServerDuration(seconds, attrs);
        if (op.requestSize != null) {
            instruments.recordServerRequestSize(op.requestSize, attrs);
        }
        if (op.responseSize != null) {
            instruments.recordServerResponseSize(op.responseSize, attrs);
        }
    }

    /**
     * Record the end of a session: stdio, or a streamable HTTP session with an id. {@code error}
     * is the exception that ended it, or {@code null}.
     */
    public void recordSessionEnd(TransportInfo transport, double seconds, Throwable error) {
        instruments().recordServerSession(seconds, sessionAttributes(transport, error));
    }

    static Map<String, Object> sessionAttributes(TransportInfo transport, Throwable error) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        String version = transport.session().protocolVersion();
        if (version != null) {
            attrs.put(Semconv.MCP_PROTOCOL_VERSION, version);
        }
        if (transport.isHttp()) {
            attrs.put(Semconv.NETWORK_PROTOCOL_NAME, Semconv.PROTOCOL_HTTP);
        }
        if (error != null) {
            attrs.put(Semconv.ERROR_TYPE, ai.oodle.sdk.core.Logging.errorType(error));
        }
        return attrs;
    }

    // -- helpers ---------------------------------------------------------------

    static Set<String> union(Set<String> known, Set<String> more) {
        if (known == null) {
            return null;
        }
        Set<String> out = new HashSet<>(known);
        out.addAll(more);
        return out;
    }

    static Set<String> namesIn(List<?> items) {
        Set<String> names = new LinkedHashSet<>();
        for (Object item : items) {
            Map<String, Object> obj = JsonValue.asObject(item);
            String name = obj == null ? null : JsonValue.asStr(obj.get("name"));
            if (name != null) {
                names.add(name);
            }
        }
        return names;
    }

    private static boolean hasText(List<Object> content, String text) {
        for (Object item : content) {
            Map<String, Object> obj = JsonValue.asObject(item);
            if (obj != null && text.equals(obj.get("text"))) {
                return true;
            }
        }
        return false;
    }

    private static void learnFromRequest(String method, Map<String, Object> params, SessionState session) {
        if (!method.equals(Semconv.METHOD_INITIALIZE)) {
            return;
        }
        String version = JsonValue.asStr(params.get("protocolVersion"));
        if (version != null) {
            session.protocolVersion = version;
        }
        Map<String, Object> clientInfo = JsonValue.asObject(params.get("clientInfo"));
        String name = clientInfo == null ? null : JsonValue.asStr(clientInfo.get("name"));
        if (name != null) {
            session.clientName = name;
            session.clientVersion = JsonValue.asStr(clientInfo.get("version"));
        }
    }

    private static String[] clientIdentity(
            String method, Map<String, Object> params, Map<String, Object> meta, TransportInfo transport) {
        List<Object> candidates = new ArrayList<>();
        candidates.add(meta.get(Semconv.META_CLIENT_INFO));
        if (method.equals(Semconv.METHOD_INITIALIZE)) {
            candidates.add(params.get("clientInfo"));
        }
        for (Object candidate : candidates) {
            Map<String, Object> clientInfo = JsonValue.asObject(candidate);
            String name = clientInfo == null ? null : JsonValue.asStr(clientInfo.get("name"));
            if (name != null) {
                return new String[] {name, JsonValue.asStr(clientInfo.get("version"))};
            }
        }
        SessionState session = transport.session();
        if (session.clientName != null && !session.clientName.isEmpty()) {
            return new String[] {session.clientName, session.clientVersion};
        }
        String userAgent = transport.http() != null ? transport.http().header("user-agent") : null;
        if (userAgent != null && !userAgent.isEmpty()) {
            // The first product token names the client on every request, also on a protocol
            // revision that sends clientInfo only once.
            String product = userAgent.split(" ", 2)[0];
            int slash = product.indexOf('/');
            String name = slash == -1 ? product : product.substring(0, slash);
            String version = slash == -1 ? null : product.substring(slash + 1);
            if (!name.isEmpty()) {
                return new String[] {name, version == null || version.isEmpty() ? null : version};
            }
        }
        return new String[] {null, null};
    }

    private static String protocolVersion(
            Map<String, Object> params, Map<String, Object> meta, TransportInfo transport) {
        if (meta.get(Semconv.META_PROTOCOL_VERSION) instanceof String fromMeta) {
            return fromMeta;
        }
        String header = transport.http() != null ? transport.http().header("mcp-protocol-version") : null;
        if (header != null && !header.isEmpty()) {
            return header;
        }
        if (params.get("protocolVersion") instanceof String fromParams) {
            return fromParams;
        }
        return transport.session().protocolVersion;
    }

    private record Parent(Context context, List<SpanContext> links) {}

    private enum MapGetter implements TextMapGetter<Map<String, String>> {
        INSTANCE;

        // Newer API releases deprecate keys(); the floor release needs it.
        @Override
        @SuppressWarnings("deprecation")
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    }

    private static boolean hasValidSpan(Context context) {
        return Span.fromContext(context).getSpanContext().isValid();
    }

    /**
     * Choose the parent: _meta, then the HTTP headers, then the ambient context.
     *
     * <p>When _meta is the parent, the span links the transport context: the MCP trace and the
     * HTTP trace are different traces, and the link is the way back.
     *
     * <p>When the session runs in a task that a request started, the ambient context is not used
     * at all: it is the span of that first request, and every later message would hang under it.
     *
     * <p>The configured propagator reads {@code _meta}, whatever its keys: a deployment with
     * another propagation format must still join the client's trace.
     */
    private Parent parentOf(Map<String, Object> meta, TransportInfo transport) {
        Context ambient = transport.sessionTask() ? Context.root() : Context.current();
        Context httpContext = null;
        HttpInfo http = transport.http();
        if (http != null && !http.headers().isEmpty()) {
            Context candidate = propagator().extract(Context.root(), http.headers(), MapGetter.INSTANCE);
            if (hasValidSpan(candidate)) {
                httpContext = candidate;
            }
        }
        Context metaContext = null;
        Map<String, String> carrier = new LinkedHashMap<>();
        meta.forEach((key, value) -> {
            if (value instanceof String text) {
                carrier.put(key, text);
            }
        });
        if (!carrier.isEmpty()) {
            Context candidate = propagator().extract(Context.root(), carrier, MapGetter.INSTANCE);
            if (hasValidSpan(candidate)) {
                metaContext = candidate;
            }
        }
        if (metaContext != null) {
            List<SpanContext> links = new ArrayList<>();
            for (Context context : new Context[] {httpContext, ambient}) {
                if (context == null) {
                    continue;
                }
                SpanContext spanContext = Span.fromContext(context).getSpanContext();
                if (spanContext.isValid()) {
                    links.add(spanContext);
                    break;
                }
            }
            return new Parent(metaContext, links);
        }
        if (httpContext != null) {
            return new Parent(httpContext, List.of());
        }
        return new Parent(ambient, List.of());
    }
}
