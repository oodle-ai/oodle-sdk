// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.core.Logging;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The golden-fixture harness: {@code spec/fixtures/README.md} as code.
 *
 * <p>It builds the providers, drives the core with each exchange item, and matches spans, metrics,
 * log records and hook calls structurally.
 */
final class Harness {

    private Harness() {}

    static Path specDir() {
        String configured = System.getProperty("spec.dir");
        return Path.of(configured != null ? configured : "../spec")
                .toAbsolutePath()
                .normalize();
    }

    static List<Path> fixturePaths() throws IOException {
        try (Stream<Path> files = Files.list(specDir().resolve("fixtures"))) {
            return files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .filter(p -> !p.getFileName().toString().equals("fixture.schema.json"))
                    .sorted()
                    .toList();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> readFixture(Path path) throws IOException {
        return (Map<String, Object>) Json.parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    /** A difference between what a fixture expects and what the core did. */
    static final class MismatchError extends AssertionError {
        private static final long serialVersionUID = 1L;

        MismatchError(String message) {
            super(message);
        }
    }

    // Errors the fixtures name by class: the core records the simple class name.
    static final class RuntimeError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RuntimeError(String message) {
            super(message);
        }
    }

    static final class TimeoutError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TimeoutError(String message) {
            super(message);
        }
    }

    static RuntimeException errorNamed(String name, String message) {
        return switch (name) {
            case "RuntimeError" -> new RuntimeError(message);
            case "TimeoutError" -> new TimeoutError(message);
            default -> throw new IllegalArgumentException("the harness has no error class " + name);
        };
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object value) {
        return value instanceof List<?> ? (List<Object>) value : null;
    }

    static String show(Object value) {
        return Json.dumps(value);
    }

    // --- structural matching ---------------------------------------------------

    static void match(Object expected, Object actual, String path, Map<String, SpanData> spans) {
        Map<String, Object> want = obj(expected);
        if (want != null) {
            if (want.size() == 1 && want.keySet().iterator().next().startsWith("$")) {
                matchSpecial(want, actual, path, spans);
                return;
            }
            Map<String, Object> got = obj(actual);
            if (got == null) {
                throw new MismatchError(path + ": expected an object, got " + show(actual));
            }
            for (Map.Entry<String, Object> entry : want.entrySet()) {
                String key = entry.getKey();
                Map<String, Object> value = obj(entry.getValue());
                if (value != null && value.size() == 1 && Boolean.TRUE.equals(value.get("$absent"))) {
                    if (got.containsKey(key)) {
                        throw new MismatchError(path + "." + key + ": must be absent, got " + show(got.get(key)));
                    }
                    continue;
                }
                if (!got.containsKey(key)) {
                    throw new MismatchError(
                            path + "." + key + ": missing (have " + show(new TreeSet<>(got.keySet())) + ")");
                }
                match(entry.getValue(), got.get(key), path + "." + key, spans);
            }
            return;
        }
        List<Object> wantList = list(expected);
        if (wantList != null) {
            List<Object> got = list(actual);
            if (got == null) {
                throw new MismatchError(path + ": expected a list, got " + show(actual));
            }
            if (wantList.size() != got.size()) {
                throw new MismatchError(
                        path + ": expected " + wantList.size() + " items, got " + got.size() + ": " + show(got));
            }
            for (int i = 0; i < wantList.size(); i++) {
                match(wantList.get(i), got.get(i), path + "[" + i + "]", spans);
            }
            return;
        }
        if (!scalarEquals(expected, actual)) {
            throw new MismatchError(path + ": expected " + show(expected) + ", got " + show(actual));
        }
    }

    static boolean scalarEquals(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return x.doubleValue() == y.doubleValue();
        }
        return Objects.equals(a, b);
    }

