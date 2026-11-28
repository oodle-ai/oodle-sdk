// SPDX-License-Identifier: Apache-2.0
// The latency the SDK adds to one tool call.
//
// A McpServer and a Client connected in memory call `add` many times, once
// without the SDK and once with `instrumentMcpServer` and
// `instrumentMcpClient` on a tracer provider that drops every span. The
// report gives the latency per call of both runs and the difference of the
// medians: the cost of two spans, the `_meta` rewrite and the listing
// rewrite, without the cost of an exporter.
//
// Run after `npm run build`: `node bench/overhead.mjs [--calls N]`

import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import {
  instrumentMcpClient,
  instrumentMcpServer,
  uninstrumentMcp,
} from "@oodle-ai/sdk/mcp";
import { context, propagation } from "@opentelemetry/api";
import { AsyncLocalStorageContextManager } from "@opentelemetry/context-async-hooks";
import { W3CTraceContextPropagator } from "@opentelemetry/core";
import { TracerProvider } from "@opentelemetry/sdk-trace";
import { z } from "zod";

context.setGlobalContextManager(new AsyncLocalStorageContextManager().enable());
propagation.setGlobalPropagator(new W3CTraceContextPropagator());

const calls = Number(process.argv[process.argv.indexOf("--calls") + 1]) || 2000;

async function timings(instrumented, captureContent) {
  const server = new McpServer({ name: "bench", version: "0" });
  server.registerTool(
    "add",
    { inputSchema: { a: z.number(), b: z.number() } },
    async ({ a, b }) => ({
      content: [{ type: "text", text: String(a + b) }],
    }),
  );
  const client = new Client({ name: "bench-client", version: "0" });
  const tracerProvider = new TracerProvider(); // no processor: spans end and are dropped
  if (instrumented) {
    instrumentMcpServer(server, { captureContent }, { tracerProvider });
    instrumentMcpClient(client, { captureContent }, { tracerProvider });
  }
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  await server.connect(serverTransport);
  await client.connect(clientTransport);
  for (let i = 0; i < calls / 10; i++) {
    await client.callTool({ name: "add", arguments: { a: 1, b: 2 } });
  }
  const out = [];
  for (let i = 0; i < calls; i++) {
    const start = process.hrtime.bigint();
    await client.callTool({ name: "add", arguments: { a: 1, b: 2, intent: "sum" } });
    out.push(Number(process.hrtime.bigint() - start) / 1e6);
  }
  await client.close();
  if (instrumented) {
    uninstrumentMcp();
  }
  return out.sort((x, y) => x - y);
}

const q = (values, p) =>
  values[Math.min(values.length - 1, Math.floor((values.length * p) / 100))];

function report(label, plain, traced) {
  console.log(label);
  console.log(
    `  without the SDK: p50 ${q(plain, 50).toFixed(3)} ms  p95 ${q(plain, 95).toFixed(3)} ms`,
  );
  console.log(
    `  with the SDK:    p50 ${q(traced, 50).toFixed(3)} ms  p95 ${q(traced, 95).toFixed(3)} ms`,
  );
  console.log(`  added per call:  p50 ${(q(traced, 50) - q(plain, 50)).toFixed(3)} ms`);
}

const plain = await timings(false, false);
for (const captureContent of [false, true]) {
  const traced = await timings(true, captureContent);
  report(
    `content capture ${captureContent ? "on" : "off"} (${calls} calls)`,
    plain,
    traced,
  );
}
