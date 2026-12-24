// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.live;

import static ai.oodle.sdk.mcp.live.LiveSupport.attr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.mcp.OodleMcp;
import ai.oodle.sdk.mcp.OodleMcpServlet;
import ai.oodle.sdk.mcp.TransportInfo;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** The hooks of the 2025-11-25 ("legacy") API, on a live server and client of the MCP Java SDK. */
class LegacyLiveTest {

    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    private static McpSchema.Tool addTool() {
        Map<String, Object> schema = Map.of(
                "type",
                "object",
                "properties",
                Map.of("a", Map.of("type", "integer"), "b", Map.of("type", "integer")),
                "required",
                List.of("a", "b"),
                "additionalProperties",
                false);
        return McpSchema.Tool.builder("add", schema)
                .description("Adds two numbers")
                .build();
    }

    private static McpSchema.CallToolResult add(LiveSupport.Telemetry telemetry, McpSchema.CallToolRequest request) {
        telemetry.handlerRan(request.arguments());
        int sum = ((Number) request.arguments().get("a")).intValue()
                + ((Number) request.arguments().get("b")).intValue();
        return McpSchema.CallToolResult.builder()
                .content(List.of(
                        McpSchema.TextContent.builder(String.valueOf(sum)).build()))
                .build();
    }

    private static McpSyncClient client(McpClientTransport transport) {
        McpSyncClient client = McpClient.sync(transport)
                .clientInfo(
                        McpSchema.Implementation.builder("live-client", "1.0.0").build())
                .requestTimeout(Duration.ofSeconds(10))
                .build();
        client.initialize();
        return client;
    }

    /** Lists, calls the tool with an intent, and files a bug report. Gives the report reply. */
    private static String exercise(McpSyncClient client) {
        LiveSupport.checkListing(MAPPER.convertValue(client.listTools(), MAP));
        McpSchema.CallToolResult sum = client.callTool(McpSchema.CallToolRequest.builder("add")
                .arguments(LiveSupport.addArguments())
                .build());
        assertEquals("5", ((McpSchema.TextContent) sum.content().get(0)).text());
        McpSchema.CallToolResult bug = client.callTool(McpSchema.CallToolRequest.builder("report_bug")
                .arguments(LiveSupport.bugArguments())
                .build());
        return ((McpSchema.TextContent) bug.content().get(0)).text();
    }

