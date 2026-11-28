// SPDX-License-Identifier: Apache-2.0
// Zero-code mode end to end, on the built package and the ESM loader:
// `node --import @oodle-ai/sdk/mcp/register test/e2e/auto.mjs`. The register
// entry installs the loader hook and the instrumentation; this file sets the
// global providers and then imports each MCP library.

import assert from "node:assert/strict";
import { context, metrics, propagation, SpanKind, trace } from "@opentelemetry/api";
import { AsyncLocalStorageContextManager } from "@opentelemetry/context-async-hooks";
import { W3CTraceContextPropagator } from "@opentelemetry/core";
import { MeterProvider } from "@opentelemetry/sdk-metrics";
import {
  InMemorySpanExporter,
  SimpleSpanProcessor,
  TracerProvider,
} from "@opentelemetry/sdk-trace";
import { z } from "zod";

context.setGlobalContextManager(new AsyncLocalStorageContextManager().enable());
propagation.setGlobalPropagator(new W3CTraceContextPropagator());
const exporter = new InMemorySpanExporter();
trace.setGlobalTracerProvider(
  new TracerProvider({ spanProcessors: [new SimpleSpanProcessor({ exporter })] }),
);
metrics.setGlobalMeterProvider(new MeterProvider());

async function roundTrip(name, { server, client, pair }) {
  exporter.reset();
  server.registerTool(
    "add",
    { inputSchema: z.object({ a: z.number(), b: z.number() }) },
    async ({ a, b }) => ({ content: [{ type: "text", text: String(a + b) }] }),
  );
  const [clientTransport, serverTransport] = pair();
  await server.connect(serverTransport);
  await client.connect(clientTransport);
  const result = await client.callTool({
    name: "add",
    arguments: { a: 2, b: 3, intent: "sum" },
  });
  await client.close();
  assert.equal(result.content[0].text, "5", `${name}: the tool answered`);
  const spans = exporter.getFinishedSpans().filter((s) => s.name === "tools/call add");
  assert.deepEqual(
    spans.map((s) => s.kind).sort(),
    [SpanKind.SERVER, SpanKind.CLIENT].sort(),
    `${name}: one span on each side`,
  );
  const serverSpan = spans.find((s) => s.kind === SpanKind.SERVER);
  const clientSpan = spans.find((s) => s.kind === SpanKind.CLIENT);
  assert.equal(
    serverSpan.parentSpanContext.spanId,
    clientSpan.spanContext().spanId,
    `${name}: P8`,
  );
  assert.equal(
    serverSpan.attributes["gen_ai.tool.call.intent"],
    "sum",
    `${name}: intent`,
  );
  console.log(`ok ${name} (esm)`);
}

{
  const { McpServer } = await import("@modelcontextprotocol/sdk/server/mcp.js");
  const { Client } = await import("@modelcontextprotocol/sdk/client/index.js");
  const { InMemoryTransport } = await import("@modelcontextprotocol/sdk/inMemory.js");
  await roundTrip("@modelcontextprotocol/sdk 1.x", {
    server: new McpServer({ name: "e2e", version: "0" }),
    client: new Client({ name: "e2e-client", version: "0" }),
    pair: () => InMemoryTransport.createLinkedPair(),
  });
}
{
  const { McpServer, InMemoryTransport } = await import("@modelcontextprotocol/server");
  const { Client } = await import("@modelcontextprotocol/client");
  await roundTrip("@modelcontextprotocol/server and client 2.x", {
    server: new McpServer({ name: "e2e", version: "0" }),
    client: new Client({ name: "e2e-client", version: "0" }),
    pair: () => InMemoryTransport.createLinkedPair(),
  });
}
