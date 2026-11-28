// SPDX-License-Identifier: Apache-2.0
// One line of JSON per finished span, in the file named by `E2E_SPANS`.
// The record shape is the one of `spans_sink.py`.

import { appendFileSync } from "node:fs";
import { context, propagation, SpanKind, SpanStatusCode, trace } from "@opentelemetry/api";
import { AsyncLocalStorageContextManager } from "@opentelemetry/context-async-hooks";
import { CompositePropagator, W3CBaggagePropagator, W3CTraceContextPropagator } from "@opentelemetry/core";
import { ExportResultCode } from "@opentelemetry/core";
import { SimpleSpanProcessor, TracerProvider } from "@opentelemetry/sdk-trace";

class JsonLinesExporter {
  constructor(path) {
    this.path = path;
  }

  export(spans, resultCallback) {
    const lines = spans.map((span) => JSON.stringify(record(span)));
    appendFileSync(this.path, `${lines.join("\n")}\n`);
    resultCallback({ code: ExportResultCode.SUCCESS });
  }

  async shutdown() {}
  async forceFlush() {}
}

function record(span) {
  const ctx = span.spanContext();
  return {
    name: span.name,
    kind: SpanKind[span.kind],
    trace_id: ctx.traceId,
    span_id: ctx.spanId,
    parent_span_id: span.parentSpanContext?.spanId ?? null,
    attributes: span.attributes,
    status: SpanStatusCode[span.status.code],
    links: span.links.map((link) => ({ trace_id: link.context.traceId, span_id: link.context.spanId })),
  };
}

/** The tracer provider of this process, writing to `E2E_SPANS`; W3C propagation. */
export function setupTelemetry() {
  context.setGlobalContextManager(new AsyncLocalStorageContextManager().enable());
  propagation.setGlobalPropagator(
    new CompositePropagator({ propagators: [new W3CTraceContextPropagator(), new W3CBaggagePropagator()] }),
  );
  const provider = new TracerProvider({
    spanProcessors: [new SimpleSpanProcessor({ exporter: new JsonLinesExporter(process.env.E2E_SPANS) })],
  });
  trace.setGlobalTracerProvider(provider);
  return provider;
}
