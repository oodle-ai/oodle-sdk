// SPDX-License-Identifier: Apache-2.0
// Domain attribute rules that depend on time or on state between messages.
// Each rule is observed through `ServerCore.receive` and the log, the way a
// host sees it; the test does not reach into the resolver.

import {
  InMemorySpanExporter,
  SimpleSpanProcessor,
  TracerProvider,
} from "@opentelemetry/sdk-trace";
import { afterEach, expect, test } from "vitest";
import { type LogRecord, setLogSink } from "../src/core/logging.js";
import { clock, PROVIDER_WARNING_INTERVAL_S } from "../src/mcp/domain.js";
import { type McpConfig, ServerCore, TransportInfo } from "../src/mcp/index.js";

const realNow = clock.now;
const logs: LogRecord[] = [];

afterEach(() => {
  clock.now = realNow;
  setLogSink(undefined);
  logs.length = 0;
});

function capture(): void {
  setLogSink((record) => {
    if (record.level === "WARNING" && record.logger === "oodle_sdk.mcp") {
      logs.push(record);
    }
  });
}

function receive(core: ServerCore): void {
  const inbound = core.receive(
    { jsonrpc: "2.0", id: 1, method: "tools/list" },
    new TransportInfo({ kind: "stdio" }),
  );
  inbound.complete({ jsonrpc: "2.0", id: 1, result: { tools: [] } });
}

function failing(): never {
  throw new Error("boom");
}

const failingConfig: McpConfig = { attributesProvider: failing };

test("the first warning is logged right after boot", () => {
  // A clock near zero must not look like a recent warning.
  clock.now = () => 1.0;
  capture();
  const core = new ServerCore(failingConfig);

  receive(core);

  expect(logs.map((r) => r.message)).toEqual(["attributes_provider failed: Error: boom"]);
});

test("repeated provider failures warn once per interval", () => {
  let now = 100.0;
  clock.now = () => now;
  capture();
  const core = new ServerCore(failingConfig);

  for (let i = 0; i < 3; i += 1) {
    receive(core);
  }
  now += PROVIDER_WARNING_INTERVAL_S;
  receive(core);

  expect(logs).toHaveLength(2);
});

test("the warning state is per instance", () => {
  // Two servers in one process each warn about the same key.
  capture();
  new ServerCore({ attributes: { "mcp.method.name": "x" } });
  new ServerCore({ attributes: { "mcp.method.name": "x" } });

  expect(logs.map((r) => r.message)).toEqual([
    "domain attribute ignored: mcp.method.name is set by the SDK",
    "domain attribute ignored: mcp.method.name is set by the SDK",
  ]);
});

test("an empty list is a valid attribute value", () => {
  const exporter = new InMemorySpanExporter();
  const provider = new TracerProvider({
    spanProcessors: [new SimpleSpanProcessor({ exporter })],
  });
  capture();
  const core = new ServerCore({ attributes: { "example.tags": [] } }, undefined, {
    tracerProvider: provider,
  });

  receive(core);

  expect(logs).toEqual([]);
  const [span] = exporter.getFinishedSpans();
  expect(span?.attributes["example.tags"]).toEqual([]);
});

test("an async provider warns and adds nothing", () => {
  const exporter = new InMemorySpanExporter();
  const provider = new TracerProvider({
    spanProcessors: [new SimpleSpanProcessor({ exporter })],
  });
  capture();
  // A host that is typed loosely can pass an `async` function; it must not
  // pass as an empty mapping in silence.
  const asyncProvider = (async () => ({
    "example.tenant": "acme",
  })) as unknown as McpConfig["attributesProvider"];
  const core = new ServerCore({ attributesProvider: asyncProvider }, undefined, {
    tracerProvider: provider,
  });

  receive(core);

  expect(logs.map((l) => l.message)).toEqual([
    "attributes_provider failed: returned a Promise; the provider must be synchronous",
  ]);
  const [span] = exporter.getFinishedSpans();
  expect(span?.attributes).not.toHaveProperty("example.tenant");
});