    private static void matchSpecial(
            Map<String, Object> expected, Object actual, String path, Map<String, SpanData> spans) {
        Map.Entry<String, Object> entry = expected.entrySet().iterator().next();
        String op = entry.getKey();
        Object arg = entry.getValue();
        switch (op) {
            case "$any" -> {}
            case "$absent" -> throw new MismatchError(path + ": must be absent");
            case "$regex" -> {
                if (!(actual instanceof String text)
                        || !Pattern.compile((String) arg).matcher(text).find()) {
                    throw new MismatchError(path + ": " + show(actual) + " does not match /" + arg + "/");
                }
            }
            case "$startsWith" -> {
                if (!(actual instanceof String text) || !text.startsWith((String) arg)) {
                    throw new MismatchError(path + ": " + show(actual) + " does not start with " + show(arg));
                }
            }
            case "$contains" -> {
                if (!(actual instanceof String text) || !text.contains((String) arg)) {
                    throw new MismatchError(path + ": " + show(actual) + " does not contain " + show(arg));
                }
            }
            case "$json" -> {
                if (!(actual instanceof String text)) {
                    throw new MismatchError(path + ": expected a JSON string, got " + show(actual));
                }
                match(arg, Json.parse(text), path + "<json>", spans);
            }
            case "$length" -> {
                if (!(actual instanceof String text)
                        || text.codePointCount(0, text.length()) != ((Number) arg).intValue()) {
                    throw new MismatchError(path + ": expected " + arg + " chars, got " + show(actual));
                }
            }
            case "$traceparentOf" -> {
                SpanData span = spans.get((String) arg);
                if (span == null) {
                    throw new MismatchError(path + ": no expected span named " + show(arg));
                }
                SpanContext sc = span.getSpanContext();
                String want = "00-" + sc.getTraceId() + "-" + sc.getSpanId() + "-"
                        + sc.getTraceFlags().asHex();
                if (!want.equals(actual)) {
                    throw new MismatchError(path + ": expected traceparent " + want + ", got " + show(actual));
                }
            }
            default -> throw new MismatchError(path + ": unknown matcher " + op);
        }
    }

    // --- building the core from the fixture --------------------------------------

    private static McpConfig.AttributesProvider providerFrom(Map<String, Object> spec) {
        return request -> {
            if (spec.containsKey("$raise")) {
                throw errorNamed((String) spec.get("$raise"), "provider failed on purpose");
            }
            if (spec.containsKey("$return")) {
                // A typed Java provider cannot return a list; null is how it returns no map.
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : spec.entrySet()) {
                Map<String, Object> value = obj(entry.getValue());
                if (value != null && value.containsKey("$header")) {
                    out.put(
                            entry.getKey(),
                            request.headers().get(((String) value.get("$header")).toLowerCase(Locale.ROOT)));
                } else if (value != null && value.containsKey("$meta")) {
                    out.put(entry.getKey(), request.meta().get((String) value.get("$meta")));
                } else if (value != null && value.containsKey("$tool_name")) {
                    out.put(entry.getKey(), request.toolName());
                } else {
                    out.put(entry.getKey(), entry.getValue());
                }
            }
            return out;
        };
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return value == null ? List.of() : (List<String>) (List<?>) value;
    }

