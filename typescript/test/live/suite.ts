// SPDX-License-Identifier: Apache-2.0
/**
 * The SDK on a real MCP library, server and client connected in one process.
 *
 * The fixtures prove the contract on the pure core. These tests prove that
 * the library hooks feed the core: one span per message on each side, the
 * `_meta` link between them (P8), handler spans under the server span (P4),
 * parents kept apart under concurrency (P5), the session metrics, and the
 * zero-code mode. One suite runs for each library generation.
 */

import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import {
  context,
  propagation,
  SpanKind,
  SpanStatusCode,
  type TextMapGetter,
  type TextMapPropagator,
  type TextMapSetter,
  TraceFlags,
  type TracerProvider,
  trace,
} from "@opentelemetry/api";
import {
  CompositePropagator,
  W3CBaggagePropagator,
  W3CTraceContextPropagator,
} from "@opentelemetry/core";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { setLogSink } from "../../src/core/logging.js";
import {
  instrumentMcpClient,
  instrumentMcpServer,
  OodleMcpInstrumentation,
  ServerCore,
  uninstrumentMcp,
} from "../../src/mcp/index.js";
import { type LogRecord, makeTelemetry, type Telemetry } from "./telemetry.js";

const BOTH_KINDS = [SpanKind.SERVER, SpanKind.CLIENT].sort();

// The index signature is what both libraries' result types carry.
export type ToolResult = {
  [key: string]: unknown;
  content: Array<{ type: "text"; text: string }>;
  isError?: boolean;
};

export interface ClientLike {
  connect(transport: unknown): Promise<void>;
  callTool(params: {
    name: string;
    arguments: Record<string, unknown>;
  }): Promise<unknown>;
  listTools(): Promise<unknown>;
  close(): Promise<void>;
}

export type ToolCallParams = { name: string; arguments: Record<string, unknown> };

/** A streamable HTTP server transport driven with web-standard requests. */
export interface WebTransportLike {
  handleRequest(request: Request): Promise<Response>;
}

export interface WebTransportOptions {
  sessionIdGenerator: (() => string) | undefined;
  enableJsonResponse: boolean;
}

/** A streamable HTTP server transport for Node's `http` server. */
export interface NodeTransportLike {
  handleRequest(req: IncomingMessage, res: ServerResponse): Promise<void>;
}

export interface ServerHandle {
  /** The object a user holds: `McpServer`. */
  high: object;
  connect(transport: unknown): Promise<void>;
  close(): Promise<void>;
  /** Resolves once every `wait` call with one of the tags is in its handler. */
  waitUntilInside(...tags: string[]): Promise<void>;
  release(): void;
}

export interface LiveLib {
  name: string;
  makeServer(tracerProvider: TracerProvider): ServerHandle;
  makeClient(): ClientLike;
  pair(): [unknown, unknown];
  webTransport(options: WebTransportOptions): WebTransportLike;
  /** Absent when the library has no Node HTTP transport of its own. */
  nodeTransport?: ((options: WebTransportOptions) => NodeTransportLike) | undefined;
  /** `callTool` with request options; the position of the options differs per library. */
  callToolWith(
    client: ClientLike,
    params: ToolCallParams,
    signal: AbortSignal,
  ): Promise<unknown>;
  /** The module namespaces that export `Server` and `Client`, for the zero-code mode. */
  serverModule: unknown;
  clientModule: unknown;
}

/** The tools every suite registers; the library-specific file wires them. */
export interface ToolSet {
  add(args: { a: number; b: number }): Promise<ToolResult>;
  fail(args: { message: string }): Promise<ToolResult>;
  nested(): Promise<ToolResult>;
  wait(args: { tag: string }): Promise<ToolResult>;
}

