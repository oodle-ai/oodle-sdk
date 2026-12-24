# oodle-sdk (Python)

OpenTelemetry instrumentation for [Model Context Protocol](https://modelcontextprotocol.io)
servers and clients, with agent intent and agent feedback. Part of the
[Oodle SDK](https://github.com/oodle-ai/oodle-sdk); the TypeScript package
is [`@oodle-ai/sdk`](https://www.npmjs.com/package/@oodle-ai/sdk).

- One `SERVER` span per request and one `CLIENT` span per call, named and
  labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md),
  and the `mcp.*.operation.duration`, `mcp.*.session.duration`,
  `mcp.*.request.size` and `mcp.*.response.size` metrics.
- Trace context from the client to the server in `params._meta`: an agent's
  prompt and every tool call it makes are one trace, also over stdio.
- An optional `intent` argument on each tool (`gen_ai.tool.call.intent`) and
  the `report_bug` and `request_feature` tools (`gen_ai.feedback.*`).
- Works with `mcp` 1.21.1 and later, `mcp` 2.x, and standalone `fastmcp` 2.x
  and 4.x, on Python 3.10 to 3.13. Runtime dependencies: `opentelemetry-api`
  1.30 or later and `opentelemetry-instrumentation` only; the MCP library is
  an extra.

## Install

```bash
pip install "oodle-sdk[mcp]"        # or "oodle-sdk[fastmcp]", or oodle-sdk next to the mcp you have
pip install opentelemetry-sdk opentelemetry-exporter-otlp-proto-http   # export
```

## Quickstart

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

`instrument(server, config=None, *, tracer_provider=None, meter_provider=None,
**options)` takes an `mcp` 2.x `MCPServer`, an `mcp` 1.x `FastMCP` or
low-level `Server`, or a standalone `fastmcp` server. The options are the fields of
`McpConfig`, as keyword arguments or as one `McpConfig`. Without providers
it uses the global ones. It returns the core; `core.tool_span(name, args)`
opens an `execute_tool {name}` span for a host that runs tools behind a
wrapper tool.

A client session: `instrument_client(session, server_url="http://host/mcp")`.
When the session is built through `streamablehttp_client`, the SDK learns the
URL itself. `uninstrument()` removes every patch.

## Zero-code: `opentelemetry-instrument`

The package registers the instrumentor under the entry point `oodle_mcp`, so
`opentelemetry-instrument` traces every server and client in the process
without a code change:

```bash
pip install "oodle-sdk[mcp]" opentelemetry-distro opentelemetry-exporter-otlp-proto-http
OTEL_SERVICE_NAME=weather-mcp OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf \
  opentelemetry-instrument python server.py
```

`OTEL_PYTHON_DISABLED_INSTRUMENTATIONS=oodle_mcp` turns it off. In code,
`McpInstrumentor().instrument(tracer_provider=..., meter_provider=...,
config=McpConfig(...))` does the same. A server that is also instrumented
by hand gets one set of spans, not two.

## Configuration

Code options win over environment variables, which win over defaults, with
one exception: `OODLE_MCP_INTENT=false` and `OODLE_MCP_FEEDBACK=false` turn
the feature off also when code turned it on, so an operator can quiet a
deployment. No environment variable turns a feature on.

| Option | Default | Environment | Meaning |
| --- | --- | --- | --- |
| `capture_content` | `True` | `OODLE_MCP_CAPTURE_CONTENT`, `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` | Record tool arguments, tool results, prompt variables and resource contents on spans. The environment can only turn it off. |
| `capture_tool_definitions` | `True` | `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS` | Record the tools of each `tools/list` reply (descriptions and schemas) on its span as `gen_ai.tool.definitions`. Not turned off by `capture_content`. The tool-size gauges stay on either way. The environment can only turn it off. |
| `max_content_chars` | `4000` | `OODLE_MCP_MAX_CONTENT_CHARS` | Code points kept per content attribute; a longer value ends with `... [cut from N chars]`. |
| `redact_keys` | `()` | | Keys whose values become `[REDACTED]`, added to the built-in list (`password`, `secret`, `token`, `apikey`, `authorization`, `cookie`, ...). |
| `keep_keys` | `()` | | Keys the built-in list must leave as they are (`next_token`, `page_token`). |
| `trace_notifications` | `False` | | Also open a span for each JSON-RPC notification. |
| `augment_instructions` | `True` | | Add a short text to the server instructions that asks the agent to send an intent and to report problems. |
| `intent` | `True` | `OODLE_MCP_INTENT` | The intent argument. `IntentConfig(property="intent", description=..., exclude_tools=frozenset(), recover_from_json_args=())` for the details. The environment can only turn it off, also against code. |
| `feedback` | `True` | `OODLE_MCP_FEEDBACK` | The feedback tools. `FeedbackConfig(report_bug="report_bug", request_feature="request_feature", team=..., report_bug_description=None, request_feature_description=None, empty_report_message=None, bug_hint=True, log_reports=True, on_feedback=None, should_hint=None)` for the details; `report_bug=None` turns one tool off, a `*_description` replaces the tool's description, `empty_report_message` replaces the reply to a bug report that names no tool and no problem (`{tool}` takes the report_bug name). The environment can only turn it off, also against code. |
| `attributes` | `{}` | | Domain attributes added to every span the SDK opens: values that do not change in a process (deployment, region). |
| `attributes_provider` | `None` | | `provider(request: ProviderRequest) -> Mapping`, called once per MCP message before the span starts, in that message's context. `request` gives `method`, `tool_name`, `prompt_name`, `params` (intent removed), `meta`, `client_name`, `client_version`, `session_id` and `headers`. An exception or a bad value never fails the call. |
| `baggage_attributes` | `()` | | Baggage keys copied from the incoming context onto the span. |
| `metric_attributes` | `()` | | The domain keys that also go on the duration and feedback metrics. Empty by default: each value is a new series. |

```python
instrument(
    mcp,
    attributes={"deployment.environment.name": "production"},
    attributes_provider=lambda request: {
        "example.tenant": request.headers.get("x-tenant", "unknown"),
    },
    metric_attributes=["example.tenant"],
    feedback=FeedbackConfig(team="the weather team", on_feedback=store_report),
)
```

A domain key never replaces an attribute the SDK set. Domain attributes go
on the server and client spans, the `execute_tool` helper span, the feedback
span and event, and reach `on_feedback(report)` as `report.attributes`.

## Hosts that run tools behind a wrapper

A host whose agent reaches the real tools through one wrapper tool (a
`call_tool` dispatcher, a code runner) gets one request span named after the
wrapper. The core the `instrument` call returns gives it the rest:

```python
from typing import Any

# On mcp 1.x: from mcp.server.fastmcp.exceptions import ToolError
from mcp.server.mcpserver.exceptions import ToolError
from mcp.types import TextContent

core = instrument(mcp, feedback=FeedbackConfig(team="the weather team"))


@mcp.tool()
def call_tool(tool: str, args: dict) -> Any:
    # An intent the agent put inside the nested arguments.
    intent = core.intent.take(tool, args)
    if intent:
        core.set_intent(intent)
    # A feedback tool reached through the wrapper: the same span, counter,
    # log line and hook as a direct call. The wrapper maps the SDK's reply to
    # its own return type: the content items pass through, and a refusal
    # becomes the library's tool error, so the agent sees isError either way.
    if tool in core.feedback.tool_names():
        result = core.record_feedback(tool, args)
        if result.get("isError"):
            raise ToolError(result["content"][0]["text"])
        return [TextContent(**item) for item in result["content"]]
    with core.tool_span(tool, args) as run:  # one execute_tool span per real tool
        try:
            result = run_tool(tool, args)
        except ToolFailed as exc:
            run.set_error(type(exc).__name__, str(exc))
            return {"error": str(exc)}
        run.set_result(result)
        return result
```

`oodle_sdk.semconv` names every attribute, event and metric the SDK records
(`GEN_AI_TOOL_CALL_INTENT`, `ERROR_TYPE`, `TOOL_ERROR` (`_OTHER`),
`EVENT_GEN_AI_FEEDBACK`, ...), so a host that reads or writes them imports
them from one place.

A host with several servers in one process instruments each one. A server
whose listing must stay exactly as it is (a code runner whose scripts reach
the feedback tools through another server) gets `feedback=False`; a server
whose own instructions already ask for an intent and for reports gets
`augment_instructions=False`. With intent on, every listed tool without the
property gains it, about 60 characters per tool; a host with a token budget
names the tools that keep their schema in
`IntentConfig(exclude_tools={"ping", "health"})`.

## Attributes

The contract is
[`spec/mcp/attributes.md`](https://github.com/oodle-ai/oodle-sdk/blob/main/spec/mcp/attributes.md).
**Proposed** names have no convention yet
([draft proposal](https://github.com/oodle-ai/oodle-sdk/blob/main/spec/upstream/semconv-proposal.md));
they are all in `oodle_sdk.semconv`, so an upstream rename is one change.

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
seconds, semconv) and `gen_ai.feedback.reports` (counter, proposed). A tool
or prompt name the server did not register becomes `_OTHER` on a metric.

## Content capture is on by default

The SDK records tool arguments, tool results, prompt arguments and resource
contents on spans, cut to `max_content_chars` and with credential-like keys
and `Bearer`/`Basic` values redacted. Redaction by key name cannot find every
secret: when the spans leave your own systems, review what your tools carry,
or turn capture off with `McpConfig(capture_content=False)`,
`OODLE_MCP_CAPTURE_CONTENT=false` or
`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false`.

## Logging

One INFO line per feedback report on the logger `oodle_sdk.mcp.feedback`
(`log_reports=False` turns it off), and WARNING lines about configuration
faults and skipped messages on `oodle_sdk.mcp`, at most one per minute.

## Develop

```
cd python
uv sync
uv run pytest
uv run ruff check . && uv run ruff format --check .
uv run mypy && uv run pyright
```

The fixture tests read `../spec/fixtures/*.json`; change a fixture before you
change behaviour. The live tests in `tests/live` need an MCP library and skip
without one: `uv run --with "mcp>=2" python -m pytest tests/live`, or
`--with "mcp<2"`, or `--with "fastmcp>=2,<3"` (`python -m pytest`, because a
bare `pytest` script can run in the project environment without the
`--with` package and skip every test). `uv run --with "mcp<2" python
benchmarks/overhead.py` measures the latency the SDK adds to one tool call.
Each library generation gives one SERVER span per request and one CLIENT span
per call: the SDK replaces the span middleware of `mcp` 2.x, turns the client
span of its dispatcher into a no-op, and sets `fastmcp` 4's `telemetry_mode`
to `off`.

## License

Apache License 2.0.