    @Test
    void streamableHttpTracesEachMessageOnBothSides() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            HttpServletStreamableServerTransportProvider transport =
                    HttpServletStreamableServerTransportProvider.builder()
                            .mcpEndpoint("/mcp")
                            .contextExtractor(OodleMcpServlet.contextExtractor())
                            .build();
            McpSyncServer server = McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .instructions("Adds numbers.")
                    .toolCall(addTool(), (exchange, request) -> add(telemetry, request))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpClientTransport clientTransport = HttpClientStreamableHttpTransport.builder(http.url())
                        .endpoint("/mcp")
                        .build();
                McpSyncClient client = client(OodleMcp.instrumentClient(
                        clientTransport, telemetry.options().serverUrl(http.url() + "/mcp")));
                String reply = exercise(client);
                client.closeGracefully();
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getKind() == SpanKind.SERVER)
                                .count()
                        >= 4);

                LiveSupport.checkToolCall(telemetry, "tcp");
                LiveSupport.checkFeedback(telemetry, reply);
                LiveSupport.checkCatalog(telemetry);
                SpanData call = telemetry.span(SpanKind.SERVER, "tools/call add");
                assertNotNull(attr(call, Semconv.MCP_SESSION_ID), "a stateful session has an id");
                assertEquals("127.0.0.1", attr(call, Semconv.CLIENT_ADDRESS));
                assertEquals("1.1", attr(call, Semconv.NETWORK_PROTOCOL_VERSION));
                SpanData clientCall = telemetry.span(SpanKind.CLIENT, "tools/call add");
                assertEquals("127.0.0.1", attr(clientCall, Semconv.SERVER_ADDRESS));
                SpanData initialize = telemetry.span(SpanKind.SERVER, "initialize");
                assertEquals("live-client", attr(initialize, Semconv.MCP_CLIENT_NAME));
                // The library answers initialize in the session factory, without the id.
                assertNull(attr(initialize, Semconv.JSONRPC_REQUEST_ID));
                assertTrue(server.getServerInfo() != null);
            } finally {
                server.closeGracefully();
            }
        }
    }

    @Test
    void theInstructionsTellTheAgentAboutIntentAndFeedback() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                    .messageEndpoint("/mcp")
                    .build();
            McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .instructions("Adds numbers.")
                    .toolCall(addTool(), (exchange, request) -> add(telemetry, request))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpSyncClient client = McpClient.sync(HttpClientStreamableHttpTransport.builder(http.url())
                                .endpoint("/mcp")
                                .build())
                        .requestTimeout(Duration.ofSeconds(10))
                        .build();
                McpSchema.InitializeResult result = client.initialize();
                assertTrue(result.instructions().startsWith("Adds numbers.\n\nIntent:"), result.instructions());
                assertTrue(result.instructions().contains("report_bug"));
                client.closeGracefully();
            }
        }
    }

    @Test
    void statelessHttpTracesEachMessageOnBothSides() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                    .messageEndpoint("/mcp")
                    .contextExtractor(OodleMcpServlet.contextExtractor())
                    .build();
            McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> add(telemetry, request))
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                McpClientTransport clientTransport = HttpClientStreamableHttpTransport.builder(http.url())
                        .endpoint("/mcp")
                        .build();
                McpSyncClient client = client(OodleMcp.instrumentClient(clientTransport, telemetry.options()));
                String reply = exercise(client);
                client.closeGracefully();
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getKind() == SpanKind.SERVER)
                                .count()
                        >= 4);

                // A stateless server remembers no initialize: the User-Agent names the client.
                LiveSupport.checkToolCall(telemetry, "tcp", "Java-http-client");
                LiveSupport.checkFeedback(telemetry, reply);
                LiveSupport.checkCatalog(telemetry);
                SpanData call = telemetry.span(SpanKind.SERVER, "tools/call add");
                assertNull(attr(call, Semconv.MCP_SESSION_ID), "a stateless server has no session");
                assertNotNull(attr(telemetry.span(SpanKind.SERVER, "initialize"), Semconv.JSONRPC_REQUEST_ID));
            }
        }
    }

    @Test
    void stdioTracesEachMessageOnBothSidesWithoutLinks() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 1 << 16);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 1 << 16);
            McpServerTransportProvider transport = new StdioServerTransportProvider(MAPPER, serverIn, serverOut);
            McpSyncServer server = McpServer.sync(OodleMcp.instrument(transport, telemetry.options()))
                    .serverInfo("live-server", "1.0.0")
                    .toolCall(addTool(), (exchange, request) -> add(telemetry, request))
                    .build();
            McpSyncClient client = client(OodleMcp.instrumentClient(
                    new PipeClientTransport(clientIn, clientOut),
                    telemetry.options().transport(TransportInfo.Kind.STDIO)));
            String reply = exercise(client);
            telemetry.await(spans ->
                    spans.stream().filter(s -> s.getKind() == SpanKind.SERVER).count() >= 4);

            LiveSupport.checkToolCall(telemetry, "pipe");
            LiveSupport.checkFeedback(telemetry, reply);
            LiveSupport.checkCatalog(telemetry);
            SpanData call = telemetry.span(SpanKind.SERVER, "tools/call add");
            assertTrue(call.getLinks().isEmpty(), "stdio has no HTTP context to link");
            client.closeGracefully();
            server.closeGracefully();
        }
    }

    @Test
    void aSecondInstrumentCallGivesTheSameWrapper() {
        HttpServletStatelessServerTransport transport =
                HttpServletStatelessServerTransport.builder().build();
        var once = OodleMcp.instrument(transport);
        assertSame(once, OodleMcp.instrument(once));
    }

    /** A client transport over two streams, in place of a server process. */
    static final class PipeClientTransport implements McpClientTransport {
        private final BufferedReader in;
        private final OutputStream out;
        private volatile boolean closed;

        PipeClientTransport(InputStream in, OutputStream out) {
            this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            this.out = out;
        }

        @Override
        public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
            Thread reader = new Thread(() -> {
                try {
                    String line;
                    while (!closed && (line = in.readLine()) != null) {
                        McpSchema.JSONRPCMessage message = McpSchema.deserializeJsonRpcMessage(MAPPER, line);
                        handler.apply(Mono.just(message))
                                .flatMap(this::sendMessage)
                                .subscribe();
                    }
                } catch (IOException e) {
                    // The pipe closed.
                }
            });
            reader.setDaemon(true);
            reader.start();
            return Mono.empty();
        }

        @Override
        public synchronized Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
            return Mono.fromRunnable(() -> {
                try {
                    synchronized (out) {
                        out.write((MAPPER.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
        }

        @Override
        public Mono<Void> closeGracefully() {
            return Mono.fromRunnable(() -> closed = true);
        }

        @Override
        public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
            return MAPPER.convertValue(data, typeRef);
        }
    }
}
