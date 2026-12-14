// SPDX-License-Identifier: Apache-2.0

import { hostname } from "node:os";
import { resourceFromAttributes } from "@opentelemetry/resources";
import {
  AggregationTemporality,
  InMemoryMetricExporter,
  MeterProvider,
  PeriodicExportingMetricReader,
} from "@opentelemetry/sdk-metrics";
import { describe, expect, it } from "vitest";
import * as semconv from "../src/core/semconv.js";
import {
  ClientNames,
  hostName,
  Instruments,
  MAX_CLIENT_NAMES,
  processInstanceId,
  resourceAttributes,
} from "../src/mcp/metrics.js";

describe("ClientNames", () => {
  it("keeps the first names and folds the rest into _OTHER", () => {
    const names = new ClientNames(2);
    expect(names.admit("claude-code")).toBe("claude-code");
    expect(names.admit("cursor")).toBe("cursor");
    expect(names.admit("made-up-1")).toBe(semconv.OTHER);
    expect(names.admit("made-up-2")).toBe(semconv.OTHER);
  });

  it("keeps a kept name after the limit", () => {
    const names = new ClientNames(1);
    expect(names.admit("claude-code")).toBe("claude-code");
    expect(names.admit("cursor")).toBe(semconv.OTHER);
    expect(names.admit("claude-code")).toBe("claude-code");
  });

  it("keeps twenty names by default", () => {
    const names = new ClientNames();
    const kept = Array.from({ length: MAX_CLIENT_NAMES + 5 }, (_, i) =>
      names.admit(`client-${i}`),
    );
    expect(MAX_CLIENT_NAMES).toBe(20);
    expect(kept.slice(0, 20)).toEqual(
      Array.from({ length: 20 }, (_, i) => `client-${i}`),
    );
    expect(kept.slice(20)).toEqual(Array(5).fill(semconv.OTHER));
  });
});

async function pointsOf(
  attributes: Record<string, string>,
  record: (instruments: Instruments) => void,
): Promise<Record<string, unknown>[]> {
  const exporter = new InMemoryMetricExporter(AggregationTemporality.CUMULATIVE);
  const reader = new PeriodicExportingMetricReader({
    exporter,
    exportIntervalMillis: 60_000,
  });
  const provider = new MeterProvider({
    readers: [reader],
    resource: resourceFromAttributes(attributes),
  });
  record(new Instruments(provider));
  await reader.forceFlush();
  const points = exporter
    .getMetrics()
    .flatMap((rm) => rm.scopeMetrics)
    .flatMap((sm) => sm.metrics)
    .flatMap((m) => m.dataPoints.map((p) => ({ ...p.attributes })));
  await provider.shutdown();
  return points;
}

function recordEverything(instruments: Instruments): void {
  const attrs = { [semconv.MCP_METHOD_NAME]: "tools/call" };
  instruments.serverDuration.record(0.1, attrs);
  instruments.serverRequestSize.record(120, attrs);
  instruments.clientDuration.record(0.1, attrs);
  instruments.serverSession.record(3, {});
  instruments.feedbackReports.add(1, { [semconv.GEN_AI_FEEDBACK_TYPE]: "bug" });
}

describe("process identity", () => {
  it("names the process on every point when the resource does not", async () => {
    const points = await pointsOf({ "service.name": "orders" }, recordEverything);
    expect(points).toHaveLength(5);
    const ids = new Set(points.map((p) => p[semconv.SERVICE_INSTANCE_ID]));
    expect([...ids]).toEqual([`${hostname()}:${process.pid}`]);
  });

  it("names the process after the pod of the resource", async () => {
    const points = await pointsOf({ "k8s.pod.name": "orders-7b6ff59889-x4k2p" }, (i) =>
      i.serverDuration.record(0.1, {}),
    );
    expect(points).toEqual([
      { [semconv.SERVICE_INSTANCE_ID]: `orders-7b6ff59889-x4k2p:${process.pid}` },
    ]);
  });

  it("joins the container name to the pod name", () => {
    expect(hostName({ "k8s.pod.name": "pod-1", "k8s.container.name": "app" })).toBe(
      "pod-1/app",
    );
    expect(hostName({ "k8s.pod.name": "pod-1" })).toBe("pod-1");
    expect(hostName({ "k8s.container.name": "app" })).toBe(hostname());
    expect(hostName(undefined)).toBe(hostname());
    expect(processInstanceId("pod-1")).toBe(`pod-1:${process.pid}`);
  });

  it("adds no id when the resource names the process", async () => {
    const points = await pointsOf(
      { "service.name": "orders", "service.instance.id": "pod-1" },
      recordEverything,
    );
    expect(points.every((p) => !(semconv.SERVICE_INSTANCE_ID in p))).toBe(true);
  });

  it("keeps a value the host chose", async () => {
    const points = await pointsOf({}, (i) =>
      i.serverDuration.record(0.1, { [semconv.SERVICE_INSTANCE_ID]: "host-chosen" }),
    );
    expect(points).toEqual([{ [semconv.SERVICE_INSTANCE_ID]: "host-chosen" }]);
  });

  it("cannot read the resource of a provider of another kind", () => {
    expect(resourceAttributes({})).toBeUndefined();
    expect(resourceAttributes(undefined)).toBeUndefined();
  });
});
