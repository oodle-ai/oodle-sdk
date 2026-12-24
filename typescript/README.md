# @oodle-ai/sdk (TypeScript)

OpenTelemetry instrumentation for [Model Context Protocol](https://modelcontextprotocol.io)
servers and clients, with agent intent and agent feedback. Part of the
[Oodle SDK](https://github.com/oodle-ai/oodle-sdk); the Python package is
[`oodle-sdk`](https://pypi.org/project/oodle-sdk/).

- One `SERVER` span per request and one `CLIENT` span per call, named and
  labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md),
  and the `mcp.*.operation.duration`, `mcp.*.session.duration`,
  `mcp.*.request.size` and `mcp.*.response.size` metrics.
- Trace context from the client to the server in `params._meta`: an agent's
  prompt and every tool call it makes are one trace, also over stdio.
- An optional `intent` argument on each tool (`gen_ai.tool.call.intent`) and
  the `report_bug` and `request_feature` tools (`gen_ai.feedback.*`).
- Works with `@modelcontextprotocol/sdk` 1.13 and later and with
  `@modelcontextprotocol/server` and `client` 2.x, as ESM and CommonJS, on
  Node 22.15 and later. The MCP packages are optional peers.

## Install

```bash
npm install @oodle-ai/sdk @opentelemetry/api   # next to the MCP package and zod you have
npm install @opentelemetry/sdk-node @opentelemetry/exporter-trace-otlp-http @opentelemetry/exporter-metrics-otlp-http   # export
```

`@opentelemetry/api` is a peer dependency: the host and the SDK must share
one copy, or the global tracer is not the same object.

## Quickstart

```ts
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { instrumentMcpServer } from "@oodle-ai/sdk/mcp";
import { OTLPMetricExporter } from "@opentelemetry/exporter-metrics-otlp-http";
import { OTLPTraceExporter } from "@opentelemetry/exporter-trace-otlp-http";
import { PeriodicExportingMetricReader } from "@opentelemetry/sdk-metrics";
import { NodeSDK } from "@opentelemetry/sdk-node";
import { z } from "zod";

// Standard OpenTelemetry setup: the SDK uses the global providers.
const sdk = new NodeSDK({
  serviceName: "weather-mcp",
  traceExporter: new OTLPTraceExporter(),
  metricReader: new PeriodicExportingMetricReader({ exporter: new OTLPMetricExporter() }),
});
sdk.start();

const server = new McpServer({ name: "weather", version: "1.0.0" });
server.registerTool(
  "forecast",
  { description: "The forecast for one city.", inputSchema: { city: z.string() } },
  async ({ city }) => ({ content: [{ type: "text", text: `Sunny in ${city}` }] }),
);

// One line: spans, metrics, the intent argument and the feedback tools.
instrumentMcpServer(server, { feedback: { team: "the weather team" } });
await server.connect(new StdioServerTransport());
// A stdio server exits when the client closes the pipe: flush the spans first.
process.once("beforeExit", () => void sdk.shutdown());
```

```bash
export OTEL_EXPORTER_OTLP_ENDPOINT="https://<your OTLP endpoint>"
export OTEL_EXPORTER_OTLP_HEADERS="<the headers your backend needs>"
node server.mjs
```

A hosted server calls `sdk.shutdown()` on `SIGTERM` the same way; the
`BatchSpanProcessor` inside the `NodeSDK` exports nothing on exit by itself.

`instrumentMcpServer(server, config?, { tracerProvider, meterProvider }?)`
takes a `McpServer` or a low-level `Server` of `@modelcontextprotocol/sdk`
1.x, or a `McpServer` of `@modelcontextprotocol/server` 2.x.
`instrumentMcpClient(client, config?, { serverUrl, tracerProvider,
meterProvider }?)` takes a `Client`. Without providers both use the global
ones. `uninstrumentMcp()` removes every patch. The handler runs in the
context of the server span, so the spans it starts, also after an `await`,
are its children.

## Zero-code: `--import` and the Node SDK

`OodleMcpInstrumentation` is an `InstrumentationBase`, so it goes into
`registerInstrumentations` or the `NodeSDK`. It patches the MCP library as
the library loads, so the library must load after `start()`: a CommonJS host
that `require`s it after this code. In an ESM host the static `import`
statements run first, whatever their order in the file; such a host uses the
register entry below.

```ts
import { OodleMcpInstrumentation } from "@oodle-ai/sdk/mcp";
import { NodeSDK } from "@opentelemetry/sdk-node";

new NodeSDK({
  instrumentations: [new OodleMcpInstrumentation({ mcp: { feedback: { team: "the weather team" } } })],
}).start();
```

Or without a code change, with the register entry (also `-r` for a
CommonJS host) next to the OpenTelemetry Node auto-instrumentation entry,
which sets up the export from the `OTEL_*` environment variables:

```bash
npm install @oodle-ai/sdk @opentelemetry/auto-instrumentations-node
OTEL_SERVICE_NAME=weather-mcp \
  node --import @opentelemetry/auto-instrumentations-node/register \
       --import @oodle-ai/sdk/mcp/register server.mjs
```

The instrumentation patches the MCP libraries as they load, so it must be
registered before the first `import` of an MCP library; `--import` does
that. The register entry installs the ESM loader hook of
`@opentelemetry/instrumentation` itself. A server that is also instrumented
by hand gets one set of spans, not two.

## Configuration

Code options win over environment variables, which win over defaults, with
one exception: `OODLE_MCP_INTENT=false` and `OODLE_MCP_FEEDBACK=false` turn
the feature off also when code turned it on, so an operator can quiet a
deployment. No environment variable turns a feature on.

| Option | Default | Environment | Meaning |
| --- | --- | --- | --- |
| `captureContent` | `true` | `OODLE_MCP_CAPTURE_CONTENT`, `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | Record tool arguments, tool results, prompt variables and resource contents on spans. The environment can only turn it off. |
| `captureToolDefinitions` | `true` | `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS` | Record the tools of each `tools/list` reply (descriptions and schemas) on its span as `gen_ai.tool.definitions`. Not turned off by `captureContent`. The tool-size gauges stay on either way. The environment can only turn it off. |
| `maxContentChars` | `4000` | `OODLE_MCP_MAX_CONTENT_CHARS` | Code points kept per content attribute; a longer value ends with `... [cut from N chars]`. |
| `redactKeys` | `[]` | | Keys whose values become `[REDACTED]`, added to the built-in list (`password`, `secret`, `token`, `apikey`, `authorization`, `cookie`, ...). |
| `keepKeys` | `[]` | | Keys the built-in list must leave as they are (`next_token`, `page_token`). |
| `traceNotifications` | `false` | | Also open a span for each JSON-RPC notification. |
| `augmentInstructions` | `true` | | Add a short text to the server instructions that asks the agent to send an intent and to report problems. |
| `intent` | `true` | `OODLE_MCP_INTENT` | The intent argument. `{ property: "intent", description, excludeTools, recoverFromJsonArgs }` for the details. The environment can only turn it off, also against code. |
| `feedback` | `true` | `OODLE_MCP_FEEDBACK` | The feedback tools. `{ reportBug: "report_bug", requestFeature: "request_feature", team, reportBugDescription, requestFeatureDescription, emptyReportMessage, bugHint: true, logReports: true, onFeedback, shouldHint }` for the details; `reportBug: null` turns one tool off, a `*Description` replaces the tool's description, `emptyReportMessage` replaces the reply to a bug report that names no tool and no problem (`{tool}` takes the report_bug name). The environment can only turn it off, also against code. |
| `attributes` | `{}` | | Domain attributes added to every span the SDK opens: values that do not change in a process (deployment, region). |
| `attributesProvider` | none | | `(request: ProviderRequest) => Record<string, unknown>`, synchronous, called once per MCP message before the span starts, in that message's context. `request` gives `method`, `toolName`, `promptName`, `params` (intent removed), `meta`, `clientName`, `clientVersion`, `sessionId` and `headers`. An exception or a bad value never fails the call. |
| `baggageAttributes` | `[]` | | Baggage keys copied from the incoming context onto the span. |
| `metricAttributes` | `[]` | | The domain keys that also go on the duration and feedback metrics. Empty by default: each value is a new series. |

```ts
instrumentMcpServer(server, {
  attributes: { "deployment.environment.name": "production" },
  attributesProvider: (request) => ({
    "example.tenant": request.headers["x-tenant"] ?? "unknown",
  }),
  metricAttributes: ["example.tenant"],
  feedback: { team: "the weather team", onFeedback: storeReport },
});
```

A domain key never replaces an attribute the SDK set. Domain attributes go
on the server and client spans, the `execute_tool` helper span, the feedback
span and event, and reach `onFeedback(report)` as `report.attributes`.

## Hosts that run tools behind a wrapper

A host whose agent reaches the real tools through one wrapper tool (a
`call_tool` dispatcher, a code runner) gets one request span named after the
wrapper. The core that `instrumentMcpServer` returns gives it the rest:

```ts
const core = instrumentMcpServer(server, { feedback: { team: "the weather team" } });

server.registerTool("call_tool", { inputSchema: { tool: z.string(), args: z.record(z.string(), z.unknown()) } },
  async ({ tool, args }) => {
    // An intent the agent put inside the nested arguments.
    const intent = core.intent.take(tool, args);
    if (intent !== undefined) {
      core.setIntent(intent);
    }
    // A feedback tool reached through the wrapper: the same span, counter,
    // log line and hook as a direct call. The `FeedbackResult` is a
    // `CallToolResult`, so it goes back as it is.
    if (core.feedback.toolNames().has(tool)) {
      return core.recordFeedback(tool, args);
    }
    return core.toolSpan(tool, args, async (run) => {  // one execute_tool span per real tool
      try {
        const result = await runTool(tool, args);
        run.setResult(result);
        return result;
      } catch (error) {
        run.setError(error instanceof Error ? error.name : "Error", String(error));
        return { content: [{ type: "text", text: String(error) }], isError: true };
      }
    });
  },
);
```

The `semconv` export of `@oodle-ai/sdk` (and of `@oodle-ai/sdk/mcp`) names
every attribute, event and metric the SDK records
(`GEN_AI_TOOL_CALL_INTENT`, `ERROR_TYPE`, `TOOL_ERROR` (`_OTHER`),
`EVENT_GEN_AI_FEEDBACK`, ...), so a host that reads or writes them imports
them from one place.

A host with several servers in one process instruments each one. A server
whose listing must stay exactly as it is (a code runner whose scripts reach
the feedback tools through another server) gets `feedback: false`; a server
whose own instructions already ask for an intent and for reports gets
`augmentInstructions: false`. With intent on, every listed tool without the
property gains it, about 60 characters per tool; a host with a token budget
names the tools that keep their schema in
`intent: { excludeTools: ["ping", "health"] }`.

## Attributes

The contract is
[`spec/mcp/attributes.md`](https://github.com/oodle-ai/oodle-sdk/blob/main/spec/mcp/attributes.md).
**Proposed** names have no convention yet
([draft proposal](https://github.com/oodle-ai/oodle-sdk/blob/main/spec/upstream/semconv-proposal.md));
they all live in `src/core/semconv.ts`, so an upstream rename is one change.

| Attribute | On | Source |
| --- | --- | --- |
| `mcp.method.name`, `jsonrpc.request.id`, `mcp.protocol.version`, `mcp.session.id` | server, client | semconv |
| `gen_ai.operation.name` (`execute_tool`), `gen_ai.tool.name`, `gen_ai.tool.call.arguments`, `gen_ai.tool.call.result` | `tools/call` | semconv |
| `gen_ai.tool.call.intent` | `tools/call`, `execute_tool` | **proposed** |
| `gen_ai.prompt.name`, `gen_ai.prompt.variables` | `prompts/get` | semconv |
| `mcp.resource.uri` | resource methods | semconv |
| `mcp.resource.contents` | `resources/read` | **proposed** |
| `rpc.status_code`, `error.type` | failures | semconv |
| `network.transport`, `network.protocol.name`, `network.protocol.version` | server, client | semconv |
| `client.address`, `user_agent.original`, `mcp.client.name`, `mcp.client.version` | server | semconv |
| `server.address`, `server.port` | client, HTTP | semconv |
| `gen_ai.feedback.id`, `.type`, `.category`, `.severity`, `.summary`, `.tool.name`, `.tool.call.arguments`, `.actual`, `.expected`, `.proposal`, `.workaround`, `.model`; the `gen_ai.feedback` event; the `gen_ai.feedback.reports` counter | feedback | **proposed** |

Metrics: `mcp.server.operation.duration`, `mcp.client.operation.duration`,
`mcp.server.session.duration`, `mcp.client.session.duration` (histograms in
seconds, semconv), `mcp.server.request.size`, `mcp.server.response.size`,
`mcp.client.request.size`, `mcp.client.response.size` (histograms in bytes of
each JSON-RPC message, proposed; the same values are on the span as
`mcp.request.size` and `mcp.response.size`) and `gen_ai.feedback.reports`
(counter, proposed). A tool or prompt name the server did not register
becomes `_OTHER` on a metric.

## Content capture is on by default

The SDK records tool arguments, tool results, prompt arguments and resource
contents on spans, cut to `maxContentChars` and with credential-like keys
and `Bearer`/`Basic` values redacted. Redaction by key name cannot find every
secret: when the spans leave your own systems, review what your tools carry,
or turn capture off with `{ captureContent: false }`,
`OODLE_MCP_CAPTURE_CONTENT=false` or
`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false`.

## The core

`@oodle-ai/sdk/mcp` exports `ServerCore` and `ClientCore`. A library hook
gives the core each JSON-RPC message with the transport facts, runs the
handler in the context the core returns, and gives the core the reply:

```ts
import { context } from "@opentelemetry/api";
import { ServerCore, ServerRegistry, TransportInfo } from "@oodle-ai/sdk/mcp";

const core = new ServerCore(
  { feedback: { team: "the weather team" } },
  new ServerRegistry({ tools: () => registeredToolNames() }),
);

const inbound = core.receive(message, new TransportInfo({ kind: "stdio" }));
const reply = await context.with(inbound.context, () =>
  inbound.dispatch ? handle(inbound.dispatch) : undefined,
);
const wireReply = inbound.complete(reply);
```

`inbound.dispatch` is the request the handler must see (the intent argument
removed); it is `undefined` when the core answered the request itself (a
feedback tool), and `inbound.complete()` then returns that answer.
`core.toolSpan(name, args, fn)` opens an `execute_tool {name}` span for a
host that runs tools behind a wrapper tool.

The runtime dependencies are `@opentelemetry/instrumentation` (the zero-code
mode) and `require-in-the-middle` (the `require` hook for
`@modelcontextprotocol/sdk` 1.x, whose package has no root export for the
shared hook to resolve). `@opentelemetry/api` is a peer dependency, pinned to
the minor that `@opentelemetry/instrumentation` 0.301 supports. The SDK never
creates a tracer or meter provider.

## Logging

The SDK writes one INFO line per feedback report (logger
`oodle_sdk.mcp.feedback`) and WARNING lines about configuration faults
(logger `oodle_sdk.mcp`). By default they go to the OpenTelemetry `diag`
logger, which is silent until the host enables it. `setLogSink` from
`@oodle-ai/sdk` routes them anywhere else.

## Develop

```
cd typescript
npm ci
npm test
npm run lint && npm run typecheck
npm run build
```

Node 22.15 or later. The fixture tests read `../spec/fixtures/*.json`;
change a fixture before you change behaviour. `npm run format` formats and
fixes with Biome. `node bench/overhead.mjs` (after `npm run build`) measures
the latency the SDK adds to one tool call.

## License

Apache License 2.0.
