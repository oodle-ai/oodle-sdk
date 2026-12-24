// SPDX-License-Identifier: Apache-2.0
/**
 * The golden-fixture harness: `spec/fixtures/README.md` as code.
 *
 * It builds the providers, drives the core with each exchange item, and
 * matches spans, metrics, log records and hook calls structurally.
 */

import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  type Context,
  context,
  INVALID_SPAN_CONTEXT,
  propagation,
  ROOT_CONTEXT,
  type Span,
  SpanKind,
  SpanStatusCode,
  trace,
} from "@opentelemetry/api";
import {
  CompositePropagator,
  W3CBaggagePropagator,
  W3CTraceContextPropagator,
} from "@opentelemetry/core";
import { resourceFromAttributes } from "@opentelemetry/resources";
import { DataPointType, MeterProvider, MetricReader } from "@opentelemetry/sdk-metrics";
import {
  AlwaysOnSampler,
  InMemorySpanExporter,
  ParentBasedSampler,
  type ReadableSpan,
  SimpleSpanProcessor,
  type SpanProcessor,
  TracerProvider,
} from "@opentelemetry/sdk-trace";
import { type LogRecord, setLogSink } from "../src/core/logging.js";
import {
  type AttributesProvider,
  ClientCore,
  type FeedbackConfig,
  type FeedbackReport,
  HttpInfo,
  type IntentConfig,
  type McpConfig,
  type ProviderRequest,
  ServerCore,
  ServerRegistry,
  SessionState,
  TransportInfo,
  type TransportKind,
} from "../src/mcp/index.js";

export const SPEC_DIR = fileURLToPath(new URL("../../spec/", import.meta.url));
export const FIXTURE_DIR = join(SPEC_DIR, "fixtures");

type Json = Record<string, unknown>;

export function fixturePaths(): string[] {
  return readdirSync(FIXTURE_DIR)
    .filter((name) => name.endsWith(".json") && name !== "fixture.schema.json")
    .sort()
    .map((name) => join(FIXTURE_DIR, name));
}

export function readFixture(path: string): Json {
  return JSON.parse(readFileSync(path, "utf8")) as Json;
}

export class MismatchError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "MismatchError";
  }
}

