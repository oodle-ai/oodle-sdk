// SPDX-License-Identifier: Apache-2.0

import { resourceFromAttributes } from "@opentelemetry/resources";
import {
  AggregationTemporality,
  InMemoryMetricExporter,
  MeterProvider,
  PeriodicExportingMetricReader,
} from "@opentelemetry/sdk-metrics";
import { afterEach, describe, expect, it } from "vitest";
import * as semconv from "../src/core/semconv.js";
import { ToolCatalog } from "../src/mcp/catalog.js";
import { ENV_CAPTURE_TOOL_DEFINITIONS, resolve } from "../src/mcp/config.js";
import { ServerCore } from "../src/mcp/core.js";
import { TransportInfo } from "../src/mcp/message.js";

const PLAIN = { intent: false, feedback: false } as const;

function meter(): {
  provider: MeterProvider;
  gauge: (name: string) => Promise<[string, number][]>;
} {
  const exporter = new InMemoryMetricExporter(AggregationTemporality.CUMULATIVE);
  const reader = new PeriodicExportingMetricReader({
    exporter,
    exportIntervalMillis: 60_000,
  });
  const provider = new MeterProvider({
    readers: [reader],
    resource: resourceFromAttributes({ "service.instance.id": "test" }),
  });
  const gauge = async (name: string): Promise<[string, number][]> => {
    exporter.reset();
    await reader.forceFlush();
    return exporter
      .getMetrics()
      .flatMap((rm) => rm.scopeMetrics)
      .flatMap((sm) => sm.metrics)
      .filter((m) => m.descriptor.name === name)
      .flatMap((m) =>
        m.dataPoints.map((p): [string, number] => [
          String(p.attributes[semconv.GEN_AI_TOOL_NAME]),
          p.value as number,
        ]),
      )
      .sort(([a], [b]) => a.localeCompare(b));
  };
  return { provider, gauge };
}

function list(core: ServerCore, tools: Record<string, unknown>[]): void {
  const inbound = core.receive(
    { jsonrpc: "2.0", id: 1, method: "tools/list" },
    new TransportInfo({ kind: "stdio" }),
  );
  inbound.complete({ jsonrpc: "2.0", id: 1, result: { tools } });
}

describe("capture_tool_definitions", () => {
  afterEach(() => {
    delete process.env[ENV_CAPTURE_TOOL_DEFINITIONS];
  });

  it("is turned off by the environment", () => {
    process.env[ENV_CAPTURE_TOOL_DEFINITIONS] = "false";
    expect(resolve().captureToolDefinitions).toBe(false);
  });

  it("is not turned on by the environment", () => {
    process.env[ENV_CAPTURE_TOOL_DEFINITIONS] = "true";
    expect(resolve({ captureToolDefinitions: false }).captureToolDefinitions).toBe(false);
  });

  it("stays on when content capture is off", () => {
    expect(resolve({ captureContent: false }).captureToolDefinitions).toBe(true);
  });
});

describe("ToolCatalog", () => {
  it("keeps the first names up to its limit", () => {
    const catalog = new ToolCatalog(2);
    catalog.update([{ name: "a" }, { name: "b" }, { name: "c" }]);
    catalog.update([{ name: "a", description: "now longer" }, { name: "d" }]);
    const snapshot = catalog.snapshot();
    expect([...snapshot.keys()].sort()).toEqual(["a", "b"]);
    expect(snapshot.get("a")?.description).toBe("now longer".length);
  });
});

describe("tool-size gauges", () => {
  it("give one point for each tool when two cores share a meter", async () => {
    const { provider, gauge } = meter();
    const first = new ServerCore(PLAIN, undefined, { meterProvider: provider });
    const second = new ServerCore(PLAIN, undefined, { meterProvider: provider });
    list(first, [{ name: "search", description: "short" }]);
    list(second, [{ name: "search", description: "a longer text" }, { name: "x" }]);
    expect(await gauge(semconv.METRIC_SERVER_TOOL_DESCRIPTION_SIZE)).toEqual([
      ["search", "a longer text".length],
      ["x", 0],
    ]);
    await provider.shutdown();
  });

  it("report at every collection without a new listing", async () => {
    const { provider, gauge } = meter();
    const core = new ServerCore(PLAIN, undefined, { meterProvider: provider });
    list(core, [{ name: "search", inputSchema: { type: "object" } }]);
    const expected = [["search", '{"type":"object"}'.length]];
    expect(await gauge(semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE)).toEqual(expected);
    expect(await gauge(semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE)).toEqual(expected);
    await provider.shutdown();
  });

  it("give no point before the first listing", async () => {
    const { provider, gauge } = meter();
    new ServerCore(PLAIN, undefined, { meterProvider: provider });
    expect(await gauge(semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE)).toEqual([]);
    await provider.shutdown();
  });
});
