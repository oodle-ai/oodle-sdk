// SPDX-License-Identifier: Apache-2.0
// A TypeScript (Node) MCP server over stdio, instrumented with @oodle-ai/sdk/mcp.

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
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

const transport = new StdioServerTransport();
transport.onclose = async () => {
  await provider.shutdown();
  process.exit(0);
};
await server.connect(transport);
