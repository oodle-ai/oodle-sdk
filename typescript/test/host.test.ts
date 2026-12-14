// SPDX-License-Identifier: Apache-2.0
// The surface a host uses when it runs tools behind a wrapper of its own:
// `recordFeedback`, `setIntent`, `ToolRun.setError` and the `semconv` export.

import { type Attributes, context, SpanStatusCode } from "@opentelemetry/api";
import { AsyncLocalStorageContextManager } from "@opentelemetry/context-async-hooks";
import { resourceFromAttributes } from "@opentelemetry/resources";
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
  type FeedbackConfig,
  type FeedbackReport,
  type FeedbackResult,
  InboundMessage,
  ServerCore,
  ServerRegistry,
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
const FEATURE = {
  summary: "a host filter",
  goal: "list pods of one host",
  proposal: "add a host argument",
};

interface HarnessOptions {
  feedback?: FeedbackConfig;
  attributes?: Record<string, unknown>;
  attributesProvider?: AttributesProvider;
  metricAttributes?: string[];
  maxContentChars?: number;
  tools?: string[];
}

class Harness {
  readonly exporter = new InMemorySpanExporter();
  readonly reader = new InMemoryMetricReader();
  readonly reports: FeedbackReport[] = [];
  readonly core: ServerCore;

  constructor({ tools, feedback, ...options }: HarnessOptions = {}) {
    const tracerProvider = new TracerProvider({
      spanProcessors: [new SimpleSpanProcessor({ exporter: this.exporter })],
    });
    this.core = new ServerCore(
      { feedback: { ...feedback, onFeedback: (r) => this.reports.push(r) }, ...options },
      tools === undefined ? undefined : new ServerRegistry({ tools }),
      {
        tracerProvider,
        meterProvider: new MeterProvider({
          readers: [this.reader],
          resource: resourceFromAttributes({ "service.instance.id": "host-test" }),
        }),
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
    if (report === undefined || this.reports.length !== 1) {
      throw new Error(`expected one report, got ${this.reports.length}`);
    }
    return report;
  }

  /** Run the body inside the wrapper tool's request. */
  inRequest<T>(body: () => T): { inbound: InboundMessage; value: T } {
    const inbound = this.core.receive(REQUEST, new TransportInfo({ kind: "stdio" }));
    try {
      const value = context.with(inbound.context, body);
      return { inbound, value };
    } finally {
      inbound.complete({ jsonrpc: "2.0", id: 7, result: { content: [] } });
    }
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

function replyBody(result: FeedbackResult): Record<string, string> {
  const [item] = result.content;
  return JSON.parse(item?.text ?? "{}") as Record<string, string>;
}

test("recordFeedback gives the reply of a direct call", () => {
  const h = new Harness();
  const { value } = h.inRequest(() => h.core.recordFeedback("report_bug", REPORT));
  const body = replyBody(value);
  expect(Object.keys(body).sort()).toEqual(["message", "report_id"]);
  expect(h.report().id).toBe(body.report_id);
});

test("recordFeedback inside a request names its client", () => {
  const h = new Harness();
  h.inRequest(() => h.core.recordFeedback("report_bug", REPORT));
  expect(h.report().client).toBe("agent");
  expect(h.span("execute_tool report_bug").attributes[semconv.MCP_CLIENT_NAME]).toBe(
    "agent",
  );
});

test("an explicit client wins inside a request", () => {
  const h = new Harness();
  h.inRequest(() => h.core.recordFeedback("report_bug", REPORT, { client: "batch" }));
  expect(h.report().client).toBe("batch");
});

test("recordFeedback inside a request joins its trace", () => {
  const h = new Harness();
  h.inRequest(() => h.core.recordFeedback("report_bug", REPORT));
  const request = h.span("tools/call call_tool");
  const helper = h.span("execute_tool report_bug");
  expect(h.report().traceId).toBe(request.spanContext().traceId);
  expect(helper.parentSpanContext?.spanId).toBe(request.spanContext().spanId);
});

test("recordFeedback inside a request takes its domain attributes", async () => {
  const h = new Harness({
    attributes: { "example.region": "eu" },
    metricAttributes: ["example.region"],
  });
  h.inRequest(() => h.core.recordFeedback("report_bug", REPORT));
  expect(h.report().attributes).toEqual({ "example.region": "eu" });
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

test("the feedback helper span carries the report and the reply", () => {
  const h = new Harness();
  const { value } = h.inRequest(() => h.core.recordFeedback("report_bug", REPORT));
  const attrs = h.span("execute_tool report_bug").attributes;
  expect(attrs[semconv.GEN_AI_FEEDBACK_TOOL_NAME]).toBe("add");
  expect(JSON.parse(attrs[semconv.GEN_AI_TOOL_CALL_RESULT] as string)).toEqual(value);
});

test("recordFeedback outside a request names the client it is given", () => {
  const h = new Harness();
  const result = h.core.recordFeedback("request_feature", FEATURE, { client: "batch" });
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
  expect(h.span("execute_tool report_bug").attributes["example.tenant"]).toBe("acme");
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

test.each(["placeholder", "noop", "tbd", "ECONNREFUSED"])(
  "a one-word actual with no tool is empty: %s",
  (actual) => {
    const h = new Harness();
    h.core.recordFeedback("report_bug", {
      tool_name: "none",
      summary: "nothing",
      goal: "g",
      actual,
    });
    expect(h.report().category).toBe("empty");
  },
);

test("not applicable is none-like", () => {
  const h = new Harness();
  h.core.recordFeedback("report_bug", {
    tool_name: "none",
    summary: "s",
    goal: "g",
    actual: "Not applicable",
  });
  expect(h.report().category).toBe("empty");
});

test("a sentence in actual with no tool is a real report", () => {
  const h = new Harness();
  h.core.recordFeedback("report_bug", {
    tool_name: "none",
    summary: "no tool lists hosts",
    goal: "g",
    actual: "no tool could list the hosts",
  });
  expect(h.report().category).toBe("error");
});

test("a one-word actual with a named tool is a real report", () => {
  const h = new Harness({ tools: ["add"] });
  h.core.recordFeedback("report_bug", { ...REPORT, actual: "timeout" });
  expect(h.report().category).toBe("error");
  expect(h.report().toolName).toBe("add");
});

test("an empty bug report gets the empty reply", () => {
  const h = new Harness();
  const result = h.core.recordFeedback("report_bug", {
    tool_name: "none",
    summary: "nothing",
    goal: "g",
  });
  const message = replyBody(result).message ?? "";
  expect(message.startsWith("This report names no tool and no problem")).toBe(true);
  expect(message).toContain("Call report_bug only when a tool failed you");
});

test("the empty reply is configurable and fills the tool slot", () => {
  const h = new Harness({
    feedback: {
      reportBug: "file_bug",
      emptyReportMessage: "No problem here; {tool} is for failures.",
    },
  });
  const empty = h.core.recordFeedback("file_bug", {
    tool_name: "none",
    summary: "nothing",
    goal: "g",
  });
  const real = h.core.recordFeedback("file_bug", REPORT);
  expect(replyBody(empty).message).toBe("No problem here; file_bug is for failures.");
  expect(replyBody(real).message?.startsWith("Thank you.")).toBe(true);
});

test("an agent cannot set the empty category on a real problem", () => {
  const h = new Harness();
  h.core.recordFeedback("report_bug", { ...REPORT, category: "empty" });
  expect(h.report().category).toBe("other");
  expect(h.report().toolName).toBe("add");
});

test("an unregistered none-like tool name means no tool", () => {
  const h = new Harness({ tools: ["add"] });
  h.core.recordFeedback("report_bug", {
    ...REPORT,
    tool_name: "n/a",
    actual: "the sum was wrong",
  });
  expect(h.report().toolName).toBe("");
  expect(h.report().category).toBe("error");
});

test("a registered tool named like none keeps its name", () => {
  const h = new Harness({ tools: ["na"] });
  h.core.recordFeedback("report_bug", { ...REPORT, tool_name: "na" });
  expect(h.report().toolName).toBe("na");
  expect(h.report().category).toBe("error");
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
  const { inbound } = h.inRequest(() => {
    expect(h.core.setIntent("sum the invoice lines")).toBe(true);
    h.core.toolSpan("add", { a: 1 }, () => undefined);
    return InboundMessage.current();
  });
  expect(inbound).toBeDefined();
  for (const name of ["tools/call call_tool", "execute_tool add"]) {
    expect(h.span(name).attributes[semconv.GEN_AI_TOOL_CALL_INTENT], name).toBe(
      "sum the invoice lines",
    );
  }
});

test("setIntent is cut to the content limit", () => {
  const h = new Harness({ maxContentChars: 10 });
  h.inRequest(() => {
    h.core.setIntent("x".repeat(25));
    h.core.toolSpan("add", { a: 1 }, () => undefined);
  });
  for (const name of ["tools/call call_tool", "execute_tool add"]) {
    expect(h.span(name).attributes[semconv.GEN_AI_TOOL_CALL_INTENT], name).toBe(
      "x".repeat(10),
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
  expect(semconv.TOOL_ERROR).toBe("_OTHER");
  expect(semconv.METHOD_CANCELLED).toBe("notifications/cancelled");
  expect(semconv.PROPOSED.has(semconv.EVENT_GEN_AI_FEEDBACK)).toBe(true);
  expect(semconv.PROPOSED_SIGNALS.has(semconv.EVENT_GEN_AI_FEEDBACK)).toBe(true);
});
