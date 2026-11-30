# Oodle SDK

Open-source OpenTelemetry instrumentation from [Oodle](https://oodle.ai).

The first module is MCP observability: traces and metrics for
[Model Context Protocol](https://modelcontextprotocol.io) servers and clients,
in TypeScript (`@oodle-ai/sdk/mcp`) and Python (`oodle_sdk.mcp`), plus agent
**intent** on each tool call and agent **feedback** tools (`report_bug`,
`request_feature`). It sends data through the OpenTelemetry API, so any OTLP
backend can receive it. A module for agent observability will follow.

> **Status: in development.** No package is published yet. The
> language-neutral contract is in [`spec/`](spec/) and the design is in
> [`docs/design/mcp.md`](docs/design/mcp.md). The Python and TypeScript
> packages follow.

| Language | Package | Import |
| --- | --- | --- |
| Python | PyPI `oodle-sdk` | `oodle_sdk.mcp` |
| TypeScript | npm `@oodle-ai/sdk` | `@oodle-ai/sdk/mcp` |

## What it does

- One span for each JSON-RPC request, on every transport (stdio, streamable
  HTTP), named and labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md).
- Metrics `mcp.server.operation.duration`, `mcp.client.operation.duration`,
  `mcp.server.session.duration` and `mcp.client.session.duration`.
- Trace context from the client to the server through `params._meta`, so an
  agent prompt and every tool call it makes are one trace.
- An optional `intent` argument on each tool, recorded as
  `gen_ai.tool.call.intent`.
- `report_bug` and `request_feature` tools that an agent can call when a tool
  fails it, recorded as `gen_ai.feedback.*` span attributes, a `gen_ai.feedback`
  span event, a `gen_ai.feedback.reports` counter, a log line and an
  `on_feedback` hook.
- Domain attributes: the server author adds tenant, plan or caller attributes
  of their own to every span, and chooses which of them also go on metrics.
- Works with OpenTelemetry auto-instrumentation (`opentelemetry-instrument`,
  `NodeSDK`, `--import`) or with one manual call.

The SDK depends on the OpenTelemetry **API** only. It never creates a tracer
or meter provider. It records no vendor-prefixed attribute: names come from
the semantic conventions, or are proposed upstream and marked so
([`spec/mcp/attributes.md`](spec/mcp/attributes.md), section 11).

## Content capture is on by default

By default the SDK records tool arguments, tool results, prompt arguments and
resource contents on spans, cut to a limit and with credential-like keys
redacted. Set `capture_content=False` in code, or
`OODLE_MCP_CAPTURE_CONTENT=false`, or
`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false`, to turn it off.
See [`spec/mcp/attributes.md`](spec/mcp/attributes.md) for the limits and the
redaction rules.

## Repository layout

```
spec/        language-neutral contract: attributes, intent, feedback schema,
             propagation rules, golden fixtures shared by both languages,
             the draft upstream proposal
docs/design  the design record
python/      PyPI oodle-sdk
typescript/  npm @oodle-ai/sdk
e2e/         cross-language end-to-end test: a client in one language with
             a server in the other, over stdio and streamable HTTP, gives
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
