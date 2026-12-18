// SPDX-License-Identifier: Apache-2.0
package e2e;

import ai.oodle.sdk.mcp.CoreOptions;
import ai.oodle.sdk.mcp.OodleMcp;
import ai.oodle.sdk.mcp.OodleMcpServlet;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;

/**
 * A Java MCP server, instrumented with {@code OodleMcp}. Over stdio by default; {@code --http
 * PORT} serves streamable HTTP on 127.0.0.1:PORT at {@code /mcp}.
 */
public final class Server {
    private Server() {}

    public static void main(String[] args) throws Exception {
        OodleMcp.Options options = OodleMcp.Options.defaults().openTelemetry(CoreOptions.of(SpansSink.setupTelemetry()));
        int flag = Arrays.asList(args).indexOf("--http");
        McpSchema.Tool add = McpSchema.Tool.builder(
                        "add",
                        Map.of(
                                "type", "object",
                                "properties", Map.of("a", Map.of("type", "number"), "b", Map.of("type", "number")),
                                "required", List.of("a", "b")))
                .description("Add two numbers.")
                .build();
        if (flag < 0) {
            StdioServerTransportProvider transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper());
            McpSyncServer server = serve(McpServer.sync(OodleMcp.instrument(transport, options)), add);
            // The transport reads stdin on its own thread; the process ends when the client closes it.
            new CountDownLatch(1).await();
            server.close();
            return;
        }
        HttpServletStreamableServerTransportProvider transport = HttpServletStreamableServerTransportProvider.builder()
                .mcpEndpoint("/mcp")
                .contextExtractor(OodleMcpServlet.contextExtractor())
                .build();
        serve(McpServer.sync(OodleMcp.instrument(transport, options)), add);
        File base = Files.createTempDirectory("oodle-e2e-tomcat").toFile();
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(base.getAbsolutePath());
        tomcat.setPort(Integer.parseInt(args[flag + 1]));
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        Context context = tomcat.addContext("", base.getAbsolutePath());
        Wrapper wrapper = context.createWrapper();
        wrapper.setName("mcp");
        wrapper.setServlet(transport);
        wrapper.setAsyncSupported(true);
        context.addChild(wrapper);
        context.addServletMapping("/*", "mcp");
        tomcat.start();
        tomcat.getServer().await();
    }

    private static McpSyncServer serve(McpServer.SyncSpecification<?> spec, McpSchema.Tool add) {
        return spec.serverInfo("cross-language", "0.0.0")
                .toolCall(add, (exchange, request) -> {
                    double a = ((Number) request.arguments().get("a")).doubleValue();
                    double b = ((Number) request.arguments().get("b")).doubleValue();
                    double sum = a + b;
                    String text = sum == Math.rint(sum) ? String.valueOf((long) sum) : String.valueOf(sum);
                    return McpSchema.CallToolResult.builder()
                            .content(List.of(McpSchema.TextContent.builder(text).build()))
                            .build();
                })
                .build();
    }
}