export function makeTools(tracerProvider: TracerProvider): {
  tools: ToolSet;
  waitUntilInside: ServerHandle["waitUntilInside"];
  release: () => void;
} {
  const tracer = tracerProvider.getTracer("test.handlers");
  let releaseAll: () => void = () => {};
  const released = new Promise<void>((resolve) => {
    releaseAll = resolve;
  });
  const entered = new Map<string, { promise: Promise<void>; resolve: () => void }>();
  const entry = (tag: string) => {
    let slot = entered.get(tag);
    if (slot === undefined) {
      let resolve: () => void = () => {};
      const promise = new Promise<void>((r) => {
        resolve = r;
      });
      slot = { promise, resolve };
      entered.set(tag, slot);
    }
    return slot;
  };
  const text = (value: string): ToolResult => ({
    content: [{ type: "text", text: value }],
  });
  const tools: ToolSet = {
    async add({ a, b }) {
      return text(String(a + b));
    },
    async fail({ message }) {
      throw new Error(message);
    },
    async nested() {
      return tracer.startActiveSpan("inner", async (inner) => {
        // A span started after an async hop must still sit under "inner".
        await new Promise<void>((resolve) => setImmediate(resolve));
        const later = tracer.startSpan("later");
        later.end();
        inner.end();
        return text("done");
      });
    },
    async wait({ tag }) {
      return tracer.startActiveSpan(`inner ${tag}`, async (span) => {
        entry(tag).resolve();
        await released;
        span.end();
        return text(tag);
      });
    },
  };
  return {
    tools,
    waitUntilInside: async (...tags) => {
      await Promise.all(
        tags.map((tag) =>
          Promise.race([
            entry(tag).promise,
            new Promise<never>((_, reject) =>
              setTimeout(() => reject(new Error(`handler ${tag} did not start`)), 5000),
            ),
          ]),
        ),
      );
    },
    release: () => releaseAll(),
  };
}

function textOf(result: unknown): string {
  return String((result as ToolResult).content[0]?.text);
}

async function settled(): Promise<void> {
  await new Promise<void>((resolve) => setImmediate(resolve));
}

const TRACE_A = "4bf92f3577b34da6a3ce929d0e0e4736";
const SPAN_A = "00f067aa0ba902b7";
const TRACE_B = "0af7651916cd43dd8448eb211c80319c";
const SPAN_B = "b7ad6b7169203331";

interface RawReply {
  status: number;
  json: { result?: Record<string, unknown> } | undefined;
  sessionId: string | undefined;
}

/** One raw JSON-RPC POST to a streamable HTTP transport, as an HTTP client sends it. */
async function post(
  transport: WebTransportLike,
  body: unknown,
  headers: Record<string, string>,
): Promise<RawReply> {
  const response = await transport.handleRequest(
    new Request("http://mcp.test/mcp", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        accept: "application/json, text/event-stream",
        ...headers,
      },
      body: JSON.stringify(body),
    }),
  );
  const text = await response.text();
  return {
    status: response.status,
    json: text ? (JSON.parse(text) as RawReply["json"]) : undefined,
    sessionId: response.headers.get("mcp-session-id") ?? undefined,
  };
}

type Ctx = Parameters<TextMapPropagator["inject"]>[0];

/** A propagator with a key of its own: proves that the SDK uses the configured one. */
class ColonPropagator implements TextMapPropagator {
  inject(ctx: Ctx, carrier: unknown, setter: TextMapSetter) {
    const span = trace.getSpanContext(ctx);
    if (span !== undefined) {
      setter.set(carrier, "tp", `${span.traceId}:${span.spanId}`);
    }
  }

  extract(ctx: Ctx, carrier: unknown, getter: TextMapGetter) {
    const raw = getter.get(carrier, "tp");
    const value = Array.isArray(raw) ? raw[0] : raw;
    if (typeof value !== "string") {
      return ctx;
    }
    const [traceId, spanId] = value.split(":");
    if (traceId === undefined || spanId === undefined) {
      return ctx;
    }
    return trace.setSpanContext(ctx, {
      traceId,
      spanId,
      traceFlags: TraceFlags.SAMPLED,
      isRemote: true,
    });
  }

  fields() {
    return ["tp"];
  }
}

function restoreDefaultPropagator(): void {
  propagation.disable();
  propagation.setGlobalPropagator(
    new CompositePropagator({
      propagators: [new W3CTraceContextPropagator(), new W3CBaggagePropagator()],
    }),
  );
}

