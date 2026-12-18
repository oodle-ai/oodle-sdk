// SPDX-License-Identifier: Apache-2.0
package e2e;

import ai.oodle.sdk.mcp.CoreOptions;
import ai.oodle.sdk.mcp.OodleMcp;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A Java MCP client, instrumented with {@code OodleMcp}. {@code Client <server command...>}
 * spawns the server over stdio; the server writes its spans to the file named by {@code
 * E2E_SERVER_SPANS}. {@code Client --url URL} connects over streamable HTTP to a server that runs
 * already. The last line on stdout is the JSON of the tool's text result.
 */
public final class Client {
    private Client() {}

    public static void main(String[] args) throws Exception {
        OpenTelemetrySdk sdk = SpansSink.setupTelemetry();
        OodleMcp.Options options = OodleMcp.Options.defaults().openTelemetry(CoreOptions.of(sdk));
        McpClientTransport transport;
        if (args[0].equals("--url")) {
            URI url = URI.create(args[1]);
            transport = HttpClientStreamableHttpTransport.builder(url.getScheme() + "://" + url.getAuthority())
                    .endpoint(url.getPath())
                    .build();
            options = options.serverUrl(args[1]);
        } else {
            ServerParameters params = ServerParameters.builder(args[0])
                    .args(Arrays.asList(args).subList(1, args.length))
                    .env(Map.of("E2E_SPANS", System.getenv("E2E_SERVER_SPANS")))
                    .build();
            transport = new StdioClientTransport(params, McpJsonDefaults.getMapper());
        }
        McpSyncClient client = McpClient.sync(OodleMcp.instrumentClient(transport, options))
                .clientInfo(new McpSchema.Implementation("cross-language-client", "0.0.0"))
                .requestTimeout(Duration.ofSeconds(60))
                .build();
        client.initialize();
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("a", 2);
        arguments.put("b", 3);
        arguments.put("intent", "add two numbers");
        McpSchema.CallToolResult result;
        Span root = sdk.getTracer("e2e").spanBuilder("e2e client").startSpan();
        try (Scope ignored = root.makeCurrent()) {
            result = client.callTool(
                    McpSchema.CallToolRequest.builder("add").arguments(arguments).build());
        } finally {
            root.end();
        }
        client.closeGracefully();
        sdk.close();
        Object text = result.content().isEmpty() || !(result.content().get(0) instanceof McpSchema.TextContent t)
                ? null
                : t.text();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("text", text);
        out.put("isError", Boolean.TRUE.equals(result.isError()));
        System.out.println(McpJsonDefaults.getMapper().writeValueAsString(out));
        System.exit(0);
    }

}
