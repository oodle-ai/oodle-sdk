# The contract

This directory is the language-neutral contract of the Oodle SDK. The Python
and TypeScript packages implement it and test against the same files.

| File | What it fixes |
| --- | --- |
| [`mcp/attributes.md`](mcp/attributes.md) | Every span and metric attribute: its requirement level, its type, its source (`semconv` or `proposed`) and where the value comes from. Status and `error.type` mapping. Content capture, limits and redaction. Domain attributes. The cardinality guard. The proposed-names table. |
| [`mcp/intent.md`](mcp/intent.md) | The `intent` argument: how it enters the tool schemas, how it leaves the arguments, where it is recorded. |
| [`mcp/feedback.schema.json`](mcp/feedback.schema.json) | The `report_bug` and `request_feature` input schemas as the server lists them, the report that the `on_feedback` hook and the log line carry, and the reply. |
| [`mcp/propagation.md`](mcp/propagation.md) | The nine trace-context rules, P1 to P9. Each has one test in each language. |
| [`fixtures/`](fixtures/) | Golden JSON-RPC exchanges with the spans, metric points, rewritten messages and hook calls each must give. [`fixtures/README.md`](fixtures/README.md) defines the format and the harness contract. |
| [`upstream/semconv-proposal.md`](upstream/semconv-proposal.md) | The draft issue for the OpenTelemetry GenAI conventions that proposes the names marked `proposed`. Not filed; a maintainer decides. |

## How the parts fit

```mermaid
flowchart LR
  C["MCP client"] -->|"JSON-RPC + params._meta traceparent"| T["transport (stdio, streamable HTTP)"]
  T --> H["library dispatch hook"]
  H --> CORE["SDK core: parent choice, span, intent removal, feedback tools, domain attributes, metrics"]
  CORE --> HANDLER["tool, prompt, resource handler"]
  CORE -->|"OpenTelemetry API"| OTEL["TracerProvider and MeterProvider of the application"]
```

The **core** is pure: it takes a request and transport facts, gives the request
the handler sees and starts a span; it takes the reply, gives the reply the
client sees and ends the span. The fixtures exercise the core. The library
hooks (one per MCP library version) only feed the core; the version matrix
tests them.

## Versions this contract follows

- OpenTelemetry GenAI semantic conventions for MCP,
  `open-telemetry/semantic-conventions-genai` `docs/gen-ai/mcp.md` at commit
  `398396e1` (2026-12-08, `main` after tag `v0.1.0`). The change after
  `v0.1.0` that the SDK follows: `error.type` is `_OTHER`, not `tool_error`,
  for a `tools/call` result with `isError: true`.
- MCP specification revisions `2025-06-18`, `2025-11-25` and `2026-07-28`
  (the `_meta` keys `io.modelcontextprotocol/protocolVersion` and
  `io.modelcontextprotocol/clientInfo`).
- W3C Trace Context and W3C Baggage, as written by the configured
  OpenTelemetry propagator.

## Change process

A behaviour change starts here: edit the document, add or change a fixture,
run `uv run spec/tools/validate_fixtures.py`, then change both packages in the
same pull request or in linked pull requests that land together.
