// SPDX-License-Identifier: Apache-2.0
// The latency the SDK adds to one tool call.
//
// A McpServer and a Client connected in memory call `add` many times: once
// without the SDK, once with `instrumentMcpServer` on the server, once with
// `instrumentMcpClient` on the client, and once with both, on a tracer
// provider that drops every span. The report gives the difference of the
// medians for each: the cost of one span, the `_meta` rewrite and the
// listing rewrite, without the cost of an exporter.
//
// A deployment instruments one side per process, so the per-side numbers
// are the ones to compare with the design target. The run with both sides
// counts two instrumented hops per call.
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

async function timings({
  serverSide = false,
  clientSide = false,
  captureContent = false,
}) {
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
  if (serverSide) {
    instrumentMcpServer(server, { captureContent }, { tracerProvider });
  }
  if (clientSide) {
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
  if (serverSide || clientSide) {
    uninstrumentMcp();
  }
  return out.sort((x, y) => x - y);
}

const q = (values, p) =>
  values[Math.min(values.length - 1, Math.floor((values.length * p) / 100))];

function report(label, plain, traced) {
  const added = q(traced, 50) - q(plain, 50);
  console.log(
    `  ${label.padEnd(34)} p50 ${q(traced, 50).toFixed(3)} ms  p95 ${q(traced, 95).toFixed(3)} ms` +
      `  added p50 ${added >= 0 ? "+" : ""}${added.toFixed(3)} ms`,
  );
}

const runs = [
  ["server instrumented", { serverSide: true }],
  ["client instrumented", { clientSide: true }],
  ["both sides", { serverSide: true, clientSide: true }],
];
const plain = await timings({});
console.log(`${calls} calls, content capture off`);
console.log(
  `  ${"without the SDK".padEnd(34)} p50 ${q(plain, 50).toFixed(3)} ms  p95 ${q(plain, 95).toFixed(3)} ms`,
);
for (const [label, sides] of runs) {
  report(label, plain, await timings(sides));
}
console.log(`${calls} calls, content capture on`);
for (const [label, sides] of runs) {
  report(label, plain, await timings({ ...sides, captureContent: true }));
}
