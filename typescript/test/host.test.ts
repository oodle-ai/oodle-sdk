// SPDX-License-Identifier: Apache-2.0
// The surface a host uses when it runs tools behind a wrapper of its own:
// `recordFeedback`, `setIntent`, `ToolRun.setError` and the `semconv` export.

import { type Attributes, context, SpanStatusCode } from "@opentelemetry/api";
import { AsyncLocalStorageContextManager } from "@opentelemetry/context-async-hooks";
import { MeterProvider, MetricReader } from "@opentelemetry/sdk-metrics";
import {
  InMemorySpanExporter,
  type ReadableSpan,
  SimpleSpanProcessor,
  TracerProvider,
} from "@opentelemetry/sdk-trace";
import { beforeAll, expect, test } from "vitest";
import { semconv } from "../src/index.js";
import {
  type AttributesProvider,
  type FeedbackReport,
  InboundMessage,
  ServerCore,
  TransportInfo,
} from "../src/mcp/index.js";

beforeAll(() => {
  context.setGlobalContextManager(new AsyncLocalStorageContextManager().enable());
});

class InMemoryMetricReader extends MetricReader {
  protected async onForceFlush(): Promise<void> {}
  protected async onShutdown(): Promise<void> {}
}

const REQUEST = {
  jsonrpc: "2.0",
  id: 7,
  method: "tools/call",
  params: {
    name: "call_tool",
    arguments: { tool: "add", args: { a: 1 } },
    _meta: { [semconv.META_CLIENT_INFO]: { name: "agent", version: "2" } },
  },
};
const REPORT = {
  tool_name: "add",
  summary: "wrong sum",
  goal: "add two numbers",
  actual: "3",
  expected: "4",
};

class Harness {
  readonly exporter = new InMemorySpanExporter();
  readonly reader = new InMemoryMetricReader();
  readonly reports: FeedbackReport[] = [];
  readonly core: ServerCore;

  constructor(
    options: {
      attributes?: Record<string, unknown>;
      attributesProvider?: AttributesProvider;
      metricAttributes?: string[];
    } = {},
  ) {
    const tracerProvider = new TracerProvider({
      spanProcessors: [new SimpleSpanProcessor({ exporter: this.exporter })],
    });
    this.core = new ServerCore(
      { feedback: { onFeedback: (r) => this.reports.push(r) }, ...options },
      undefined,
      {
        tracerProvider,
        meterProvider: new MeterProvider({ readers: [this.reader] }),
      },
    );
  }

  span(name: string): ReadableSpan {
    const span = this.exporter.getFinishedSpans().find((s) => s.name === name);
    if (span === undefined) {
      throw new Error(`no span ${name}`);
    }
    return span;
  }

  report(): FeedbackReport {
    const report = this.reports[0];
    if (report === undefined) {
      throw new Error("no report");
    }
    return report;
  }

  async counterPoints(): Promise<Attributes[]> {
    const { resourceMetrics } = await this.reader.collect();
    const out: Attributes[] = [];
    for (const scope of resourceMetrics.scopeMetrics) {
      for (const metric of scope.metrics) {
        if (metric.descriptor.name === semconv.METRIC_GEN_AI_FEEDBACK_REPORTS) {
          for (const point of metric.dataPoints) {
            out.push({ ...point.attributes });
          }
        }
      }
    }
    return out;
  }
}

function replyBody(result: Record<string, unknown>): Record<string, string> {
  const [item] = result.content as { text: string }[];
  return JSON.parse(item?.text ?? "{}") as Record<string, string>;
}

test("recordFeedback inside a request takes the request facts", async () => {
  const h = new Harness({
    attributes: { "example.region": "eu" },
    metricAttributes: ["example.region"],
  });
  const inbound = h.core.receive(REQUEST, new TransportInfo({ kind: "stdio" }));
  const result = context.with(inbound.context, () =>
    h.core.recordFeedback("report_bug", REPORT),
  );
  inbound.complete({ jsonrpc: "2.0", id: 7, result: { content: [] } });

  const body = replyBody(result);
  expect(Object.keys(body).sort()).toEqual(["message", "report_id"]);
  const report = h.report();
  const request = h.span("tools/call call_tool");
  expect(report.id).toBe(body.report_id);
  expect(report.client).toBe("agent");
  expect(report.traceId).toBe(request.spanContext().traceId);
  expect(report.attributes).toEqual({ "example.region": "eu" });
  const helper = h.span("execute_tool report_bug");
  expect(helper.attributes[semconv.GEN_AI_FEEDBACK_TOOL_NAME]).toBe("add");
  expect(helper.attributes[semconv.MCP_CLIENT_NAME]).toBe("agent");
  expect(
    JSON.parse(helper.attributes[semconv.GEN_AI_TOOL_CALL_RESULT] as string),
  ).toEqual(result);
  expect(helper.parentSpanContext?.spanId).toBe(request.spanContext().spanId);
  expect(await h.counterPoints()).toEqual([
    {
      [semconv.GEN_AI_FEEDBACK_TYPE]: "bug",
      [semconv.GEN_AI_FEEDBACK_CATEGORY]: "error",
      [semconv.GEN_AI_FEEDBACK_SEVERITY]: "workaround",
      [semconv.GEN_AI_FEEDBACK_TOOL_NAME]: "add",
      "example.region": "eu",
    },
  ]);
});