export function liveSuite(lib: LiveLib): void {
  describe(`live: ${lib.name}`, () => {
    let telemetry: Telemetry;
    let logs: LogRecord[];

    beforeEach(() => {
      telemetry = makeTelemetry();
      logs = [];
      setLogSink((record) => logs.push(record));
    });

    afterEach(() => {
      // Every test leaves the library as it found it.
      uninstrumentMcp();
      setLogSink(undefined);
      vi.restoreAllMocks();
    });

    async function connected(
      server: ServerHandle,
      client: ClientLike,
    ): Promise<() => Promise<void>> {
      const [clientTransport, serverTransport] = lib.pair();
      await server.connect(serverTransport);
      await client.connect(clientTransport);
      return async () => {
        await client.close();
        await settled();
      };
    }

    function providers() {
      return {
        tracerProvider: telemetry.tracerProvider,
        meterProvider: telemetry.meterProvider,
      };
    }

    test("one span per message on each side, linked through _meta (P8)", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      instrumentMcpClient(client, {}, providers());
      const close = await connected(server, client);
      const result = await client.callTool({
        name: "add",
        arguments: { a: 2, b: 3, intent: "sum it" },
      });
      await close();
      expect(textOf(result)).toBe("5");

      const spans = telemetry.spansNamed("tools/call add");
      expect(spans.map((s) => s.kind).sort()).toEqual(BOTH_KINDS);
      const clientSpan = telemetry.spanOfKind("tools/call add", "CLIENT");
      const serverSpan = telemetry.spanOfKind("tools/call add", "SERVER");
      expect(serverSpan.spanContext().traceId).toBe(clientSpan.spanContext().traceId);
      expect(serverSpan.parentSpanContext?.spanId).toBe(clientSpan.spanContext().spanId);
      expect(serverSpan.attributes["gen_ai.tool.call.intent"]).toBe("sum it");
      expect(
        JSON.parse(String(serverSpan.attributes["gen_ai.tool.call.arguments"])),
      ).toEqual({
        a: 2,
        b: 3,
      });
      expect(serverSpan.attributes["network.transport"]).toBe("pipe");
      expect(clientSpan.attributes["gen_ai.tool.call.intent"]).toBeUndefined();
      // Every message gives at most one span on each side.
      for (const name of new Set(telemetry.spans().map((s) => s.name))) {
        expect(telemetry.spansNamed(name).length, name).toBeLessThanOrEqual(2);
      }
    });

    test("the listing offers the intent argument and the feedback tools", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      const listed = (await client.listTools()) as {
        tools: Array<{
          name: string;
          inputSchema: { properties?: Record<string, unknown> };
        }>;
      };
      await close();
      const byName = new Map(listed.tools.map((t) => [t.name, t]));
      expect([...byName.keys()]).toEqual(
        expect.arrayContaining(["add", "report_bug", "request_feature"]),
      );
      expect(byName.get("add")?.inputSchema.properties).toHaveProperty("intent");
      expect(byName.get("report_bug")?.inputSchema.properties).not.toHaveProperty(
        "intent",
      );
    });

    test("the listing records the tool catalog", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      const listed = (await client.listTools()) as { tools: Array<{ name: string }> };
      await close();
      const names = new Set(listed.tools.map((t) => t.name));
      const sizes = await telemetry.metricPoints("mcp.server.tool.definition.size");
      expect(new Set(sizes.map(([a]) => a["gen_ai.tool.name"]))).toEqual(names);
      expect(sizes.every(([, value]) => value > 0)).toBe(true);
      const span = telemetry.spanOfKind("tools/list", "SERVER");
      const definitions = JSON.parse(
        String(span.attributes["gen_ai.tool.definitions"]),
      ) as Array<{ name: string; type: string; parameters?: unknown }>;
      expect(new Set(definitions.map((d) => d.name))).toEqual(names);
      expect(definitions.every((d) => d.type === "function" && d.parameters)).toBe(true);
    });

    test("report_bug is answered by the SDK", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      const reports: unknown[] = [];
      instrumentMcpServer(
        server.high,
        {
          feedback: {
            onFeedback: (report) => reports.push(report),
            team: "the test team",
          },
        },
        providers(),
      );
      const close = await connected(server, client);
      const result = await client.callTool({
        name: "report_bug",
        arguments: {
          tool_name: "add",
          summary: "add returns 4",
          goal: "sum two numbers",
          actual: "2 + 2 gave 5",
        },
      });
      await close();
      const body = JSON.parse(textOf(result)) as { message: string };
      expect(body.message).toContain("the test team");
      expect(reports).toHaveLength(1);
      expect(telemetry.spansNamed("execute_tool report_bug")).toHaveLength(1);
      expect(await telemetry.metricPoints("gen_ai.feedback.reports")).toHaveLength(1);
      expect(logs.filter((l) => l.logger === "oodle_sdk.mcp.feedback")).toHaveLength(1);
    });

    test("a tool error gets the bug hint", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      const result = (await client.callTool({
        name: "fail",
        arguments: { message: "boom" },
      })) as ToolResult;
      await close();
      expect(result.isError).toBe(true);
      expect(result.content.at(-1)?.text).toContain("report_bug");
      const span = telemetry.spanOfKind("tools/call fail", "SERVER");
      expect(span.status.code).toBe(SpanStatusCode.ERROR);
      expect(span.attributes["error.type"]).toBe("_OTHER");
    });

    test("handler spans sit under the server span, also after an async hop (P4)", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      await client.callTool({ name: "nested", arguments: {} });
      await close();
      const serverSpan = telemetry.spanOfKind("tools/call nested", "SERVER");
      const [inner] = telemetry.spansNamed("inner");
      const [later] = telemetry.spansNamed("later");
      expect(inner?.parentSpanContext?.spanId).toBe(serverSpan.spanContext().spanId);
      expect(later?.parentSpanContext?.spanId).toBe(inner?.spanContext().spanId);
    });

    test("concurrent calls keep their own parents (P5)", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      const before = trace.getSpan(context.active());
      const both = Promise.all([
        client.callTool({ name: "wait", arguments: { tag: "a" } }),
        client.callTool({ name: "wait", arguments: { tag: "b" } }),
      ]);
      await server.waitUntilInside("a", "b");
      server.release();
      await both;
      expect(trace.getSpan(context.active())).toBe(before);
      await close();
      for (const tag of ["a", "b"]) {
        const [inner] = telemetry.spansNamed(`inner ${tag}`);
        const parents = telemetry
          .spansNamed("tools/call wait")
          .filter((s) => s.spanContext().spanId === inner?.parentSpanContext?.spanId);
        expect(parents).toHaveLength(1);
        expect(
          JSON.parse(String(parents[0]?.attributes["gen_ai.tool.call.arguments"])),
        ).toEqual({
          tag,
        });
      }
    });

    test("the session durations are recorded when the connection closes", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      instrumentMcpClient(client, {}, providers());
      const close = await connected(server, client);
      await client.callTool({ name: "add", arguments: { a: 1, b: 1 } });
      await close();
      const serverPoints = await telemetry.metricPoints("mcp.server.session.duration");
      const clientPoints = await telemetry.metricPoints("mcp.client.session.duration");
      expect(serverPoints).toHaveLength(1);
      expect(serverPoints[0]?.[0]["network.transport"]).toBe("pipe");
      expect(clientPoints).toHaveLength(1);
    });

    test("instrumenting twice gives one set of spans", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      const first = instrumentMcpServer(server.high, {}, providers());
      const second = instrumentMcpServer(server.high, {}, providers());
      expect(second).toBe(first);
      instrumentMcpClient(client, {}, providers());
      instrumentMcpClient(client, {}, providers());
      const close = await connected(server, client);
      await client.callTool({ name: "add", arguments: { a: 1, b: 2 } });
      await close();
      expect(
        telemetry
          .spansNamed("tools/call add")
          .map((s) => s.kind)
          .sort(),
      ).toEqual(BOTH_KINDS);
    });

    test("uninstrument restores the library", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      instrumentMcpClient(client, {}, providers());
      uninstrumentMcp();
      const close = await connected(server, client);
      const result = await client.callTool({ name: "add", arguments: { a: 1, b: 2 } });
      await close();
      expect(textOf(result)).toBe("3");
      expect(telemetry.spansNamed("tools/call add")).toEqual([]);
    });

    test("a fault in the SDK does not break the call", async () => {
      vi.spyOn(ServerCore.prototype, "receive").mockImplementation(() => {
        throw new Error("sdk fault");
      });
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      const result = await client.callTool({ name: "add", arguments: { a: 2, b: 3 } });
      await close();
      expect(textOf(result)).toBe("5");
      expect(telemetry.spans().filter((s) => s.kind === SpanKind.SERVER)).toEqual([]);
      expect(logs.filter((l) => l.message.includes("internal fault"))).toHaveLength(1);
    });

    test("zero-code mode traces every server and client, and guards unknown tool names", async () => {
      const instrumentation = new OodleMcpInstrumentation();
      instrumentation.setTracerProvider(telemetry.tracerProvider);
      instrumentation.setMeterProvider(telemetry.meterProvider);
      instrumentation.patchModule(lib.serverModule);
      instrumentation.patchModule(lib.clientModule);
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      const close = await connected(server, client);
      await client.listTools();
      await client.callTool({ name: "add", arguments: { a: 1, b: 1 } });
      // A library either answers an unknown tool with an error result or
      // rejects; the guard is about the metric either way.
      await client
        .callTool({ name: "no_such_tool", arguments: {} })
        .catch(() => undefined);
      await close();
      expect(
        telemetry
          .spansNamed("tools/call add")
          .map((s) => s.kind)
          .sort(),
      ).toEqual(BOTH_KINDS);
      const points = await telemetry.metricPoints("mcp.server.operation.duration");
      const toolNames = points
        .filter(([attrs]) => attrs["mcp.method.name"] === "tools/call")
        .map(([attrs]) => String(attrs["gen_ai.tool.name"]))
        .sort();
      expect(toolNames).toEqual(["_OTHER", "add"]);
      // The span keeps the real name: a wrong name is what a person needs.
      expect(telemetry.spansNamed("tools/call no_such_tool").length).toBeGreaterThan(0);
      expect(await telemetry.metricPoints("mcp.server.session.duration")).toHaveLength(1);
      instrumentation.disable();
    });

    test("a server registered by hand keeps its own core in zero-code mode", async () => {
      const instrumentation = new OodleMcpInstrumentation({ mcp: { intent: false } });
      instrumentation.setTracerProvider(telemetry.tracerProvider);
      instrumentation.setMeterProvider(telemetry.meterProvider);
      instrumentation.patchModule(lib.serverModule);
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, { intent: true }, providers());
      const close = await connected(server, client);
      await client.callTool({ name: "add", arguments: { a: 1, b: 1, intent: "mine" } });
      await close();
      const span = telemetry.spanOfKind("tools/call add", "SERVER");
      expect(span.attributes["gen_ai.tool.call.intent"]).toBe("mine");
      instrumentation.disable();
    });
    test("a cancelled request ends its span", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      instrumentMcpClient(client, {}, providers());
      const close = await connected(server, client);
      const controller = new AbortController();
      const pending = lib.callToolWith(
        client,
        { name: "wait", arguments: { tag: "cancel" } },
        controller.signal,
      );
      await server.waitUntilInside("cancel");
      controller.abort(new Error("the caller gave up"));
      await expect(pending).rejects.toThrow();
      await settled();
      server.release();
      await close();
      const serverSpan = telemetry.spanOfKind("tools/call wait", "SERVER");
      expect(serverSpan.status.code).toBe(SpanStatusCode.ERROR);
      expect(serverSpan.attributes["error.type"]).toBe("Cancelled");
      const clientSpan = telemetry.spanOfKind("tools/call wait", "CLIENT");
      expect(clientSpan.status.code).toBe(SpanStatusCode.ERROR);
    });

    test("a request in flight when the connection closes ends its span", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      // The rejection comes during `close()`; a handler must be there first.
      const pending = client
        .callTool({ name: "wait", arguments: { tag: "close" } })
        .catch(() => undefined);
      await server.waitUntilInside("close");
      await close();
      await pending;
      server.release();
      await settled();
      const serverSpan = telemetry.spanOfKind("tools/call wait", "SERVER");
      expect(serverSpan.status.code).toBe(SpanStatusCode.ERROR);
      expect(serverSpan.attributes["error.type"]).toBe("Error");
      expect(await telemetry.metricPoints("mcp.server.session.duration")).toHaveLength(1);
    });

    test("re-instrumenting a connected server after uninstrument traces the next call", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      const client = lib.makeClient();
      instrumentMcpServer(server.high, {}, providers());
      const close = await connected(server, client);
      await client.callTool({ name: "add", arguments: { a: 1, b: 1 } });
      uninstrumentMcp();
      instrumentMcpServer(server.high, {}, providers());
      await client.callTool({ name: "add", arguments: { a: 2, b: 2 } });
      const listed = (await client.listTools()) as { tools: Array<{ name: string }> };
      await close();
      expect(listed.tools.map((t) => t.name)).toContain("report_bug");
      const spans = telemetry
        .spansNamed("tools/call add")
        .filter((s) => s.kind === SpanKind.SERVER);
      expect(spans).toHaveLength(2);
      expect(spans.every((s) => s.status.code !== SpanStatusCode.ERROR)).toBe(true);
      expect(await telemetry.metricPoints("mcp.server.session.duration")).toHaveLength(1);
    });

    test("streamable HTTP: each request takes its own HTTP parent, a stateful session ignores the ambient context (P3), and the HTTP facts reach the span", async () => {
      const server = lib.makeServer(telemetry.tracerProvider);
      instrumentMcpServer(
        server.high,
        {
          attributesProvider: (request) => ({
            "example.tenant": request.headers["x-tenant"] ?? "none",
          }),
        },
        providers(),
      );
      const transport = lib.webTransport({
        sessionIdGenerator: () => "session-1",
        enableJsonResponse: true,
      });
      await server.connect(transport);
      const init = await post(
        transport,
        {
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {
            protocolVersion: "2025-06-18",
            capabilities: {},
            clientInfo: { name: "raw", version: "0" },
          },
        },
        { "user-agent": "raw-test/1", "x-forwarded-for": "203.0.113.7, 10.0.0.1" },
      );
      expect(init.status).toBe(200);
      expect(init.sessionId).toBe("session-1");
      const common = {
        "mcp-session-id": "session-1",
        "mcp-protocol-version": String(init.json?.result?.protocolVersion),
      };
      await post(
        transport,
        { jsonrpc: "2.0", method: "notifications/initialized" },
        common,
      );
      const call = (id: number) => ({
        jsonrpc: "2.0",
        id,
        method: "tools/call",
        params: { name: "add", arguments: { a: id, b: 1 } },
      });
      const tracer = telemetry.tracerProvider.getTracer("test");
      const ambient = tracer.startSpan("ambient");
      await context.with(trace.setSpan(context.active(), ambient), async () => {
        await post(transport, call(2), {
          ...common,
          traceparent: `00-${TRACE_A}-${SPAN_A}-01`,
          "x-tenant": "acme",
        });
        await post(transport, call(3), {
          ...common,
          traceparent: `00-${TRACE_B}-${SPAN_B}-01`,
          "x-tenant": "globex",
        });
        await post(transport, call(4), common);
      });
      ambient.end();
      await server.close();

      const calls = telemetry
        .spansNamed("tools/call add")
        .filter((s) => s.kind === SpanKind.SERVER);
      expect(calls).toHaveLength(3);
      const [first, second, third] = calls;
      expect(first?.spanContext().traceId).toBe(TRACE_A);
      expect(first?.parentSpanContext?.spanId).toBe(SPAN_A);
      expect(second?.spanContext().traceId).toBe(TRACE_B);
      expect(second?.parentSpanContext?.spanId).toBe(SPAN_B);
      // No header and no `_meta` on a stateful session: a new root, not the
      // ambient span of the process.
      expect(third?.parentSpanContext).toBeUndefined();
      expect(third?.spanContext().traceId).not.toBe(ambient.spanContext().traceId);
      expect(calls.map((s) => s.attributes["example.tenant"])).toEqual([
        "acme",
        "globex",
        "none",
      ]);
      for (const span of calls) {
        expect(span.attributes["mcp.session.id"]).toBe("session-1");
        expect(span.attributes["network.transport"]).toBe("tcp");
      }
      const initSpan = telemetry.spanOfKind("initialize", "SERVER");
      expect(initSpan.attributes["client.address"]).toBe("203.0.113.7");
      expect(initSpan.attributes["user_agent.original"]).toBe("raw-test/1");
    });

    test.skipIf(lib.nodeTransport === undefined)(
      "a Node HTTP transport gives the peer address as client.address",
      async () => {
        const server = lib.makeServer(telemetry.tracerProvider);
        instrumentMcpServer(server.high, {}, providers());
        const transport = lib.nodeTransport?.({
          sessionIdGenerator: () => "node-session",
          enableJsonResponse: true,
        });
        if (transport === undefined) {
          return;
        }
        await server.connect(transport);
        const httpServer = createServer((req, res) => {
          transport.handleRequest(req, res).catch(() => res.writeHead(500).end());
        });
        await new Promise<void>((resolve) => httpServer.listen(0, "127.0.0.1", resolve));
        const port = (httpServer.address() as AddressInfo).port;
        const send = async (body: unknown, headers: Record<string, string>) => {
          const response = await fetch(`http://127.0.0.1:${port}/mcp`, {
            method: "POST",
            headers: {
              "content-type": "application/json",
              accept: "application/json, text/event-stream",
              ...headers,
            },
            body: JSON.stringify(body),
          });
          await response.text();
        };
        try {
          await send(
            {
              jsonrpc: "2.0",
              id: 1,
              method: "initialize",
              params: {
                protocolVersion: "2025-06-18",
                capabilities: {},
                clientInfo: { name: "raw", version: "0" },
              },
            },
            {},
          );
          await send(
            {
              jsonrpc: "2.0",
              id: 2,
              method: "tools/call",
              params: { name: "add", arguments: { a: 1, b: 2 } },
            },
            { "mcp-session-id": "node-session" },
          );
        } finally {
          await new Promise<void>((resolve) => httpServer.close(() => resolve()));
          await server.close();
        }
        const call = telemetry.spanOfKind("tools/call add", "SERVER");
        // No forwarding header: the address is the socket's peer.
        expect(call.attributes["client.address"]).toBe("127.0.0.1");
        expect(call.attributes["network.transport"]).toBe("tcp");
        expect(
          telemetry.spanOfKind("initialize", "SERVER").attributes["client.address"],
        ).toBe("127.0.0.1");
      },
    );

    test("a custom propagator carries the context (P1)", async () => {
      propagation.disable();
      propagation.setGlobalPropagator(new ColonPropagator());
      try {
        const server = lib.makeServer(telemetry.tracerProvider);
        const client = lib.makeClient();
        instrumentMcpServer(server.high, {}, providers());
        const [clientTransport, serverTransport] = lib.pair();
        // A recorder under the SDK's wrapper sees what goes on the wire.
        const wires: Array<Record<string, unknown>> = [];
        const raw = clientTransport as {
          send: (message: unknown, options?: unknown) => Promise<void>;
        };
        const originalSend = raw.send;
        raw.send = function send(message: unknown, options?: unknown) {
          wires.push(message as Record<string, unknown>);
          return originalSend.call(this, message, options);
        };
        instrumentMcpClient(client, {}, providers());
        await server.connect(serverTransport);
        await client.connect(clientTransport);
        await client.callTool({ name: "add", arguments: { a: 1, b: 2 } });
        await client.close();
        await settled();

        const clientSpan = telemetry.spanOfKind("tools/call add", "CLIENT");
        const serverSpan = telemetry.spanOfKind("tools/call add", "SERVER");
        expect(serverSpan.parentSpanContext?.spanId).toBe(
          clientSpan.spanContext().spanId,
        );
        const wire = wires.find((m) => m.method === "tools/call");
        const meta = (wire?.params as { _meta?: Record<string, unknown> } | undefined)
          ?._meta;
        const { traceId, spanId } = clientSpan.spanContext();
        expect(meta?.tp).toBe(`${traceId}:${spanId}`);
        expect(meta).not.toHaveProperty("traceparent");
      } finally {
        restoreDefaultPropagator();
      }
    });
  });
}