    static McpConfig configOf(Map<String, Object> fixture, java.util.function.Consumer<FeedbackReport> hook) {
        Map<String, Object> raw = obj(fixture.getOrDefault("config", Map.of()));
        McpConfig.Builder builder = McpConfig.builder();
        Object intentRaw = raw.getOrDefault("intent", true);
        if (intentRaw instanceof Boolean flag) {
            builder.intent(flag);
        } else {
            Map<String, Object> spec = obj(intentRaw);
            McpConfig.IntentBuilder intent = McpConfig.IntentConfig.builder()
                    .property((String) spec.getOrDefault("property", "intent"))
                    .excludeTools(strings(spec.get("exclude_tools")))
                    .recoverFromJsonArgs(strings(spec.get("recover_from_json_args")));
            if (spec.get("description") instanceof String description) {
                intent.description(description);
            }
            builder.intent(intent.build());
        }
        Object feedbackRaw = raw.getOrDefault("feedback", true);
        if (feedbackRaw instanceof Boolean flag) {
            builder.feedback(McpConfig.FeedbackConfig.builder()
                    .enabled(flag)
                    .onFeedback(hook)
                    .build());
        } else {
            Map<String, Object> spec = obj(feedbackRaw);
            McpConfig.FeedbackBuilder feedback = McpConfig.FeedbackConfig.builder()
                    .reportBug(tool(spec, "report_bug"))
                    .requestFeature(tool(spec, "request_feature"))
                    .bugHint(!Boolean.FALSE.equals(spec.get("bug_hint")))
                    .logReports(!Boolean.FALSE.equals(spec.get("log_reports")))
                    .onFeedback(hook);
            if (spec.get("team") instanceof String team) {
                feedback.team(team);
            }
            if (spec.get("empty_report_message") instanceof String message) {
                feedback.emptyReportMessage(message);
            }
            builder.feedback(feedback.build());
        }
        if (raw.get("capture_content") instanceof Boolean capture) {
            builder.captureContent(capture);
        }
        if (raw.get("capture_tool_definitions") instanceof Boolean definitions) {
            builder.captureToolDefinitions(definitions);
        }
        if (raw.get("max_content_chars") instanceof Number max) {
            builder.maxContentChars(max.intValue());
        }
        builder.redactKeys(strings(raw.get("redact_keys")));
        builder.keepKeys(strings(raw.get("keep_keys")));
        builder.traceNotifications(Boolean.TRUE.equals(raw.get("trace_notifications")));
        builder.augmentInstructions(!Boolean.FALSE.equals(raw.get("augment_instructions")));
        Map<String, Object> attributes = obj(raw.get("attributes"));
        if (attributes != null) {
            builder.attributes(attributes);
        }
        Map<String, Object> provider = obj(raw.get("attributes_provider"));
        if (provider != null) {
            builder.attributesProvider(providerFrom(provider));
        }
        builder.baggageAttributes(strings(raw.get("baggage_attributes")));
        builder.metricAttributes(strings(raw.get("metric_attributes")));
        return builder.build();
    }

    private static String tool(Map<String, Object> spec, String key) {
        Object value = spec.containsKey(key) ? spec.get(key) : Boolean.TRUE;
        if (Boolean.FALSE.equals(value)) {
            return null;
        }
        return Boolean.TRUE.equals(value) ? key : String.valueOf(value);
    }