test("recordFeedback outside a request names the client it is given", () => {
  const h = new Harness();
  const result = h.core.recordFeedback(
    "request_feature",
    {
      summary: "a host filter",
      goal: "list pods of one host",
      proposal: "add a host argument",
    },
    { client: "batch" },
  );
  expect(result.isError).toBeUndefined();
  expect(h.report().type).toBe("feature_request");
  expect(h.report().client).toBe("batch");
  expect(h.report().traceId).toBe("");
  expect(h.span("execute_tool request_feature").parentSpanContext).toBeUndefined();
});

test("recordFeedback outside a request runs the provider", async () => {
  const seen: (string | undefined)[] = [];
  const h = new Harness({
    attributesProvider: (request) => {
      seen.push(request.toolName);
      return { "example.tenant": "acme" };
    },
    metricAttributes: ["example.tenant"],
  });
  h.core.recordFeedback("report_bug", REPORT, { client: "batch" });
  expect(seen).toEqual(["report_bug"]);
  expect(h.report().attributes).toEqual({ "example.tenant": "acme" });
  expect((await h.counterPoints())[0]?.["example.tenant"]).toBe("acme");
});

test("an empty bug report is accepted, not refused", () => {
  const h = new Harness();
  const result = h.core.recordFeedback("report_bug", {
    tool_name: "none",
    summary: "nothing",
    goal: "g",
  });
  expect(result.isError).toBeUndefined();
  expect(h.report().category).toBe("empty");
  expect(h.report().toolName).toBe("");
  expect(h.report().actual).toBe("");
});

test("recordFeedback refuses a report without its required fields", () => {
  const h = new Harness();
  const result = h.core.recordFeedback("report_bug", { summary: "s" });
  expect(result.isError).toBe(true);
  expect(h.reports).toEqual([]);
  expect(h.exporter.getFinishedSpans()).toEqual([]);
});

test("recordFeedback rejects a tool that is not a feedback tool", () => {
  const h = new Harness();
  expect(() => h.core.recordFeedback("add", REPORT)).toThrow(/not a feedback tool/);
});

test("setIntent reaches the request span and the helper spans", () => {
  const h = new Harness();
  expect(h.core.setIntent("too early")).toBe(false);
  const inbound = h.core.receive(REQUEST, new TransportInfo({ kind: "stdio" }));
  context.with(inbound.context, () => {
    expect(InboundMessage.current()).toBe(inbound);
    expect(h.core.setIntent("sum the invoice lines")).toBe(true);
    h.core.toolSpan("add", { a: 1 }, () => undefined);
  });
  inbound.complete({ jsonrpc: "2.0", id: 7, result: { content: [] } });
  for (const name of ["tools/call call_tool", "execute_tool add"]) {
    expect(h.span(name).attributes[semconv.GEN_AI_TOOL_CALL_INTENT], name).toBe(
      "sum the invoice lines",
    );
  }
});

test("setError marks the helper span failed", () => {
  const h = new Harness();
  h.core.toolSpan("add", { a: 1 }, (run) =>
    run.setError("TypeError", "a is not a number"),
  );
  const span = h.span("execute_tool add");
  expect(span.attributes[semconv.ERROR_TYPE]).toBe("TypeError");
  expect(span.status).toEqual({
    code: SpanStatusCode.ERROR,
    message: "a is not a number",
  });
});

test("the semconv export names the attributes", () => {
  expect(semconv.GEN_AI_TOOL_CALL_INTENT).toBe("gen_ai.tool.call.intent");
  expect(semconv.TOOL_ERROR).toBe("tool_error");
  expect(semconv.PROPOSED.has(semconv.EVENT_GEN_AI_FEEDBACK)).toBe(true);
});
