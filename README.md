# Oodle SDK

Open-source OpenTelemetry instrumentation from [Oodle](https://oodle.ai).

The first module is MCP observability: traces and metrics for
[Model Context Protocol](https://modelcontextprotocol.io) servers and clients,
in Python (`oodle_sdk.mcp`), TypeScript (`@oodle-ai/sdk/mcp`), Java
(`ai.oodle.sdk.mcp`) and PHP (`Oodle\Sdk\Mcp`), plus agent
**intent** on each tool call and agent **feedback** tools (`report_bug`,
`request_feature`). It sends data through the OpenTelemetry API, so any OTLP
backend can receive it. A module for agent observability will follow.

| Language | Package | Import | Works with |
| --- | --- | --- | --- |
| Python | PyPI [`oodle-sdk`](python/) | `oodle_sdk.mcp` | `mcp` 1.21.1 and later, `mcp` 2.x, `fastmcp` 2.x and 4.x |
| TypeScript | npm [`@oodle-ai/sdk`](typescript/) | `@oodle-ai/sdk/mcp` | `@modelcontextprotocol/sdk` 1.13 and later, `@modelcontextprotocol/server` and `client` 2.x |
| Java | Maven [`ai.oodle:oodle-sdk`](java/) | `ai.oodle.sdk.mcp` | MCP Java SDK (`io.modelcontextprotocol.sdk:mcp-core`) 2.2 and later, both its 2025-11-25 and its 2026-07-28 API; Java 17 and later |
| PHP | Composer [`oodle-ai/sdk`](php/) (not yet published) | `Oodle\Sdk\Mcp` | MCP PHP SDK (`mcp/sdk`) 0.10 and later, servers and clients, both the 2025-11-25 and the 2026-07-28 protocol; PHP 8.2 and later |

> **Status:** Python 0.3.0, TypeScript 0.1.0 and Java 0.1.0 are the
> current releases. The PHP package is not yet released. The API can still change before 1.0; the
> [CHANGELOG](CHANGELOG.md) lists every change.

## Quickstart: Python

```bash
pip install "oodle-sdk[mcp]" opentelemetry-sdk opentelemetry-exporter-otlp-proto-http
```

```python
from mcp.server.mcpserver import MCPServer
from opentelemetry import metrics, trace
from opentelemetry.exporter.otlp.proto.http.metric_exporter import OTLPMetricExporter
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import PeriodicExportingMetricReader
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor

from oodle_sdk.mcp import FeedbackConfig, instrument

# Standard OpenTelemetry setup: the SDK uses the global providers.
resource = Resource.create({"service.name": "weather-mcp"})
tracer_provider = TracerProvider(resource=resource)
tracer_provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
trace.set_tracer_provider(tracer_provider)
metrics.set_meter_provider(
    MeterProvider(
        resource=resource,
        metric_readers=[PeriodicExportingMetricReader(OTLPMetricExporter())],
    )
)

mcp = MCPServer("weather")


@mcp.tool()
def forecast(city: str) -> str:
    """The forecast for one city."""
    return f"Sunny in {city}"


# One line: spans, metrics, the intent argument and the feedback tools.
instrument(mcp, feedback=FeedbackConfig(team="the weather team"))
mcp.run()
```

```bash
export OTEL_EXPORTER_OTLP_ENDPOINT="https://<your OTLP endpoint>"
export OTEL_EXPORTER_OTLP_HEADERS="<the headers your backend needs>"
python server.py
```

The snippet is for `mcp` 2.x, which a fresh install resolves. On `mcp` 1.x
the server is `FastMCP` from `mcp.server.fastmcp`; the rest is the same.

Without a code change, `opentelemetry-instrument` loads the SDK through its
entry point `oodle_mcp` and traces every server and client in the process:

```bash
pip install "oodle-sdk[mcp]" opentelemetry-distro opentelemetry-exporter-otlp-proto-http
OTEL_SERVICE_NAME=weather-mcp OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf \
  opentelemetry-instrument python server.py
```

## Quickstart: TypeScript

```bash
npm install @oodle-ai/sdk @opentelemetry/api @opentelemetry/sdk-node \
  @opentelemetry/exporter-trace-otlp-http @opentelemetry/exporter-metrics-otlp-http
# next to the MCP package and zod you have: npm install @modelcontextprotocol/sdk zod
```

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

Without a code change, the register entry patches the MCP libraries as they
load, and the OpenTelemetry Node auto-instrumentation entry sets up the
export from the `OTEL_*` environment variables:

```bash
npm install @oodle-ai/sdk @opentelemetry/auto-instrumentations-node
OTEL_SERVICE_NAME=weather-mcp \
  node --import @opentelemetry/auto-instrumentations-node/register \
       --import @oodle-ai/sdk/mcp/register server.mjs
```

## Quickstart: Java

```java
// Standard OpenTelemetry setup first: the SDK uses the global OpenTelemetry.
var transport = HttpServletStreamableServerTransportProvider.builder()
        .mcpEndpoint("/mcp")
        .contextExtractor(OodleMcpServlet.contextExtractor())
        .build();

// One call: spans, metrics, the intent argument and the feedback tools.
var server = McpServer.sync(OodleMcp.instrument(transport, McpConfig.builder()
                .feedback(McpConfig.FeedbackConfig.builder().team("the weather team").build())
                .build()))
        .serverInfo("weather", "1.0.0")
        .toolCall(forecastTool, (exchange, request) -> forecast(request))
        .build();
```

`OodleMcp.instrument` wraps the transport (stdio, SSE, streamable or
stateless HTTP) or the `McpRequestManager` of the 2026-07-28 API, and
`OodleMcp.instrumentClient` wraps a client transport. The
[Java README](java/README.md) has the table of what to wrap.

## Quickstart: PHP

```php
// Standard OpenTelemetry setup first: the SDK uses the global providers.
$builder = Server::builder()
    ->setServerInfo('weather', '1.0.0')
    ->addTool(static fn (string $city): string => forecast($city), 'forecast', 'The forecast for a city.');

// One call, before build(): spans, metrics, the intent argument and the
// feedback tools.
OodleMcp::instrument($builder, new McpConfig(feedback: new FeedbackConfig(team: 'the weather team')));
$builder->build()->run($transport);
```

`OodleMcp::instrumentClient` wraps a client transport. The
[PHP README](php/README.md) shows HTTP servers and the client.

## What you get

- One `SERVER` span per JSON-RPC request on the server and one `CLIENT` span
  per call on the client, on every transport (stdio, streamable HTTP), named
  and labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md):
  `tools/call forecast`, `prompts/get summary`, `resources/read`, ...
- The trace context travels from the client to the server in `params._meta`,
  so an agent's prompt and every tool call it makes are **one trace**, also
  over stdio and across languages (a TypeScript client and a Python server,
  or the reverse, and the same with Java and PHP). The handler runs in the server span's context, so the
  HTTP and database spans it makes are its children.
- Metrics `mcp.server.operation.duration`, `mcp.client.operation.duration`,
  `mcp.server.session.duration` and `mcp.client.session.duration`, with a
  cardinality guard: a tool name the server did not register becomes
  `_OTHER` on the metric, and stays as it is on the span.
- Metrics `mcp.server.request.size`, `mcp.server.response.size`,
  `mcp.client.request.size` and `mcp.client.response.size` (bytes of each
  JSON-RPC message, proposed): the response size by tool shows which tools
  fill an agent's context the most. The same values are on each span as
  `mcp.request.size` and `mcp.response.size`, also when content capture is
  off.
- **Intent:** every tool gets an optional `intent` argument ("why you call
  this"). The SDK removes it before the handler runs and records it as
  `gen_ai.tool.call.intent`. Grouped intents show what users try to do
  with the tools.
- **Feedback:** two tools, `report_bug` and `request_feature`, that an agent
  calls when a tool fails it. A report becomes `gen_ai.feedback.*` span
  attributes, a `gen_ai.feedback` span event, one count on the
  `gen_ai.feedback.reports` counter, a log line and an `on_feedback` hook.
  A failed tool result gets one more text item that names `report_bug`.
- **Domain attributes:** the server author adds tenant, plan or caller
  attributes of their own to every span, and chooses which of them also go
  on the metrics.
- Content capture (arguments, results, prompt variables, resource contents)
  **on by default**, cut to a limit and with credential-like keys redacted.

The SDK depends on the OpenTelemetry **API** and the instrumentation base
only. It never creates a tracer or meter provider. It records no
vendor-prefixed attribute: names come from the semantic conventions, or are
proposed upstream and marked so.

## Configuration

Code options win over environment variables, which win over defaults, with
one exception: `OODLE_MCP_INTENT=false` and `OODLE_MCP_FEEDBACK=false` turn
the feature off also when code turned it on, so an operator can quiet a
deployment. No environment variable turns a feature on. The Python names are
below; TypeScript, Java (`McpConfig.builder()`) and PHP (named arguments of
`new McpConfig(...)`) use the same names in `camelCase` (`captureContent`,
`attributesProvider`).

| Option | Default | Environment | Meaning |
| --- | --- | --- | --- |
| `capture_content` | `True` | `OODLE_MCP_CAPTURE_CONTENT`, `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | Record tool arguments, tool results, prompt variables and resource contents on spans. The environment can only turn it off. |
| `capture_tool_definitions` | `True` | `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS` | Record the tools of each `tools/list` reply (descriptions and schemas) on its span as `gen_ai.tool.definitions`. Not turned off by `capture_content`. The tool-size gauges stay on either way. The environment can only turn it off. |
| `max_content_chars` | `4000` | `OODLE_MCP_MAX_CONTENT_CHARS` | Code points kept per content attribute; a longer value ends with `... [cut from N chars]`. |
| `redact_keys` | `()` | | Keys whose values become `[REDACTED]`, added to the built-in list (`password`, `secret`, `token`, `apikey`, `authorization`, `cookie`, ...). |
| `keep_keys` | `()` | | Keys the built-in list must leave as they are (`next_token`, `page_token`). |
| `trace_notifications` | `False` | | Also open a span for each JSON-RPC notification. |
| `augment_instructions` | `True` | | Add a short text to the server instructions that asks the agent to send an intent and to report problems. |
| `intent` | `True` | `OODLE_MCP_INTENT` | The intent argument. `IntentConfig(property, description, exclude_tools, recover_from_json_args)` for the details. The environment can only turn it off, also against code. |
| `feedback` | `True` | `OODLE_MCP_FEEDBACK` | The feedback tools. `FeedbackConfig(report_bug, request_feature, team, empty_report_message, bug_hint, log_reports, on_feedback, should_hint, ...)` for the details; `report_bug=None` turns one tool off; `empty_report_message` replaces the reply to a bug report that names no tool and no problem. The environment can only turn it off, also against code. |
| `attributes` | `{}` | | Domain attributes added to every span the SDK opens: values that do not change in a process (deployment, region). |
| `attributes_provider` | none | | `provider(request) -> mapping`, called once per MCP message before the span starts, in that message's context. `request` gives the method, the tool or prompt name, the params, `_meta`, the client info, the session id and the HTTP headers. An exception or a bad value never fails the call. |
| `baggage_attributes` | `()` | | Baggage keys copied from the incoming context onto the span: a client or a gateway sends `tenant=...` once, and every server span in the trace gets it. |
| `metric_attributes` | `()` | | The domain keys that also go on the duration and feedback metrics. Empty by default: each value is a new series, so list keys with few values (a tenant id, never a user email). |

A host whose agent reaches the real tools through one wrapper tool uses the
core that `instrument` returns: `core.tool_span(name, args)` opens one
`execute_tool` span per real tool (`run.set_result`, `run.set_error`),
`core.set_intent(value)` records an intent found inside nested arguments,
and `core.record_feedback(tool, args)` records a feedback call the wrapper
received. The attribute names are public as `oodle_sdk.semconv` and the
`semconv` export of `@oodle-ai/sdk` and `ai.oodle.sdk.Semconv` in Java
(`OodleMcp.serverCore(wrapper)` gives the Java core), and `Oodle\Sdk\Semconv` in PHP
(the hook that `OodleMcp::instrument` returns gives the PHP core with `core()`). The package READMEs show the pattern.

Precedence among the domain sources: `attributes_provider` over
`baggage_attributes` over `attributes`. A domain key never replaces an
attribute the SDK set. Domain attributes go on the server and client spans,
the `execute_tool` helper span, the feedback span and event, and reach the
`on_feedback` hook as `report.attributes`.

```python
instrument(
    mcp,
    attributes={"deployment.environment.name": "production"},
    attributes_provider=lambda request: {
        "example.tenant": request.headers.get("x-tenant", "unknown"),
    },
    metric_attributes=["example.tenant"],
)
```

## Attributes

The full contract, with the source and the rules of each attribute, is
[`spec/mcp/attributes.md`](spec/mcp/attributes.md). **Proposed** names have
no convention yet; the draft proposal is
[`spec/upstream/semconv-proposal.md`](spec/upstream/semconv-proposal.md),
and every proposed name lives in one constants module per language, so an
upstream rename is one change.

| Attribute | On | Source | Value |
| --- | --- | --- | --- |
| `mcp.method.name` | server, client, metrics | semconv | `tools/call`, `prompts/get`, `initialize`, ... |
| `jsonrpc.request.id` | server, client | semconv | The request id, as a string. |
| `mcp.protocol.version` | server, client, metrics | semconv | The negotiated protocol version. |
| `mcp.session.id` | server, client | semconv | The streamable HTTP session id. |
| `gen_ai.operation.name` | `tools/call` | semconv | Constant `execute_tool`. |
| `gen_ai.tool.name` | `tools/call`, metrics (guarded) | semconv | The tool. |
| `gen_ai.tool.call.arguments` | `tools/call` | semconv | The arguments as JSON, intent removed, redacted and cut. |
| `gen_ai.tool.call.result` | `tools/call` | semconv | The result as JSON, redacted and cut. |
| `gen_ai.tool.call.intent` | `tools/call`, `execute_tool` | **proposed** | The intent argument. |
| `gen_ai.prompt.name`, `gen_ai.prompt.variables` | `prompts/get` | semconv | The prompt and its arguments. |
| `mcp.resource.uri` | resource methods | semconv | `params.uri` |
| `mcp.resource.contents` | `resources/read` | **proposed** | The contents as JSON, `blob` fields replaced by their size. |
| `rpc.status_code` | error replies | semconv | The JSON-RPC error code, as a string. |
| `error.type` | failures | semconv | The error code, the exception class name, or `_OTHER` for `isError: true`. |
| `network.transport`, `network.protocol.name`, `network.protocol.version` | server, client | semconv | `pipe` for stdio; `tcp` and `http` for streamable HTTP. |
| `client.address`, `user_agent.original` | server, HTTP | semconv | The caller: the first hop of `X-Forwarded-For`, then `Forwarded`, then the peer. |
| `server.address`, `server.port` | client, HTTP | semconv | The server URL. |
| `mcp.client.name`, `mcp.client.version` | server | **proposed** | From `initialize` or `_meta`, then the first `User-Agent` product. |
| `mcp.request.size`, `mcp.response.size` | server, client | **proposed** | Bytes of the request and of the reply, as compact UTF-8 JSON. Also with content capture off. |
| `mcp.server.request.size`, `mcp.server.response.size`, `mcp.client.request.size`, `mcp.client.response.size` | histograms (By) | **proposed** | The same two sizes, with the attributes of the duration metrics. |
| `gen_ai.tool.definitions` | `tools/list` | semconv | The listed tools with their descriptions and schemas, as the client sees them. Its own switch, `capture_tool_definitions`. |
| `mcp.server.tool.definition.size`, `mcp.server.tool.description.size`, `mcp.server.tool.input_schema.size` | gauges (By) | **proposed** | One point per listed tool, by `gen_ai.tool.name`: what each tool costs in the context of every session, and with the call counts, which tools no agent calls. |
| `gen_ai.feedback.id`, `.type`, `.category`, `.severity`, `.summary`, `.tool.name`, `.tool.call.arguments`, `.actual`, `.expected`, `.proposal`, `.workaround`, `.model` | feedback spans | **proposed** | One report; `type` is `bug` or `feature_request`. |
| `gen_ai.feedback` | span event | **proposed** | One event per report, with the attributes above. |
| `gen_ai.feedback.reports` | counter | **proposed** | By `type`, `category`, `severity` and the guarded `tool.name`. |

## Content capture is on by default

By default the SDK records tool arguments, tool results, prompt arguments and
resource contents on spans, cut to 4000 code points and with credential-like
keys and `Bearer`/`Basic` values redacted. Redaction by key name cannot find
every secret: when the spans leave your own systems, review what your tools
carry, or turn capture off with `capture_content=False` in code,
`OODLE_MCP_CAPTURE_CONTENT=false`, or
`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false`. See
[`spec/mcp/attributes.md`](spec/mcp/attributes.md), section 6, for the
limits and the redaction rules, and [`SECURITY.md`](SECURITY.md) for how to
report a leak.

The tools of each `tools/list` reply go on its span as
`gen_ai.tool.definitions`, with their descriptions and schemas, also when
content capture is off. Turn that off with `capture_tool_definitions=False`
or `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS=false`.

## Where the data goes

The SDK writes through the OpenTelemetry API, so the OpenTelemetry SDK of
your language and its OTLP exporter decide where the data goes: an
OpenTelemetry Collector, [Oodle](https://docs.oodle.ai), or any other OTLP
backend. The usual environment variables apply (`OTEL_SERVICE_NAME`,
`OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_HEADERS`).

## Repository layout

```
spec/        language-neutral contract: attributes, intent, feedback schema,
             propagation rules, golden fixtures shared by all languages,
             the draft upstream proposal
docs/design  the design record
python/      PyPI oodle-sdk
typescript/  npm @oodle-ai/sdk
java/        Maven ai.oodle:oodle-sdk
php/         Composer oodle-ai/sdk
e2e/         cross-language end-to-end test: a client in one language with
             a server in another, over stdio and streamable HTTP, gives
             one trace
```

## Overhead

Each package has a benchmark that calls one tool many times over an
in-memory transport, with and without the SDK, on a tracer provider that
drops every span: `python/benchmarks/overhead.py` and
`typescript/bench/overhead.mjs`. The difference of the medians is the cost
of one span plus the `_meta` rewrite (client) or the listing rewrite
(server), without an exporter. Each benchmark runs plain, server
instrumented, client instrumented and both. Measured on one developer
machine with content capture off:

| Instrumented side | Node | Python |
| --- | --- | --- |
| Server | about 0.01 ms | about 0.17 ms |
| Client | about 0.01 ms | about 0.13 ms |
| Both, in one process | about 0.02 ms | about 0.32 ms |

The design target is 0.2 ms per instrumented side; a deployment instruments
one side per process. With content capture on, Python adds about 0.08 ms
more per side. The numbers are medians of three runs of 3000 calls (Python)
and one run of 10000 calls (Node); run the benchmark on your own machine
before you rely on a number.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
