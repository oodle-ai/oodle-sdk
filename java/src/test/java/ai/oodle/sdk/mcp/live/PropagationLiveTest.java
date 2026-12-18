// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.mcp.CoreOptions;
import ai.oodle.sdk.mcp.McpConfig;
import ai.oodle.sdk.mcp.OodleMcp;
import ai.oodle.sdk.mcp.OodleMcpServlet;
import ai.oodle.sdk.mcp.ServerRegistry;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** The propagation rules that need a live server: P1, P3 and P5 of spec/mcp/propagation.md. */
class PropagationLiveTest {

    private static McpSchema.Tool addTool() {
        return McpSchema.Tool.builder(
                        "add",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("a", Map.of("type", "integer"), "b", Map.of("type", "integer"))))
                .build();
    }

    private static McpSchema.CallToolResult text(String value) {
        return McpSchema.CallToolResult.builder()
                .content(List.of(McpSchema.TextContent.builder(value).build()))
                .build();
    }

    private static McpSchema.CallToolRequest add() {
        return McpSchema.CallToolRequest.builder("add")
                .arguments(Map.of("a", 2, "b", 3))
                .build();
    }

    /** A propagator with a key of its own, so the test proves that the configured one is used. */
    private static final class TpPropagator implements TextMapPropagator {
        @Override
        public Collection<String> fields() {
            return List.of("tp");
        }

        @Override
        public <C> void inject(Context context, C carrier, TextMapSetter<C> setter) {
            SpanContext span = Span.fromContext(context).getSpanContext();
            if (span.isValid()) {
                setter.set(carrier, "tp", span.getTraceId() + ":" + span.getSpanId());
            }
        }

        @Override
        public <C> Context extract(Context context, C carrier, TextMapGetter<C> getter) {
            String value = getter.get(carrier, "tp");
            if (value == null || !value.contains(":")) {
                return context;
            }
            String[] parts = value.split(":");
            SpanContext remote = SpanContext.createFromRemoteParent(
                    parts[0], parts[1], TraceFlags.getSampled(), TraceState.getDefault());
            return context.with(Span.wrap(remote));
        }
    }

    @Test
    void aCustomPropagatorCarriesTheContext() throws Exception {
        try (LiveSupport.Telemetry server = new LiveSupport.Telemetry();
                LiveSupport.Telemetry client = new LiveSupport.Telemetry()) {
            // Each side uses its own OpenTelemetry, with the custom propagator.
            OodleMcp.Options serverOptions =
                    OodleMcp.Options.defaults().openTelemetry(CoreOptions.of(withPropagator(server)));
            OodleMcp.Options clientOptions =
                    OodleMcp.Options.defaults().openTelemetry(CoreOptions.of(withPropagator(client)));
            HttpServletStreamableServerTransportProvider transport =
                    HttpServletStreamableServerTransportProvider.builder()
                            .mcpEndpoint("/mcp")
                            .build();
            McpSyncServer mcp = McpServer.sync(OodleMcp.instrument(transport, serverOptions))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> text("5"))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpSyncClient sync = McpClient.sync(OodleMcp.instrumentClient(
                                HttpClientStreamableHttpTransport.builder(http.url())
                                        .endpoint("/mcp")
                                        .build(),
                                clientOptions))
                        .requestTimeout(Duration.ofSeconds(10))
                        .build();
                sync.initialize();
                sync.callTool(add());
                sync.closeGracefully();
                server.await(spans -> spans.stream().anyMatch(s -> s.getName().equals("tools/call add")));
                SpanData serverSpan = server.span(SpanKind.SERVER, "tools/call add");
                SpanData clientSpan = client.span(SpanKind.CLIENT, "tools/call add");
                assertEquals(clientSpan.getTraceId(), serverSpan.getTraceId());
                assertEquals(clientSpan.getSpanId(), serverSpan.getParentSpanId());
            } finally {
                mcp.closeGracefully();
            }
        }
    }

    private static io.opentelemetry.sdk.OpenTelemetrySdk withPropagator(LiveSupport.Telemetry telemetry) {
        return io.opentelemetry.sdk.OpenTelemetrySdk.builder()
                .setTracerProvider(telemetry.sdk.getSdkTracerProvider())
                .setMeterProvider(telemetry.sdk.getSdkMeterProvider())
                .setPropagators(io.opentelemetry.context.propagation.ContextPropagators.create(new TpPropagator()))
                .build();
    }

    @Test
    void eachRequestTakesItsOwnHttpParentOnAStatefulSession() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            HttpServletStreamableServerTransportProvider transport =
                    HttpServletStreamableServerTransportProvider.builder()
                            .mcpEndpoint("/mcp")
                            .contextExtractor(OodleMcpServlet.contextExtractor())
                            .build();
            McpSyncServer mcp = McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> text("5"))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                HttpClient raw = HttpClient.newHttpClient();
                String url = http.url() + "/mcp";
                HttpResponse<String> init = post(raw, url, null, null, """
                        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",\
                        "capabilities":{},"clientInfo":{"name":"raw","version":"1"}}}""");
                String session = init.headers().firstValue("mcp-session-id").orElseThrow();
                post(raw, url, session, null, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
                String first = "00-11111111111111111111111111111111-1111111111111111-01";
                String second = "00-22222222222222222222222222222222-2222222222222222-01";
                post(raw, url, session, first, call(2));
                post(raw, url, session, second, call(3));
                post(raw, url, session, null, call(4));
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getName().equals("tools/call add"))
                                .count()
                        == 3);
                List<SpanData> calls = telemetry.spans(SpanKind.SERVER).stream()
                        .filter(s -> s.getName().equals("tools/call add"))
                        .sorted((a, b) -> Long.compare(a.getStartEpochNanos(), b.getStartEpochNanos()))
                        .toList();
                assertEquals("1111111111111111", calls.get(0).getParentSpanId());
                assertEquals("2222222222222222", calls.get(1).getParentSpanId());
                assertFalse(calls.get(2).getParentSpanContext().isValid(), "no context gives a new root");
                assertNotEquals(calls.get(0).getTraceId(), calls.get(1).getTraceId());
            } finally {
                mcp.closeGracefully();
            }
        }
    }

    private static String call(int id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id
                + ",\"method\":\"tools/call\",\"params\":{\"name\":\"add\",\"arguments\":{\"a\":2,\"b\":3}}}";
    }

    private static HttpResponse<String> post(
            HttpClient raw, String url, String session, String traceparent, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2025-11-25")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) {
            request.header("Mcp-Session-Id", session);
        }
        if (traceparent != null) {
            request.header("traceparent", traceparent);
        }
        HttpResponse<String> response = raw.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() < 300, response.statusCode() + " " + response.body());
        return response;
    }

    @Test
    void concurrentCallsKeepTheirOwnParents() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            CyclicBarrier barrier = new CyclicBarrier(2);
            HttpServletStreamableServerTransportProvider transport =
                    HttpServletStreamableServerTransportProvider.builder()
                            .mcpEndpoint("/mcp")
                            .build();
            McpSyncServer mcp = McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> {
                        String mine = Span.current().getSpanContext().getSpanId();
                        try {
                            // Both handlers run at the same time; each still sees its own span.
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return text(mine + "|" + Span.current().getSpanContext().getSpanId());
                    })
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpAsyncClient client = McpClient.async(OodleMcp.instrumentClient(
                                HttpClientStreamableHttpTransport.builder(http.url())
                                        .endpoint("/mcp")
                                        .build(),
                                telemetry.options()))
                        .requestTimeout(Duration.ofSeconds(10))
                        .build();
                client.initialize().block();
                Span outer = telemetry.handlerTracer.spanBuilder("outer").startSpan();
                List<McpSchema.CallToolResult> results;
                try (Scope ignored = outer.makeCurrent()) {
                    results = Mono.zip(client.callTool(add()), client.callTool(add()))
                            .map(pair -> List.of(pair.getT1(), pair.getT2()))
                            .block(Duration.ofSeconds(10));
                    assertEquals(outer.getSpanContext(), Span.current().getSpanContext(), "the caller's span stays");
                } finally {
                    outer.end();
                }
                client.closeGracefully().block();
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getName().equals("tools/call add"))
                                .count()
                        == 4);
                List<String> serverSpans = telemetry.spans(SpanKind.SERVER).stream()
                        .filter(s -> s.getName().equals("tools/call add"))
                        .map(SpanData::getSpanId)
                        .toList();
                assertNotNull(results);
                for (McpSchema.CallToolResult result : results) {
                    String[] seen = ((McpSchema.TextContent) result.content().get(0))
                            .text()
                            .split("\\|");
                    assertEquals(seen[0], seen[1], "the span stayed the same across the wait");
                    assertTrue(serverSpans.contains(seen[0]), "the handler saw its server span");
                }
                assertNotEquals(
                        ((McpSchema.TextContent) results.get(0).content().get(0)).text(),
                        ((McpSchema.TextContent) results.get(1).content().get(0)).text());
            } finally {
                mcp.closeGracefully();
            }
        }
    }

    @Test
    void aFaultInTheSdkDoesNotFailTheCall() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            // The registry fails when the SDK reads it to record the metrics of the reply.
            ServerRegistry broken = new ServerRegistry(
                    () -> {
                        throw new IllegalStateException("broken registry");
                    },
                    null,
                    null);
            OodleMcp.Options options =
                    telemetry.options().config(McpConfig.defaults()).registry(broken);
            HttpServletStreamableServerTransportProvider transport =
                    HttpServletStreamableServerTransportProvider.builder()
                            .mcpEndpoint("/mcp")
                            .build();
            McpSyncServer mcp = McpServer.sync(OodleMcp.instrument(transport, options))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> text("5"))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpSyncClient client = McpClient.sync(HttpClientStreamableHttpTransport.builder(http.url())
                                .endpoint("/mcp")
                                .build())
                        .requestTimeout(Duration.ofSeconds(10))
                        .build();
                client.initialize();
                McpSchema.CallToolResult result = client.callTool(add());
                assertEquals("5", ((McpSchema.TextContent) result.content().get(0)).text());
                client.closeGracefully();
            } finally {
                mcp.closeGracefully();
            }
        }
    }
}
