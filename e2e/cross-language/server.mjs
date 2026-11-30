// SPDX-License-Identifier: Apache-2.0
// A TypeScript (Node) MCP server, instrumented with @oodle-ai/sdk/mcp.
// Over stdio by default; `--http PORT` serves streamable HTTP on
// 127.0.0.1:PORT at `/mcp`.

import { randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { instrumentMcpServer } from "@oodle-ai/sdk/mcp";
import { z } from "zod";
import { setupTelemetry } from "./spans_sink.mjs";

const provider = setupTelemetry();
const server = new McpServer({ name: "cross-language", version: "0.0.0" });
server.registerTool(
  "add",
  { description: "Add two numbers.", inputSchema: { a: z.number(), b: z.number() } },
  async ({ a, b }) => ({ content: [{ type: "text", text: String(a + b) }] }),
);
instrumentMcpServer(server, {}, { tracerProvider: provider });

const httpFlag = process.argv.indexOf("--http");
if (httpFlag === -1) {
  const transport = new StdioServerTransport();
  transport.onclose = async () => {
    await provider.shutdown();
    process.exit(0);
  };
  await server.connect(transport);
} else {
  // One stateful session: the test runs one client against this server.
  const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: () => randomUUID() });
  await server.connect(transport);
  const httpServer = createServer((req, res) => {
    if (req.url !== "/mcp") {
      res.writeHead(404).end();
      return;
    }
    transport.handleRequest(req, res).catch((error) => {
      console.error(error);
      if (!res.headersSent) {
        res.writeHead(500).end();
      }
    });
  });
  httpServer.listen(Number(process.argv[httpFlag + 1]), "127.0.0.1");
  process.on("SIGTERM", () => {
    httpServer.close();
    Promise.resolve(transport.close())
      .then(() => provider.shutdown())
      .finally(() => process.exit(0));
  });
}
