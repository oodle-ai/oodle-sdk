// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.mcp.CoreOptions;
import ai.oodle.sdk.mcp.McpConfig;
import ai.oodle.sdk.mcp.OodleMcp;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import jakarta.servlet.Servlet;
import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;

/** What the live tests share: in-memory telemetry, an HTTP server, and the checks. */
final class LiveSupport {

    private LiveSupport() {}

    /** What a tool handler saw while it ran. */
    record Seen(String traceId, String spanId, Map<String, Object> arguments) {}

    /** The telemetry of one test. */
    static final class Telemetry implements AutoCloseable {
        final InMemorySpanExporter exporter = InMemorySpanExporter.create();
        final InMemoryMetricReader reader = InMemoryMetricReader.create();
        final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                        .build())
                .setMeterProvider(
                        SdkMeterProvider.builder().registerMetricReader(reader).build())
                .setPropagators(ContextPropagators.create(TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())))
                .build();
        final Tracer handlerTracer = sdk.getTracer("handler");
        final List<Seen> seen = new CopyOnWriteArrayList<>();

        OodleMcp.Options options() {
            return OodleMcp.Options.defaults().config(McpConfig.defaults()).openTelemetry(CoreOptions.of(sdk));
        }

        /** Record what the handler sees, and open a child span the way a handler would. */
        void handlerRan(Map<String, Object> arguments) {
            Span current = Span.current();
            handlerTracer.spanBuilder("handler work").startSpan().end();
            seen.add(new Seen(
                    current.getSpanContext().getTraceId(),
                    current.getSpanContext().getSpanId(),
                    arguments));
        }

        List<SpanData> spans() {
            return exporter.getFinishedSpanItems();
        }

        List<SpanData> spans(SpanKind kind) {
            return spans().stream().filter(s -> s.getKind() == kind).toList();
        }

        SpanData span(SpanKind kind, String name) {
            return spans(kind).stream()
                    .filter(s -> s.getName().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no " + kind + " span " + name + " in "
                            + spans().stream()
                                    .map(s -> s.getKind() + " " + s.getName())
                                    .toList()));
        }

        /** Wait for the spans that end on another thread. */
        void await(Predicate<List<SpanData>> done) throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!done.test(spans())) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("spans did not arrive: "
                            + spans().stream()
                                    .map(s -> s.getKind() + " " + s.getName())
                                    .toList());
                }
                Thread.sleep(20);
            }
        }

        List<MetricData> metrics() {
            return new ArrayList<>(reader.collectAllMetrics());
        }

        @Override
        public void close() {
            sdk.close();
        }
    }

    static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    static Long longAttr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.longKey(key));
    }

    /** One embedded Tomcat that serves one servlet at every path. */
    static final class HttpServer implements AutoCloseable {
        final Tomcat tomcat = new Tomcat();
        final int port;

        HttpServer(Servlet servlet) throws Exception {
            File base = Files.createTempDirectory("oodle-sdk-tomcat").toFile();
            tomcat.setBaseDir(base.getAbsolutePath());
            tomcat.setPort(0);
            Context context = tomcat.addContext("", base.getAbsolutePath());
            Wrapper wrapper = context.createWrapper();
            wrapper.setName("mcp");
            wrapper.setServlet(servlet);
            wrapper.setLoadOnStartup(1);
            wrapper.setAsyncSupported(true);
            context.addChild(wrapper);
            context.addServletMapping("/*", "mcp");
            tomcat.getConnector().setProperty("address", "127.0.0.1");
            tomcat.start();
            port = tomcat.getConnector().getLocalPort();
        }

        String url() {
            return "http://127.0.0.1:" + port;
        }

        @Override
        public void close() throws Exception {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    // -- the checks every transport shares ----------------------------------------

    /**
     * One server span and one client span for each traced request, the client span the parent of
     * the server span, and the handler running in the server span.
     */
    static void checkToolCall(Telemetry telemetry, String transport) {
        checkToolCall(telemetry, transport, "live-client");
    }

    /**
     * As above, with the client name the server span must give: a server that keeps no session
     * names the client from the User-Agent of each request.
     */
    static void checkToolCall(Telemetry telemetry, String transport, String clientName) {
        SpanData server = telemetry.span(SpanKind.SERVER, "tools/call add");
        SpanData client = telemetry.span(SpanKind.CLIENT, "tools/call add");
        assertEquals(client.getTraceId(), server.getTraceId(), "one trace");
        assertEquals(client.getSpanId(), server.getParentSpanId(), "the client span is the parent");
        assertEquals(transport, attr(server, Semconv.NETWORK_TRANSPORT));
        assertEquals(transport, attr(client, Semconv.NETWORK_TRANSPORT));
        assertNotNull(attr(server, Semconv.JSONRPC_REQUEST_ID), "the server span has the request id");
        assertEquals("check the sum", attr(server, Semconv.GEN_AI_TOOL_CALL_INTENT));
        assertNotNull(longAttr(server, Semconv.MCP_REQUEST_SIZE));
        assertNotNull(longAttr(server, Semconv.MCP_RESPONSE_SIZE));
        assertEquals(clientName, attr(server, Semconv.MCP_CLIENT_NAME));

        assertEquals(1, telemetry.seen.size(), "the handler ran once");
        Seen seen = telemetry.seen.get(0);
        assertEquals(server.getSpanId(), seen.spanId(), "the server span is current in the handler");
        assertFalse(seen.arguments().containsKey("intent"), "the handler does not see the intent");
        SpanData child = telemetry.spans().stream()
                .filter(s -> s.getName().equals("handler work"))
                .findFirst()
                .orElseThrow();
        assertEquals(server.getSpanId(), child.getParentSpanId(), "handler spans are children");
    }

    @SuppressWarnings("unchecked")
    static void checkListing(Map<String, Object> listing) {
        List<Map<String, Object>> tools = (List<Map<String, Object>>) listing.get("tools");
        List<String> names = tools.stream().map(t -> (String) t.get("name")).toList();
        assertTrue(names.containsAll(List.of("add", "report_bug", "request_feature")), names.toString());
        Map<String, Object> add = tools.stream()
                .filter(t -> "add".equals(t.get("name")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> properties =
                (Map<String, Object>) ((Map<String, Object>) add.get("inputSchema")).get("properties");
        assertTrue(properties.containsKey("intent"), "the listing adds the intent argument");
    }

    /** The listing gives a size point and a definition for each listed tool. */
    @SuppressWarnings("unchecked")
    static void checkCatalog(Telemetry telemetry) {
        List<String> sized = new ArrayList<>();
        for (MetricData metric : telemetry.metrics()) {
            if (metric.getName().equals(Semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE)) {
                metric.getLongGaugeData().getPoints().forEach(p -> {
                    assertTrue(p.getValue() > 0, "a tool definition has a size");
                    sized.add(p.getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_TOOL_NAME)));
                });
            }
        }
        SpanData listing = telemetry.span(SpanKind.SERVER, "tools/list");
        List<Map<String, Object>> definitions =
                (List<Map<String, Object>>) Json.parse(attr(listing, Semconv.GEN_AI_TOOL_DEFINITIONS));
        List<String> defined = new ArrayList<>();
        for (Map<String, Object> definition : definitions) {
            assertEquals("function", definition.get("type"));
            assertNotNull(definition.get("parameters"));
            defined.add((String) definition.get("name"));
        }
        assertTrue(defined.containsAll(List.of("add", "report_bug", "request_feature")), defined.toString());
        assertEquals(defined.stream().sorted().toList(), sized.stream().sorted().toList());
    }

    /** The bug tool answers without the server's handler, and the report gets its span. */
    static void checkFeedback(Telemetry telemetry, String replyText) {
        assertTrue(replyText.contains("report_id"), replyText);
        SpanData feedback = telemetry.span(SpanKind.INTERNAL, "execute_tool report_bug");
        assertEquals("add", attr(feedback, Semconv.GEN_AI_FEEDBACK_TOOL_NAME));
        SpanData server = telemetry.span(SpanKind.SERVER, "tools/call report_bug");
        assertEquals(server.getSpanId(), feedback.getParentSpanId());
    }

    static Map<String, Object> addArguments() {
        return Map.of("a", 2, "b", 3, "intent", "check the sum");
    }

    static Map<String, Object> bugArguments() {
        return Map.of("tool_name", "add", "summary", "wrong sum", "goal", "add two numbers", "actual", "it gave 6");
    }
}