    /** The HTTP facts of one exchange item: the fixture's, with the item's on top. */
    static HttpInfo itemHttp(Map<String, Object> fixture, Map<String, Object> item) {
        Map<String, Object> base = obj(obj(fixture.get("transport")).get("http"));
        if (base == null) {
            return null;
        }
        Map<String, Object> over = obj(item.getOrDefault("http", Map.of()));
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, Object> baseHeaders = obj(base.getOrDefault("headers", Map.of()));
        baseHeaders.forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), (String) v));
        Map<String, Object> overHeaders = obj(over.getOrDefault("headers", Map.of()));
        overHeaders.forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), (String) v));
        Object peer = over.containsKey("peer_address") ? over.get("peer_address") : base.get("peer_address");
        return new HttpInfo(headers, (String) base.get("http_version"), (String) base.get("url"), (String) peer);
    }

    static TransportInfo transportOf(Map<String, Object> fixture, Map<String, Object> item, SessionState session) {
        Map<String, Object> raw = obj(fixture.get("transport"));
        HttpInfo http = itemHttp(fixture, item);
        TransportInfo.Kind kind =
                "stdio".equals(raw.get("kind")) ? TransportInfo.Kind.STDIO : TransportInfo.Kind.STREAMABLE_HTTP;
        // A fixture marks a stateful session with a session id; the hooks derive sessionTask from
        // the same fact (spec/fixtures/README.md).
        return new TransportInfo(kind, http, session, http != null && session.sessionId() != null);
    }

    private enum MapGetter implements TextMapGetter<Map<String, String>> {
        INSTANCE;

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

    static Context ambientOf(Map<String, Object> fixture, TextMapPropagator propagator) {
        Map<String, Object> raw = obj(fixture.get("ambient"));
        if (raw == null || raw.isEmpty()) {
            return Context.root();
        }
        Map<String, String> carrier = new LinkedHashMap<>();
        raw.forEach((k, v) -> carrier.put(k, (String) v));
        return propagator.extract(Context.root(), carrier, MapGetter.INSTANCE);
    }

    /** Records the order in which spans start, so the harness can sort by it. */
    static final class StartOrder implements SpanProcessor {
        final Map<String, Integer> order = new ConcurrentHashMap<>();

        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {
            order.put(span.getSpanContext().getSpanId(), order.size());
        }

        @Override
        public boolean isStartRequired() {
            return true;
        }

        @Override
        public void onEnd(ReadableSpan span) {}

        @Override
        public boolean isEndRequired() {
            return false;
        }
    }

    /** Captures the SDK's log records while a fixture runs. */
    static final class LogCapture extends Handler implements AutoCloseable {
        final List<LogRecord> records = new ArrayList<>();
        private final Logger logger = Logger.getLogger(Logging.MCP_LOGGER);
        private final boolean parentHandlers;

        LogCapture() {
            parentHandlers = logger.getUseParentHandlers();
            logger.setUseParentHandlers(false);
            logger.addHandler(this);
            setLevel(Level.ALL);
        }

        @Override
        public synchronized void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setUseParentHandlers(parentHandlers);
        }
    }

    /** One metric point: attributes, count or value, and the histogram sum (null for a counter). */
    record MetricPoint(Map<String, Object> attributes, double value, Double sum) {}

    static final class Run {
        List<SpanData> spans = new ArrayList<>();
        Map<String, SpanData> byName = new HashMap<>();
        Map<String, List<MetricPoint>> metrics = new HashMap<>();
        List<LogRecord> logs = new ArrayList<>();
        List<Object> hookCalls = new ArrayList<>();
        List<Object> handlerRequests = new ArrayList<>();
        List<Object> handlerContext = new ArrayList<>();
        List<Object> sentRequests = new ArrayList<>();
        List<Object> replies = new ArrayList<>();
        // Span id -> the request that opened it, for the invariants every request span must
        // satisfy without a line in the fixture.
        Map<String, Map<String, Object>> requestOf = new HashMap<>();
    }

    static Run runFixture(Map<String, Object> fixture) {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        StartOrder starts = new StartOrder();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setSampler(Sampler.parentBased(Sampler.alwaysOn()))
                .addSpanProcessor(starts)
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        // The resource names the process, as a deployed SDK's resource should, so the fixture
        // points carry no service.instance.id.
        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(reader)
                .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.instance.id"), "fixture")))
                .build();
        TextMapPropagator propagator = TextMapPropagator.composite(
                W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .setMeterProvider(meterProvider)
                .setPropagators(ContextPropagators.create(propagator))
                .build();

        Run run = new Run();
        try (LogCapture capture = new LogCapture()) {
            McpConfig config = configOf(fixture, report -> run.hookCalls.add(report.fields()));
            Map<String, Object> serverRaw = obj(fixture.getOrDefault("server", Map.of()));
            List<String> tools = names(serverRaw.get("tools"));
            List<String> prompts = names(serverRaw.get("prompts"));
            ServerRegistry registry =
                    new ServerRegistry(() -> tools, () -> prompts, (String) serverRaw.get("instructions"));
            Map<String, Object> http = obj(obj(fixture.get("transport")).get("http"));
            SessionState session = new SessionState(http == null ? null : (String) http.get("session_id"));
            CoreOptions options = CoreOptions.of(sdk);
            List<Object> exchange = list(fixture.get("exchange"));

            try (Scope ignored = ambientOf(fixture, propagator).makeCurrent()) {
                if ("server".equals(fixture.get("side"))) {
                    ServerCore core = new ServerCore(config, registry, options);
                    for (Object rawItem : exchange) {
                        Map<String, Object> item = obj(rawItem);
                        Map<String, Object> request = obj(item.get("request"));
                        InboundMessage inbound = core.receive(request, transportOf(fixture, item, session));
                        run.requestOf.put(inbound.span().getSpanContext().getSpanId(), request);
                        try (Scope inner = inbound.context().makeCurrent()) {
                            run.handlerRequests.add(inbound.dispatch());
                            if (inbound.dispatch() != null) {
                                Span current = Span.current();
                                Map<String, Object> baggage = new LinkedHashMap<>();
                                Baggage.current().forEach((k, e) -> baggage.put(k, e.getValue()));
                                Map<String, Object> seen = new LinkedHashMap<>();
                                seen.put("baggage", baggage);
                                seen.put(
                                        "current_span",
                                        current instanceof ReadableSpan readable ? readable.getName() : null);
                                seen.put("trace_id", current.getSpanContext().getTraceId());
                                run.handlerContext.add(seen);
                            } else {
                                run.handlerContext.add(null);
                            }
                            run.replies.add(inbound.complete(obj(item.get("reply"))));
                        }
                    }
                } else {
                    ClientCore client = new ClientCore(config, options);
                    for (Object rawItem : exchange) {
                        Map<String, Object> item = obj(rawItem);
                        Map<String, Object> request = obj(item.get("request"));
                        OutboundMessage outbound = client.send(request, transportOf(fixture, item, session));
                        run.requestOf.put(outbound.span().getSpanContext().getSpanId(), request);
                        try (Scope inner = outbound.context().makeCurrent()) {
                            run.sentRequests.add(outbound.wire());
                            Map<String, Object> reply = obj(item.get("reply"));
                            if (reply != null && reply.containsKey("http_status")) {
                                outbound.failHttp(((Number) reply.get("http_status")).intValue(), "");
                                run.replies.add(null);
                            } else if (reply != null && reply.containsKey("transport_error")) {
                                Map<String, Object> err = obj(reply.get("transport_error"));
                                outbound.fail(
                                        errorNamed((String) err.get("type"), (String) err.getOrDefault("message", "")));
                                run.replies.add(null);
                            } else {
                                run.replies.add(outbound.complete(reply));
                            }
                        }
                    }
                }
            }
            run.logs = new ArrayList<>(capture.records);
        }

        List<SpanData> finished = new ArrayList<>(exporter.getFinishedSpanItems());
        finished.sort(Comparator.comparingInt(
                s -> starts.order.getOrDefault(s.getSpanContext().getSpanId(), 0)));
        run.spans = finished;
        for (SpanData span : finished) {
            run.byName.put(span.getName(), span);
        }
        run.metrics = collectMetrics(reader);
        sdk.getSdkTracerProvider().close();
        sdk.getSdkMeterProvider().close();
        return run;
    }

    private static List<String> names(Object items) {
        List<String> out = new ArrayList<>();
        List<Object> raw = list(items);
        if (raw != null) {
            for (Object item : raw) {
                out.add((String) obj(item).get("name"));
            }
        }
        return out;
    }

    static Map<String, Object> attributesOf(Attributes attributes) {
        Map<String, Object> out = new LinkedHashMap<>();
        attributes.forEach((key, value) -> out.put(key.getKey(), value));
        return out;
    }

    private static Map<String, List<MetricPoint>> collectMetrics(InMemoryMetricReader reader) {
        Map<String, List<MetricPoint>> out = new HashMap<>();
        for (MetricData metric : reader.collectAllMetrics()) {
            List<MetricPoint> points = out.computeIfAbsent(metric.getName(), k -> new ArrayList<>());
            if (metric.getType() == MetricDataType.HISTOGRAM) {
                for (HistogramPointData point : metric.getHistogramData().getPoints()) {
                    points.add(new MetricPoint(attributesOf(point.getAttributes()), point.getCount(), point.getSum()));
                }
            } else if (metric.getType() == MetricDataType.LONG_SUM) {
                for (LongPointData point : metric.getLongSumData().getPoints()) {
                    points.add(new MetricPoint(attributesOf(point.getAttributes()), point.getValue(), null));
                }
            } else if (metric.getType() == MetricDataType.LONG_GAUGE) {
                for (LongPointData point : metric.getLongGaugeData().getPoints()) {
                    points.add(new MetricPoint(attributesOf(point.getAttributes()), point.getValue(), null));
                }
            }
        }
        return out;
    }

    // --- checking the expectations -----------------------------------------------

    static void check(Map<String, Object> fixture, Run run) {
        Map<String, Object> expect = obj(fixture.get("expect"));
        Map<String, SpanData> spans = run.byName;
        Map<String, List<Object>> lists = new LinkedHashMap<>();
        lists.put("handler_requests", run.handlerRequests);
        lists.put("sent_requests", run.sentRequests);
        lists.put("replies", run.replies);
        lists.put("handler_context", run.handlerContext);
        for (Map.Entry<String, List<Object>> entry : lists.entrySet()) {
            if (expect.containsKey(entry.getKey())) {
                match(expect.get(entry.getKey()), entry.getValue(), entry.getKey(), spans);
            }
        }
        checkSpans(fixture, list(expect.get("spans")), run);
        checkInvariants(fixture, run);
        checkMetrics(list(expect.get("metrics")), run.metrics);
        checkAbsentMetrics(strings(expect.get("absent_metrics")), run.metrics);
        if (expect.containsKey("log")) {
            checkLogs(list(expect.get("log")), run.logs);
        }
        if (expect.containsKey("feedback_hook")) {
            match(expect.get("feedback_hook"), run.hookCalls, "feedback_hook", spans);
        }
    }

    /** The span ids of the three contexts a fixture can name. */
    record ContextIds(String ambient, Set<String> meta, Set<String> http) {
        boolean accepts(String kind, String spanId) {
            return switch (kind) {
                case "ambient" -> spanId.equals(ambient);
                case "meta" -> meta.contains(spanId);
                default -> http.contains(spanId);
            };
        }
    }

    private static String traceparentSpanId(Object value) {
        if (!(value instanceof String text)) {
            return null;
        }
        String[] parts = text.split("-");
        if (parts.length == 4 && parts[2].length() == 16 && !parts[2].equals("0".repeat(16))) {
            return parts[2].toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static ContextIds contextIds(Map<String, Object> fixture) {
        Map<String, Object> ambient = obj(fixture.getOrDefault("ambient", Map.of()));
        ContextIds ids =
                new ContextIds(traceparentSpanId(ambient.get("traceparent")), new HashSet<>(), new HashSet<>());
        for (Object rawItem : list(fixture.get("exchange"))) {
            Map<String, Object> item = obj(rawItem);
            Map<String, Object> request = obj(item.get("request"));
            Map<String, Object> params = obj(request.getOrDefault("params", Map.of()));
            Map<String, Object> meta = obj(params.getOrDefault("_meta", Map.of()));
            String metaId = traceparentSpanId(meta.get("traceparent"));
            if (metaId != null) {
                ids.meta().add(metaId);
            }
            HttpInfo http = itemHttp(fixture, item);
            String httpId =
                    http == null ? null : traceparentSpanId(http.headers().get("traceparent"));
            if (httpId != null) {
                ids.http().add(httpId);
            }
        }
        return ids;
    }

    /** What every request span records, so fixtures do not repeat it. */
    private static void checkInvariants(Map<String, Object> fixture, Run run) {
        Object kind = obj(fixture.get("transport")).get("kind");
        String transport = "streamable_http".equals(kind) ? "tcp" : "pipe";
        for (SpanData span : run.spans) {
            if (span.getKind() != SpanKind.SERVER && span.getKind() != SpanKind.CLIENT) {
                continue;
            }
            Map<String, Object> request =
                    run.requestOf.get(span.getSpanContext().getSpanId());
            if (request == null) {
                throw new MismatchError("span " + show(span.getName()) + " belongs to no request");
            }
            Map<String, Object> attributes = attributesOf(span.getAttributes());
            Map<String, Object> want = new LinkedHashMap<>();
            want.put("mcp.method.name", request.get("method"));
            want.put("network.transport", transport);
            if (request.get("id") != null) {
                want.put("jsonrpc.request.id", String.valueOf(request.get("id")));
            } else if (attributes.containsKey("jsonrpc.request.id")) {
                throw new MismatchError(
                        "span " + show(span.getName()) + ": jsonrpc.request.id on a request without an id");
            }
            want.forEach((key, value) -> {
                if (!Objects.equals(attributes.get(key), value)) {
                    throw new MismatchError("span " + show(span.getName()) + ": invariant " + key + " expected "
                            + show(value) + ", got " + show(attributes.get(key)));
                }
            });
        }
    }

    private static void checkSpans(Map<String, Object> fixture, List<Object> expected, Run run) {
        if (expected.size() != run.spans.size()) {
            throw new MismatchError("spans: expected " + expected.size() + ", got " + run.spans.size() + ": "
                    + show(run.spans.stream().map(SpanData::getName).toList()));
        }
        ContextIds ids = contextIds(fixture);
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> want = obj(expected.get(i));
            SpanData span = run.spans.get(i);
            String path = "spans[" + i + "]";
            if (!span.getName().equals(want.get("name"))) {
                throw new MismatchError(
                        path + ".name: expected " + show(want.get("name")) + ", got " + show(span.getName()));
            }
            if (!span.getKind().name().equals(want.get("kind"))) {
                throw new MismatchError(path + ".kind: expected " + want.get("kind") + ", got " + span.getKind());
            }
            Map<String, Object> status = obj(want.get("status"));
            String statusName = span.getStatus().getStatusCode().name();
            if (!statusName.equals(status.get("code"))) {
                throw new MismatchError(path + ".status: expected " + status.get("code") + ", got " + statusName + " ("
                        + show(span.getStatus().getDescription()) + ")");
            }
            if (status.containsKey("description")) {
                match(
                        status.get("description"),
                        span.getStatus().getDescription(),
                        path + ".status.description",
                        run.byName);
            }
            if (want.containsKey("parent")) {
                checkParent(want.get("parent"), span, run, ids, path);
            }
            if (want.containsKey("trace_id")) {
                match(want.get("trace_id"), span.getSpanContext().getTraceId(), path + ".trace_id", run.byName);
            }
            if (want.containsKey("links")) {
                List<String> wantLinks = strings(want.get("links"));
                List<LinkData> got = span.getLinks();
                if (got.size() != wantLinks.size()) {
                    throw new MismatchError(
                            path + ".links: expected " + show(wantLinks) + ", got " + got.size() + " links");
                }
                for (int j = 0; j < wantLinks.size(); j++) {
                    String spanId = got.get(j).getSpanContext().getSpanId();
                    if (!ids.accepts(wantLinks.get(j), spanId)) {
                        throw new MismatchError(
                                path + ".links: expected the " + wantLinks.get(j) + " span, got " + spanId);
                    }
                }
            }
            Map<String, Object> attributes = attributesOf(span.getAttributes());
            match(want.get("attributes"), attributes, path + ".attributes", run.byName);
            for (String key : strings(want.get("absent_attributes"))) {
                if (attributes.containsKey(key)) {
                    throw new MismatchError(
                            path + ".attributes." + key + ": must be absent, got " + show(attributes.get(key)));
                }
            }
            if (want.containsKey("events")) {
                List<Object> events = new ArrayList<>();
                for (EventData event : span.getEvents()) {
                    Map<String, Object> seen = new LinkedHashMap<>();
                    seen.put("name", event.getName());
                    seen.put("attributes", attributesOf(event.getAttributes()));
                    events.add(seen);
                }
                match(want.get("events"), events, path + ".events", run.byName);
            }
        }
    }

    private static void checkParent(Object want, SpanData span, Run run, ContextIds ids, String path) {
        SpanContext parent = span.getParentSpanContext();
        if ("none".equals(want)) {
            if (parent.isValid()) {
                throw new MismatchError(path + ".parent: expected none, got " + parent.getSpanId());
            }
        } else if (want instanceof String kind) {
            if (!parent.isValid() || !ids.accepts(kind, parent.getSpanId())) {
                throw new MismatchError(path + ".parent: expected the " + kind + " span, got "
                        + (parent.isValid() ? parent.getSpanId() : "none"));
            }
        } else {
            // Two spans can share a name; the parent is any one of them.
            String name = (String) obj(want).get("span");
            Set<String> candidates = new HashSet<>();
            for (SpanData s : run.spans) {
                if (s.getName().equals(name)) {
                    candidates.add(s.getSpanContext().getSpanId());
                }
            }
            if (!parent.isValid() || !candidates.contains(parent.getSpanId())) {
                throw new MismatchError(path + ".parent: expected span " + show(name) + ", got "
                        + (parent.isValid() ? parent.getSpanId() : "none"));
            }
        }
    }

    private static boolean sameAttributes(Map<String, Object> a, Map<String, Object> b) {
        if (!a.keySet().equals(b.keySet())) {
            return false;
        }
        for (String key : a.keySet()) {
            Object x = a.get(key);
            Object y = b.get(key);
            if (!scalarEquals(x, y) && !Json.dumps(x).equals(Json.dumps(y))) {
                return false;
            }
        }
        return true;
    }

    private static void checkMetrics(List<Object> expected, Map<String, List<MetricPoint>> actual) {
        Set<String> named = new HashSet<>();
        for (Object raw : expected) {
            named.add((String) obj(raw).get("name"));
        }
        for (String name : named) {
            List<MetricPoint> points = actual.getOrDefault(name, List.of());
            long wanted = expected.stream()
                    .filter(e -> name.equals(obj(e).get("name")))
                    .count();
            if (points.size() != wanted) {
                throw new MismatchError(
                        "metrics." + name + ": expected " + wanted + " points, got " + points.size() + ": " + points);
            }
        }
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> want = obj(expected.get(i));
            List<MetricPoint> points = actual.getOrDefault((String) want.get("name"), List.of());
            String valueKey = want.containsKey("count") ? "count" : "value";
            double wantValue = ((Number) want.get(valueKey)).doubleValue();
            boolean hit = points.stream()
                    .anyMatch(p -> sameAttributes(p.attributes(), obj(want.get("attributes")))
                            && p.value() == wantValue
                            && (!want.containsKey("sum")
                                    || (p.sum() != null && p.sum() == ((Number) want.get("sum")).doubleValue())));
            if (!hit) {
                String wantedSum = want.containsKey("sum") ? " and sum " + show(want.get("sum")) : "";
                throw new MismatchError("metrics[" + i + "] " + want.get("name") + ": no point with attributes "
                        + show(want.get("attributes")) + " and " + valueKey + " " + show(want.get(valueKey))
                        + wantedSum + "; have " + points);
            }
        }
    }

    private static void checkAbsentMetrics(List<String> names, Map<String, List<MetricPoint>> actual) {
        for (String name : names) {
            List<MetricPoint> points = actual.getOrDefault(name, List.of());
            if (!points.isEmpty()) {
                throw new MismatchError("absent_metrics." + name + ": expected no point, got " + points);
            }
        }
    }

    private static String levelName(Level level) {
        return level == Level.WARNING ? "WARNING" : level == Level.INFO ? "INFO" : level.getName();
    }

    private static void checkLogs(List<Object> expected, List<LogRecord> records) {
        if (expected.size() != records.size()) {
            List<String> seen = records.stream()
                    .map(r -> r.getLoggerName() + " " + levelName(r.getLevel()) + " " + r.getMessage())
                    .toList();
            throw new MismatchError(
                    "log: expected " + expected.size() + " records, got " + records.size() + ": " + seen);
        }
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> want = obj(expected.get(i));
            LogRecord record = records.get(i);
            if (!record.getLoggerName().equals(want.get("logger"))) {
                throw new MismatchError(
                        "log[" + i + "]: expected logger " + want.get("logger") + ", got " + record.getLoggerName());
            }
            if (want.containsKey("level") && !levelName(record.getLevel()).equals(want.get("level"))) {
                throw new MismatchError("log[" + i + "]: expected level " + want.get("level") + ", got "
                        + levelName(record.getLevel()));
            }
            for (String needle : strings(want.get("contains"))) {
                if (!record.getMessage().contains(needle)) {
                    throw new MismatchError("log[" + i + "]: " + show(needle) + " not in " + show(record.getMessage()));
                }
            }
        }
    }
}
