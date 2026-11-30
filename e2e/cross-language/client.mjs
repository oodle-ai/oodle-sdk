// SPDX-License-Identifier: Apache-2.0
// A TypeScript (Node) MCP client, instrumented with @oodle-ai/sdk/mcp.
// Usage: `client.mjs <server command...>` spawns the server over stdio; the
// server writes its spans to the file named by `E2E_SERVER_SPANS`.
// `client.mjs --url URL` connects over streamable HTTP to a server that runs
// already. The last line on stdout is the JSON of the tool's text result.

import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { getDefaultEnvironment, StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";
import { instrumentMcpClient } from "@oodle-ai/sdk/mcp";
import { setupTelemetry } from "./spans_sink.mjs";

const [command, ...args] = process.argv.slice(2);
const provider = setupTelemetry();
const tracer = provider.getTracer("e2e");

const client = new Client({ name: "cross-language-client", version: "0.0.0" });
instrumentMcpClient(client, {}, { tracerProvider: provider });
const transport =
  command === "--url"
    ? new StreamableHTTPClientTransport(new URL(args[0]))
    : new StdioClientTransport({
        command,
        args,
        env: { ...getDefaultEnvironment(), E2E_SPANS: process.env.E2E_SERVER_SPANS },
        stderr: "inherit",
      });
await client.connect(transport);
const result = await tracer.startActiveSpan("e2e client", async (span) => {
  try {
    return await client.callTool({ name: "add", arguments: { a: 2, b: 3, intent: "add two numbers" } });
  } finally {
    span.end();
  }
});
await client.close();
await provider.shutdown();
console.log(JSON.stringify({ text: result.content[0]?.text ?? null, isError: Boolean(result.isError) }));
