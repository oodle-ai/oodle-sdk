// SPDX-License-Identifier: Apache-2.0
// In-memory telemetry for the live tests: one tracer and meter provider pair
// whose spans and points a test can read back.

import { SpanKind } from "@opentelemetry/api";
import { DataPointType, MeterProvider, MetricReader } from "@opentelemetry/sdk-metrics";
import {
  InMemorySpanExporter,
  type ReadableSpan,
  SimpleSpanProcessor,
  TracerProvider,
} from "@opentelemetry/sdk-trace";

export type { LogRecord } from "../../src/core/logging.js";

class InMemoryMetricReader extends MetricReader {
  protected async onForceFlush(): Promise<void> {}
  protected async onShutdown(): Promise<void> {}
}

export type MetricPoint = [Record<string, unknown>, number];

export class Telemetry {
  readonly exporter = new InMemorySpanExporter();
  readonly reader = new InMemoryMetricReader();
  readonly tracerProvider: TracerProvider;
  readonly meterProvider: MeterProvider;

  constructor() {
    this.tracerProvider = new TracerProvider({
      spanProcessors: [new SimpleSpanProcessor({ exporter: this.exporter })],
    });
    this.meterProvider = new MeterProvider({ readers: [this.reader] });
  }

  spans(): ReadableSpan[] {
    return [...this.exporter.getFinishedSpans()];
  }

  spansNamed(name: string): ReadableSpan[] {
    return this.spans().filter((s) => s.name === name);
  }

  spanOfKind(name: string, kind: "SERVER" | "CLIENT"): ReadableSpan {
    const wanted = kind === "SERVER" ? SpanKind.SERVER : SpanKind.CLIENT;
    const span = this.spansNamed(name).find((s) => s.kind === wanted);
    if (span === undefined) {
      throw new Error(
        `no ${kind} span named ${name}; have ${JSON.stringify(this.spans().map((s) => s.name))}`,
      );
    }
    return span;
  }

  async metricPoints(name: string): Promise<MetricPoint[]> {
    const out: MetricPoint[] = [];
    const { resourceMetrics } = await this.reader.collect();
    for (const scope of resourceMetrics.scopeMetrics) {
      for (const metric of scope.metrics) {
        if (metric.descriptor.name !== name) {
          continue;
        }
        for (const point of metric.dataPoints) {
          const value =
            metric.dataPointType === DataPointType.HISTOGRAM
              ? (point.value as { count: number }).count
              : (point.value as number);
          out.push([{ ...point.attributes }, value]);
        }
      }
    }
    return out;
  }
}

export function makeTelemetry(): Telemetry {
  return new Telemetry();
}
