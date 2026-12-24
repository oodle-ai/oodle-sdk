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
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The hooks of the 2026-07-28 ("modern") API, on a live server and client of the MCP Java SDK. */
class ModernLiveTest {

    private static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();
    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    /** One tool, add, that records what its handler sees. */
    private static final class Tools implements McpSyncToolRepository {
        private final McpSyncTool add;

        Tools(LiveSupport.Telemetry telemetry) {
            Map<String, Object> schema = Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of("a", Map.of("type", "integer"), "b", Map.of("type", "integer")),
                    "required",
                    List.of("a", "b"),
                    "additionalProperties",
                    false);
            this.add = McpSyncTool.of(
                    Tool.builder("add", schema).description("Adds two numbers").build(), (ctx, request) -> {
                        telemetry.handlerRan(request.arguments());
                        int sum = ((Number) request.arguments().get("a")).intValue()
                                + ((Number) request.arguments().get("b")).intValue();
                        return McpSyncResponse.result(CallToolResult.builder()
                                .addContent(
                                        TextContent.builder(String.valueOf(sum)).build())
                                .build());
                    });
        }

        @Override
        public ToolsPage list(McpRequestContext ctx, String cursor) {
            return ToolsPage.of(List.of(add.definition()));
        }

        @Override
        public McpSyncTool find(McpRequestContext ctx, String name) {
            return "add".equals(name) ? add : null;
        }
    }

    private static McpRequestManager server(LiveSupport.Telemetry telemetry) {
        McpServer server = McpServer.builder()
                .serverInfo(Implementation.builder("live-server", "1.0.0").build())
                .feature(ToolsFeature.ofSync(new Tools(telemetry)))
                .build();
        return OodleMcp.instrument(server, telemetry.options());
    }

    private static McpSyncClient client(McpClientTransport transport) {
        return McpClient.sync(transport)
                .clientInfo(Implementation.builder("live-client", "1.0.0").build())
                .build();
    }

    /** Lists, calls the tool with an intent, and files a bug report. Gives the report reply. */
    private static String exercise(McpSyncClient client) {
        LiveSupport.checkListing(MAPPER.convertValue(client.listTools().list(), MAP));
        CallToolResult sum =
                client.tool("add").arguments(LiveSupport.addArguments()).call();
        assertEquals("5", ((TextContent) sum.content().get(0)).text());
        CallToolResult bug =
                client.tool("report_bug").arguments(LiveSupport.bugArguments()).call();
        return ((TextContent) bug.content().get(0)).text();
    }

    @Test
    void httpTracesEachRequestOnBothSides() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            HttpServletMcpTransport transport = HttpServletMcpTransport.builder(server(telemetry))
                    .endpoint("/mcp")
                    .contextExtractor(OodleMcpServlet.contextExtractor())
                    .build();
            try (LiveSupport.HttpServer http = new LiveSupport.HttpServer(transport)) {
                String url = http.url() + "/mcp";
                McpClientTransport clientTransport = OodleMcp.instrumentClient(
                        HttpClientMcpTransport.builder(url).build(),
                        telemetry.options().serverUrl(url));
                String reply = exercise(client(clientTransport));
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getKind() == SpanKind.SERVER)
                                .count()
                        >= 3);

                // A modern request names its client and its protocol in _meta.
                LiveSupport.checkToolCall(telemetry, "tcp");
                LiveSupport.checkFeedback(telemetry, reply);
                LiveSupport.checkCatalog(telemetry);
                SpanData call = telemetry.span(SpanKind.SERVER, "tools/call add");
                assertNotNull(attr(call, Semconv.MCP_PROTOCOL_VERSION));
                assertEquals("127.0.0.1", attr(call, Semconv.CLIENT_ADDRESS));
                assertEquals(
                        "127.0.0.1", attr(telemetry.span(SpanKind.CLIENT, "tools/call add"), Semconv.SERVER_ADDRESS));
            }
        }
    }

    @Test
    void stdioTracesEachRequestOnBothSidesWithoutLinks() throws Exception {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut, 1 << 16);
            PipedOutputStream serverOut = new PipedOutputStream();
            PipedInputStream clientIn = new PipedInputStream(serverOut, 1 << 16);
            StdioMcpTransport serverTransport = new StdioMcpTransport(server(telemetry), MAPPER, serverIn, serverOut);
            serverTransport.start().subscribe();
            try (StdioMcpClientTransport stdio =
                    StdioMcpClientTransport.builder(clientIn, clientOut).start()) {
                McpClientTransport clientTransport = OodleMcp.instrumentClient(stdio, telemetry.options());
                String reply = exercise(client(clientTransport));
                telemetry.await(spans -> spans.stream()
                                .filter(s -> s.getKind() == SpanKind.SERVER)
                                .count()
                        >= 3);

                LiveSupport.checkToolCall(telemetry, "pipe");
                LiveSupport.checkFeedback(telemetry, reply);
                LiveSupport.checkCatalog(telemetry);
                assertTrue(telemetry
                        .span(SpanKind.SERVER, "tools/call add")
                        .getLinks()
                        .isEmpty());
            } finally {
                serverTransport.closeGracefully().block();
            }
        }
    }

    @Test
    void aSecondInstrumentCallGivesTheSameWrapper() {
        try (LiveSupport.Telemetry telemetry = new LiveSupport.Telemetry()) {
            McpRequestManager once = server(telemetry);
            assertSame(once, OodleMcp.instrument(once));
            assertNotNull(OodleMcp.serverCore(once), "the host API reaches the core");
            assertNull(OodleMcp.serverCore(new Object()));
        }
    }
}