function isPlainObject(value: unknown): value is Json {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function show(value: unknown): string {
  return JSON.stringify(value) ?? String(value);
}

// --- structural matching -----------------------------------------------------

export function match(
  expected: unknown,
  actual: unknown,
  path: string,
  spans: Map<string, ReadableSpan>,
): void {
  if (isPlainObject(expected)) {
    const keys = Object.keys(expected);
    if (keys.length === 1 && keys[0]?.startsWith("$")) {
      matchSpecial(expected, actual, path, spans);
      return;
    }
    if (!isPlainObject(actual)) {
      throw new MismatchError(`${path}: expected an object, got ${show(actual)}`);
    }
    for (const [key, value] of Object.entries(expected)) {
      if (
        isPlainObject(value) &&
        Object.keys(value).length === 1 &&
        value.$absent === true
      ) {
        if (key in actual) {
          throw new MismatchError(
            `${path}.${key}: must be absent, got ${show(actual[key])}`,
          );
        }
        continue;
      }
      if (!(key in actual)) {
        throw new MismatchError(
          `${path}.${key}: missing (have ${show(Object.keys(actual).sort())})`,
        );
      }
      match(value, actual[key], `${path}.${key}`, spans);
    }
    return;
  }
  if (Array.isArray(expected)) {
    if (!Array.isArray(actual)) {
      throw new MismatchError(`${path}: expected a list, got ${show(actual)}`);
    }
    if (expected.length !== actual.length) {
      throw new MismatchError(
        `${path}: expected ${expected.length} items, got ${actual.length}: ${show(actual)}`,
      );
    }
    for (const [i, item] of expected.entries()) {
      match(item, actual[i], `${path}[${i}]`, spans);
    }
    return;
  }
  const want = expected === undefined ? null : expected;
  const got = actual === undefined ? null : actual;
  if (want !== got) {
    throw new MismatchError(`${path}: expected ${show(want)}, got ${show(got)}`);
  }
}

function matchSpecial(
  expected: Json,
  actual: unknown,
  path: string,
  spans: Map<string, ReadableSpan>,
): void {
  const [[op, arg]] = Object.entries(expected) as [[string, unknown]];
  switch (op) {
    case "$any":
      return;
    case "$absent":
      throw new MismatchError(`${path}: must be absent`);
    case "$regex":
      if (typeof actual !== "string" || !new RegExp(arg as string).test(actual)) {
        throw new MismatchError(
          `${path}: ${show(actual)} does not match /${String(arg)}/`,
        );
      }
      return;
    case "$startsWith":
      if (typeof actual !== "string" || !actual.startsWith(arg as string)) {
        throw new MismatchError(
          `${path}: ${show(actual)} does not start with ${show(arg)}`,
        );
      }
      return;
    case "$contains":
      if (typeof actual !== "string" || !actual.includes(arg as string)) {
        throw new MismatchError(`${path}: ${show(actual)} does not contain ${show(arg)}`);
      }
      return;
    case "$json":
      if (typeof actual !== "string") {
        throw new MismatchError(`${path}: expected a JSON string, got ${show(actual)}`);
      }
      match(arg, JSON.parse(actual), `${path}<json>`, spans);
      return;
    case "$length":
      if (typeof actual !== "string" || Array.from(actual).length !== arg) {
        throw new MismatchError(
          `${path}: expected ${String(arg)} chars, got ${show(actual)}`,
        );
      }
      return;
    case "$traceparentOf": {
      const span = spans.get(arg as string);
      if (span === undefined) {
        throw new MismatchError(`${path}: no expected span named ${show(arg)}`);
      }
      const sc = span.spanContext();
      const want = `00-${sc.traceId}-${sc.spanId}-${sc.traceFlags.toString(16).padStart(2, "0")}`;
      if (actual !== want) {
        throw new MismatchError(
          `${path}: expected traceparent ${want}, got ${show(actual)}`,
        );
      }
      return;
    }
    default:
      throw new MismatchError(`${path}: unknown matcher ${op}`);
  }
}

// --- building the core from the fixture -------------------------------------

export function errorNamed(name: string, message: string): Error {
  const error = new Error(message);
  error.name = name;
  return error;
}

function providerFrom(spec: Json): (request: ProviderRequest) => unknown {
  return (request) => {
    if ("$raise" in spec) {
      throw errorNamed(spec.$raise as string, "provider failed on purpose");
    }
    if ("$return" in spec) {
      return spec.$return;
    }
    const out: Json = {};
    for (const [key, value] of Object.entries(spec)) {
      if (isPlainObject(value) && "$header" in value) {
        out[key] = request.headers[(value.$header as string).toLowerCase()];
      } else if (isPlainObject(value) && "$meta" in value) {
        out[key] = request.meta[value.$meta as string];
      } else if (isPlainObject(value) && "$tool_name" in value) {
        out[key] = request.toolName;
      } else {
        out[key] = value;
      }
    }
    return out;
  };
}

function configOf(fixture: Json, hook: (report: FeedbackReport) => void): McpConfig {
  const raw = (fixture.config ?? {}) as Json;
  const intentRaw = raw.intent ?? true;
  let intent: IntentConfig | boolean;
  if (typeof intentRaw === "boolean") {
    intent = intentRaw;
  } else {
    const spec = intentRaw as Json;
    intent = {
      property: (spec.property as string | undefined) ?? "intent",
      description: spec.description as string | undefined,
      excludeTools: (spec.exclude_tools as string[] | undefined) ?? [],
      recoverFromJsonArgs: (spec.recover_from_json_args as string[] | undefined) ?? [],
    };
  }
  const feedbackRaw = raw.feedback ?? true;
  let feedback: FeedbackConfig;
  if (typeof feedbackRaw === "boolean") {
    feedback = { enabled: feedbackRaw, onFeedback: hook };
  } else {
    const spec = feedbackRaw as Json;
    const tool = (key: string, fallback: string): string | null => {
      const value = key in spec ? spec[key] : true;
      if (value === false) {
        return null;
      }
      return value === true ? fallback : String(value);
    };
    feedback = {
      reportBug: tool("report_bug", "report_bug"),
      requestFeature: tool("request_feature", "request_feature"),
      bugHint: (spec.bug_hint as boolean | undefined) ?? true,
      team: spec.team as string | undefined,
      emptyReportMessage: spec.empty_report_message as string | undefined,
      logReports: (spec.log_reports as boolean | undefined) ?? true,
      onFeedback: hook,
    };
  }
  const provider = raw.attributes_provider as Json | undefined;
  return {
    captureContent: raw.capture_content as boolean | undefined,
    captureToolDefinitions: raw.capture_tool_definitions as boolean | undefined,
    maxContentChars: raw.max_content_chars as number | undefined,
    redactKeys: (raw.redact_keys as string[] | undefined) ?? [],
    keepKeys: (raw.keep_keys as string[] | undefined) ?? [],
    traceNotifications: (raw.trace_notifications as boolean | undefined) ?? false,
    augmentInstructions: (raw.augment_instructions as boolean | undefined) ?? true,
    intent,
    feedback,
    attributes: (raw.attributes as Json | undefined) ?? {},
    // The fixtures also give providers that return no mapping, on purpose.
    attributesProvider:
      provider !== undefined ? (providerFrom(provider) as AttributesProvider) : undefined,
    baggageAttributes: (raw.baggage_attributes as string[] | undefined) ?? [],
    metricAttributes: (raw.metric_attributes as string[] | undefined) ?? [],
  };
}

interface ItemHttp {
  headers: Record<string, string>;
  httpVersion: string | undefined;
  url: string | undefined;
  peerAddress: string | undefined;
}

/** The HTTP facts of one exchange item: the fixture's, with the item's on top. */
function itemHttp(fixture: Json, item: Json): ItemHttp | undefined {
  const base = (fixture.transport as Json).http as Json | undefined;
  if (base === undefined) {
    return undefined;
  }
  const over = (item.http ?? {}) as Json;
  const headers: Record<string, string> = {};
  for (const [k, v] of Object.entries((base.headers ?? {}) as Record<string, string>)) {
    headers[k.toLowerCase()] = v;
  }
  for (const [k, v] of Object.entries((over.headers ?? {}) as Record<string, string>)) {
    headers[k.toLowerCase()] = v;
  }
  return {
    headers,
    httpVersion: base.http_version as string | undefined,
    url: base.url as string | undefined,
    peerAddress: (over.peer_address ?? base.peer_address) as string | undefined,
  };
}

function transportOf(fixture: Json, item: Json, session: SessionState): TransportInfo {
  const raw = fixture.transport as Json;
  const http = itemHttp(fixture, item);
  // A fixture marks a stateful session with a session id; the hooks derive
  // `sessionTask` from the same fact (spec/fixtures/README.md).
  return new TransportInfo({
    kind: raw.kind as TransportKind,
    http: http !== undefined ? new HttpInfo(http) : undefined,
    session,
    sessionTask: http !== undefined && session.sessionId !== undefined,
  });
}

function ambientOf(fixture: Json): Context {
  const raw = fixture.ambient as Record<string, string> | undefined;
  if (raw === undefined || Object.keys(raw).length === 0) {
    return ROOT_CONTEXT;
  }
  return propagation.extract(ROOT_CONTEXT, { ...raw });
}

class InMemoryMetricReader extends MetricReader {
  protected async onForceFlush(): Promise<void> {}
  protected async onShutdown(): Promise<void> {}
}

/** Records the order in which spans start, so the harness can sort by it. */
class StartOrder implements SpanProcessor {
  readonly order = new Map<string, number>();

  onStart(span: Span): void {
    this.order.set(span.spanContext().spanId, this.order.size);
  }

  onEnd(): void {}

  async forceFlush(): Promise<void> {}

  async shutdown(): Promise<void> {}
}

/** Attributes, count or value, and the histogram sum (undefined for a counter). */
export type MetricPoint = [Record<string, unknown>, number, number | undefined];

export interface Run {
  spans: ReadableSpan[];
  byName: Map<string, ReadableSpan>;
  metrics: Map<string, MetricPoint[]>;
  logs: LogRecord[];
  hookCalls: Json[];
  handlerRequests: unknown[];
  handlerContext: unknown[];
  sentRequests: unknown[];
  replies: unknown[];
  // Span id -> the request that opened it, for the invariants every
  // request span must satisfy without a line in the fixture.
  requestOf: Map<string, Json>;
}

export async function runFixture(fixture: Json): Promise<Run> {
  const exporter = new InMemorySpanExporter();
  const starts = new StartOrder();
  const tracerProvider = new TracerProvider({
    sampler: new ParentBasedSampler({ root: new AlwaysOnSampler() }),
    spanProcessors: [starts, new SimpleSpanProcessor({ exporter })],
  });
  const reader = new InMemoryMetricReader();
  // The resource names the process, as a deployed SDK's resource should,
  // so the fixture points carry no service.instance.id.
  const meterProvider = new MeterProvider({
    readers: [reader],
    resource: resourceFromAttributes({ "service.instance.id": "fixture" }),
  });
  propagation.setGlobalPropagator(
    new CompositePropagator({
      propagators: [new W3CTraceContextPropagator(), new W3CBaggagePropagator()],
    }),
  );

  const logs: LogRecord[] = [];
  setLogSink((record) => logs.push(record));
  const hookCalls: Json[] = [];
  const hook = (report: FeedbackReport): void => {
    hookCalls.push(report.fields());
  };

  const run: Run = {
    spans: [],
    byName: new Map(),
    metrics: new Map(),
    logs,
    hookCalls,
    handlerRequests: [],
    handlerContext: [],
    sentRequests: [],
    replies: [],
    requestOf: new Map(),
  };
  try {
    const config = configOf(fixture, hook);
    const serverRaw = (fixture.server ?? {}) as Json;
    const registry = new ServerRegistry({
      tools: ((serverRaw.tools ?? []) as Json[]).map((t) => t.name as string),
      prompts: ((serverRaw.prompts ?? []) as Json[]).map((p) => p.name as string),
      instructions: serverRaw.instructions as string | undefined,
    });
    const http = (fixture.transport as Json).http as Json | undefined;
    const session = new SessionState({
      sessionId: http?.session_id as string | undefined,
    });
    const options = { tracerProvider, meterProvider };
    const exchange = fixture.exchange as Json[];

    await context.with(ambientOf(fixture), async () => {
      if (fixture.side === "server") {
        const core = new ServerCore(config, registry, options);
        for (const item of exchange) {
          const request = item.request as Json;
          const inbound = core.receive(request, transportOf(fixture, item, session));
          run.requestOf.set(inbound.span.spanContext().spanId, request);
          context.with(inbound.context, () => {
            run.handlerRequests.push(inbound.dispatch ?? null);
            if (inbound.dispatch !== undefined) {
              const current =
                trace.getSpan(context.active()) ??
                trace.wrapSpanContext(INVALID_SPAN_CONTEXT);
              const baggage = Object.fromEntries(
                (propagation.getActiveBaggage()?.getAllEntries() ?? []).map(([k, e]) => [
                  k,
                  e.value,
                ]),
              );
              run.handlerContext.push({
                baggage,
                current_span: (current as { name?: string }).name ?? null,
                trace_id: current.spanContext().traceId,
              });
            } else {
              run.handlerContext.push(null);
            }
            run.replies.push(
              inbound.complete(item.reply as Json | null | undefined) ?? null,
            );
          });
        }
      } else {
        const client = new ClientCore(config, options);
        for (const item of exchange) {
          const request = item.request as Json;
          const outbound = client.send(request, transportOf(fixture, item, session));
          run.requestOf.set(outbound.span.spanContext().spanId, request);
          context.with(outbound.context, () => {
            run.sentRequests.push(outbound.wire);
            const reply = item.reply as Json | null | undefined;
            if (isPlainObject(reply) && "http_status" in reply) {
              outbound.failHttp(Number(reply.http_status));
              run.replies.push(null);
            } else if (isPlainObject(reply) && "transport_error" in reply) {
              const err = reply.transport_error as Json;
              outbound.fail(
                errorNamed(err.type as string, (err.message as string) ?? ""),
              );
              run.replies.push(null);
            } else {
              run.replies.push(outbound.complete(reply) ?? null);
            }
          });
        }
      }
    });
  } finally {
    setLogSink(undefined);
  }

  run.spans = [...exporter.getFinishedSpans()].sort(
    (a, b) =>
      (starts.order.get(a.spanContext().spanId) ?? 0) -
      (starts.order.get(b.spanContext().spanId) ?? 0),
  );
  run.byName = new Map(run.spans.map((s) => [s.name, s]));
  run.metrics = await collectMetrics(reader);
  return run;
}

async function collectMetrics(reader: MetricReader): Promise<Map<string, MetricPoint[]>> {
  const out = new Map<string, MetricPoint[]>();
  const { resourceMetrics } = await reader.collect();
  for (const scope of resourceMetrics.scopeMetrics) {
    for (const metric of scope.metrics) {
      const points = out.get(metric.descriptor.name) ?? [];
      for (const point of metric.dataPoints) {
        const histogram =
          metric.dataPointType === DataPointType.HISTOGRAM
            ? (point.value as { count: number; sum?: number })
            : undefined;
        const value = histogram ? histogram.count : (point.value as number);
        points.push([{ ...point.attributes }, value, histogram?.sum]);
      }
      out.set(metric.descriptor.name, points);
    }
  }
  return out;
}

// --- checking the expectations ---------------------------------------------------

export function check(fixture: Json, run: Run): void {
  const expect = fixture.expect as Json;
  const spans = run.byName;
  const lists: Array<[string, unknown[]]> = [
    ["handler_requests", run.handlerRequests],
    ["sent_requests", run.sentRequests],
    ["replies", run.replies],
    ["handler_context", run.handlerContext],
  ];
  for (const [key, actual] of lists) {
    if (key in expect) {
      match(expect[key], actual, key, spans);
    }
  }
  checkSpans(fixture, expect.spans as Json[], run);
  checkInvariants(fixture, run);
  checkMetrics(expect.metrics as Json[], run.metrics);
  checkAbsentMetrics((expect.absent_metrics as string[] | undefined) ?? [], run.metrics);
  if ("log" in expect) {
    checkLogs(expect.log as Json[], run.logs);
  }
  if ("feedback_hook" in expect) {
    match(expect.feedback_hook, run.hookCalls, "feedback_hook", spans);
  }
}

/** The span ids of the three contexts a fixture can name. */
class ContextIds {
  constructor(
    readonly ambient: string | undefined,
    readonly meta: Set<string>,
    readonly http: Set<string>,
  ) {}

  accepts(kind: string, spanId: string): boolean {
    if (kind === "ambient") {
      return spanId === this.ambient;
    }
    if (kind === "meta") {
      return this.meta.has(spanId);
    }
    return this.http.has(spanId);
  }
}

function traceparentSpanId(value: unknown): string | undefined {
  if (typeof value !== "string") {
    return undefined;
  }
  const parts = value.split("-");
  const spanId = parts[2];
  if (
    parts.length === 4 &&
    spanId !== undefined &&
    spanId.length === 16 &&
    spanId !== "0".repeat(16)
  ) {
    return spanId.toLowerCase();
  }
  return undefined;
}

function contextIds(fixture: Json): ContextIds {
  const ambient = (fixture.ambient ?? {}) as Json;
  const ids = new ContextIds(
    traceparentSpanId(ambient.traceparent),
    new Set(),
    new Set(),
  );
  for (const item of fixture.exchange as Json[]) {
    const request = item.request as Json;
    const params = (request.params ?? {}) as Json;
    const meta = (params._meta ?? {}) as Json;
    const metaId = traceparentSpanId(meta.traceparent);
    if (metaId !== undefined) {
      ids.meta.add(metaId);
    }
    const httpId = traceparentSpanId(itemHttp(fixture, item)?.headers.traceparent);
    if (httpId !== undefined) {
      ids.http.add(httpId);
    }
  }
  return ids;
}

/** What every request span records, so fixtures do not repeat it. */
function checkInvariants(fixture: Json, run: Run): void {
  const kind = (fixture.transport as Json).kind;
  const transport = kind === "streamable_http" ? "tcp" : "pipe";
  for (const span of run.spans) {
    if (span.kind !== SpanKind.SERVER && span.kind !== SpanKind.CLIENT) {
      continue;
    }
    const request = run.requestOf.get(span.spanContext().spanId);
    if (request === undefined) {
      throw new MismatchError(`span ${show(span.name)} belongs to no request`);
    }
    const attributes = span.attributes;
    const want: Json = {
      "mcp.method.name": request.method,
      "network.transport": transport,
    };
    if (request.id !== undefined && request.id !== null) {
      want["jsonrpc.request.id"] = String(request.id);
    } else if ("jsonrpc.request.id" in attributes) {
      throw new MismatchError(
        `span ${show(span.name)}: jsonrpc.request.id on a request without an id`,
      );
    }
    for (const [key, value] of Object.entries(want)) {
      if (attributes[key] !== value) {
        throw new MismatchError(
          `span ${show(span.name)}: invariant ${key} expected ${show(value)}, got ${show(attributes[key])}`,
        );
      }
    }
  }
}

const STATUS_NAMES: Record<number, string> = {
  [SpanStatusCode.UNSET]: "UNSET",
  [SpanStatusCode.OK]: "OK",
  [SpanStatusCode.ERROR]: "ERROR",
};

function checkSpans(fixture: Json, expected: Json[], run: Run): void {
  if (expected.length !== run.spans.length) {
    throw new MismatchError(
      `spans: expected ${expected.length}, got ${run.spans.length}: ${show(run.spans.map((s) => s.name))}`,
    );
  }
  const ids = contextIds(fixture);
  expected.forEach((want, i) => {
    const span = run.spans[i] as ReadableSpan;
    const path = `spans[${i}]`;
    if (span.name !== want.name) {
      throw new MismatchError(
        `${path}.name: expected ${show(want.name)}, got ${show(span.name)}`,
      );
    }
    const kindName = SpanKind[span.kind];
    if (kindName !== want.kind) {
      throw new MismatchError(
        `${path}.kind: expected ${String(want.kind)}, got ${kindName}`,
      );
    }
    const status = want.status as Json;
    const statusName = STATUS_NAMES[span.status.code];
    if (statusName !== status.code) {
      throw new MismatchError(
        `${path}.status: expected ${String(status.code)}, got ${statusName} (${show(span.status.message)})`,
      );
    }
    if ("description" in status) {
      match(
        status.description,
        span.status.message ?? "",
        `${path}.status.description`,
        run.byName,
      );
    }
    if ("parent" in want) {
      checkParent(want.parent, span, run, ids, path);
    }
    if ("trace_id" in want) {
      match(want.trace_id, span.spanContext().traceId, `${path}.trace_id`, run.byName);
    }
    if ("links" in want) {
      const wantLinks = want.links as string[];
      const got = span.links.map((link) => link.context.spanId);
      if (got.length !== wantLinks.length) {
        throw new MismatchError(
          `${path}.links: expected ${show(wantLinks)}, got ${got.length} links`,
        );
      }
      wantLinks.forEach((kind, j) => {
        const spanId = got[j] as string;
        if (!ids.accepts(kind, spanId)) {
          throw new MismatchError(
            `${path}.links: expected the ${kind} span, got ${spanId}`,
          );
        }
      });
    }
    const attributes = { ...span.attributes };
    match(want.attributes, attributes, `${path}.attributes`, run.byName);
    for (const key of (want.absent_attributes ?? []) as string[]) {
      if (key in attributes) {
        throw new MismatchError(
          `${path}.attributes.${key}: must be absent, got ${show(attributes[key])}`,
        );
      }
    }
    if ("events" in want) {
      const events = span.events.map((e) => ({
        name: e.name,
        attributes: { ...(e.attributes ?? {}) },
      }));
      match(want.events, events, `${path}.events`, run.byName);
    }
  });
}

function checkParent(
  want: unknown,
  span: ReadableSpan,
  run: Run,
  ids: ContextIds,
  path: string,
): void {
  const parent = span.parentSpanContext;
  if (want === "none") {
    if (parent !== undefined) {
      throw new MismatchError(`${path}.parent: expected none, got ${parent.spanId}`);
    }
  } else if (typeof want === "string") {
    if (parent === undefined || !ids.accepts(want, parent.spanId)) {
      throw new MismatchError(
        `${path}.parent: expected the ${want} span, got ${show(parent)}`,
      );
    }
  } else {
    // Two spans can share a name; the parent is any one of them.
    const name = (want as Json).span as string;
    const candidates = new Set(
      run.spans.filter((s) => s.name === name).map((s) => s.spanContext().spanId),
    );
    if (parent === undefined || !candidates.has(parent.spanId)) {
      throw new MismatchError(
        `${path}.parent: expected span ${show(name)}, got ${show(parent)}`,
      );
    }
  }
}

function sameAttributes(a: Record<string, unknown>, b: Record<string, unknown>): boolean {
  const keysA = Object.keys(a).sort();
  const keysB = Object.keys(b).sort();
  if (keysA.length !== keysB.length || keysA.some((k, i) => k !== keysB[i])) {
    return false;
  }
  return keysA.every((k) => JSON.stringify(a[k]) === JSON.stringify(b[k]));
}

function checkMetrics(expected: Json[], actual: Map<string, MetricPoint[]>): void {
  const named = new Set(expected.map((e) => e.name as string));
  for (const name of named) {
    const points = actual.get(name) ?? [];
    const wanted = expected.filter((e) => e.name === name);
    if (points.length !== wanted.length) {
      throw new MismatchError(
        `metrics.${name}: expected ${wanted.length} points, got ${points.length}: ${show(points)}`,
      );
    }
  }
  expected.forEach((want, i) => {
    const points = actual.get(want.name as string) ?? [];
    const valueKey = "count" in want ? "count" : "value";
    const hit = points.filter(
      (p) =>
        sameAttributes(p[0], want.attributes as Json) &&
        p[1] === want[valueKey] &&
        (!("sum" in want) || p[2] === want.sum),
    );
    if (hit.length === 0) {
      const wantedSum = "sum" in want ? ` and sum ${show(want.sum)}` : "";
      throw new MismatchError(
        `metrics[${i}] ${String(want.name)}: no point with attributes ${show(want.attributes)} and ${valueKey} ${show(want[valueKey])}${wantedSum}; have ${show(points)}`,
      );
    }
  });
}

function checkAbsentMetrics(names: string[], actual: Map<string, MetricPoint[]>): void {
  for (const name of names) {
    const points = actual.get(name) ?? [];
    if (points.length > 0) {
      throw new MismatchError(
        `absent_metrics.${name}: expected no point, got ${show(points)}`,
      );
    }
  }
}

function checkLogs(expected: Json[], records: LogRecord[]): void {
  if (expected.length !== records.length) {
    throw new MismatchError(
      `log: expected ${expected.length} records, got ${records.length}: ${show(
        records.map((r) => [r.logger, r.level, r.message.slice(0, 80)]),
      )}`,
    );
  }
  expected.forEach((want, i) => {
    const record = records[i] as LogRecord;
    if (record.logger !== want.logger) {
      throw new MismatchError(
        `log[${i}]: expected logger ${String(want.logger)}, got ${record.logger}`,
      );
    }
    if ("level" in want && record.level !== want.level) {
      throw new MismatchError(
        `log[${i}]: expected level ${String(want.level)}, got ${record.level}`,
      );
    }
    for (const needle of want.contains as string[]) {
      if (!record.message.includes(needle)) {
        throw new MismatchError(
          `log[${i}]: ${show(needle)} not in ${show(record.message)}`,
        );
      }
    }
  });
}
