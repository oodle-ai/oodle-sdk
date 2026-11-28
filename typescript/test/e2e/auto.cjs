// SPDX-License-Identifier: Apache-2.0
// Zero-code mode end to end, on the built package and the CommonJS loader:
// `registerInstrumentations` patches each MCP library as `require` loads it.
// vitest loads modules itself, so this path runs under plain Node after
// `npm run build`: `node test/e2e/auto.cjs`.

const assert = require("node:assert/strict");
const { SpanKind, context, propagation } = require("@opentelemetry/api");
const { AsyncLocalStorageContextManager } = require("@opentelemetry/context-async-hooks");
const { W3CTraceContextPropagator } = require("@opentelemetry/core");
const { registerInstrumentations } = require("@opentelemetry/instrumentation");
const { MeterProvider } = require("@opentelemetry/sdk-metrics");
const {
  InMemorySpanExporter,
  SimpleSpanProcessor,
  TracerProvider,
} = require("@opentelemetry/sdk-trace");
const { z } = require("zod");

// The instrumentation must exist before the libraries load.
const { OodleMcpInstrumentation } = require("@oodle-ai/sdk/mcp");

context.setGlobalContextManager(new AsyncLocalStorageContextManager().enable());
propagation.setGlobalPropagator(new W3CTraceContextPropagator());
const exporter = new InMemorySpanExporter();
const tracerProvider = new TracerProvider({
  spanProcessors: [new SimpleSpanProcessor({ exporter })],
});
const meterProvider = new MeterProvider();
registerInstrumentations({
  tracerProvider,
  meterProvider,
  instrumentations: [new OodleMcpInstrumentation()],
});

async function roundTrip(name, make) {
  exporter.reset();
  const { server, client, pair } = make();
  server.registerTool(
    "add",
    { inputSchema: z.object({ a: z.number(), b: z.number() }) },
    async ({ a, b }) => ({
      content: [{ type: "text", text: String(a + b) }],
    }),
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
  const kinds = spans.map((s) => s.kind).sort();
  assert.deepEqual(
    kinds,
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
  console.log(`ok ${name}`);
}

async function main() {
  await roundTrip("@modelcontextprotocol/sdk 1.x", () => {
    const { McpServer } = require("@modelcontextprotocol/sdk/server/mcp.js");
    const { Client } = require("@modelcontextprotocol/sdk/client/index.js");
    const { InMemoryTransport } = require("@modelcontextprotocol/sdk/inMemory.js");
    return {
      server: new McpServer({ name: "e2e", version: "0" }),
      client: new Client({ name: "e2e-client", version: "0" }),
      pair: () => InMemoryTransport.createLinkedPair(),
    };
  });
  await roundTrip("@modelcontextprotocol/server and client 2.x", () => {
    const { McpServer, InMemoryTransport } = require("@modelcontextprotocol/server");
    const { Client } = require("@modelcontextprotocol/client");
    return {
      server: new McpServer({ name: "e2e", version: "0" }),
      client: new Client({ name: "e2e-client", version: "0" }),
      pair: () => InMemoryTransport.createLinkedPair(),
    };
  });
}

main().catch((error) => {
  console.error(error);
  process.exit(1);
});
