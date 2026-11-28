# Oodle MCP Observability: design

Status: approved scope, 2026-11-28. Decisions: public repo `oodle-ai/oodle-sdk`, Apache-2.0, PyPI `oodle-sdk` and npm `@oodle-ai/sdk`, content capture on by default, the goal asks before each first publish.

This file is the design record. The contract that implements it is in [`spec/`](../../spec/README.md); where this document gives a direction, `spec/` gives the exact names, texts and values. A change to a decision here needs a reason in the pull request.

## 1. Goal

Give MCP server authors one open-source SDK (TypeScript and Python) that:

1. Attaches to an MCP server with one call, or with no code change under OpenTelemetry auto-instrumentation.
2. Sends traces and metrics through the OpenTelemetry API only, so any OTLP backend gets the data (Oodle first).
3. Adds agent **intent** on each tool call and agent **feedback** (`report_bug`, `request_feature`). Both are on by default and each one can be turned off.
4. Propagates trace context correctly from client to server through `params._meta`, on every transport.
5. Replaces groot's own MCP tracing, intent and feedback code.

MCP is the first module. Agent observability (LLM calls, agent runs) comes later, in the same packages, as a sibling module.

Non-goals for v1: an Oodle UI for MCP analytics (it can read the same spans later), session replay for agents, MCP Tasks (`tasks/*`).

## 2. Repository and packages

One new public repository, `oodle-ai/oodle-sdk`, license **Apache-2.0** (the same as `@oodle-ai/rum` and OpenTelemetry; it includes a patent grant).

```
oodle-sdk/
  LICENSE  NOTICE  README.md  CONTRIBUTING.md  SECURITY.md  CHANGELOG.md
  spec/                     language-neutral contract
    mcp/attributes.md       every span and metric attribute, with its source
    mcp/feedback.schema.json, mcp/intent.md
    fixtures/               golden JSON-RPC exchanges and the spans they must give
  python/                   PyPI: oodle-sdk     import: oodle_sdk
    src/oodle_sdk/
      _core/                config, limits, redaction, semconv constants
      mcp/                  instrumentor, server, client, intent, feedback, propagation
      otlp.py               optional: configure() for OTLP export to Oodle
  typescript/               npm: @oodle-ai/sdk  (subpath exports)
    src/core/  src/mcp/  src/otlp/
  examples/                 py-fastmcp, py-lowlevel, ts-v1, ts-v2, cross-language
  .github/workflows/        lint, type check, test matrix, release
```

- One package per language. MCP is a module (`oodle_sdk.mcp`, `@oodle-ai/sdk/mcp`), not its own package or repository. The later agent module goes beside it.
- Runtime dependencies are only the OpenTelemetry **API** and the instrumentation base (`opentelemetry-api`, `opentelemetry-instrumentation`; `@opentelemetry/api`, `@opentelemetry/instrumentation`). The MCP library is an optional peer (`oodle-sdk[mcp]`, an npm peer dependency). The SDK never creates a TracerProvider or a MeterProvider by itself.
- `oodle-sdk[otlp]` / `@oodle-ai/sdk/otlp` gives an optional `configure(endpoint, api_key)` that sets up OTLP trace and metric export to Oodle, for users with no OpenTelemetry setup.
- The PyPI name `oodle` belongs to another project, so the Python distribution is `oodle-sdk`. The npm scope `@oodle-ai` is ours.

## 3. How it attaches

| | Python | TypeScript |
|---|---|---|
| Manual, one call | `oodle_sdk.mcp.instrument(server, intent=..., feedback=...)` for the `mcp` low-level `Server`, `FastMCP` (mcp 1.x), `MCPServer` (mcp 2.x) and standalone `fastmcp` | `instrumentMcpServer(server, opts)` for `McpServer` and `Server` (SDK v1 and v2 packages); `instrumentMcpClient(client)` |
| Auto | `McpInstrumentor` (a `BaseInstrumentor`), entry point `oodle_mcp`, so `opentelemetry-instrument` loads it. `OTEL_PYTHON_DISABLED_INSTRUMENTATIONS=oodle_mcp` turns it off | `OodleMcpInstrumentation` (an `InstrumentationBase`) for `registerInstrumentations` and `NodeSDK({instrumentations})`; `--import @oodle-ai/sdk/mcp/register` for ESM |
| Client | `instrument_client(session)`; the instrumentor also patches `ClientSession` | the instrumentation patches `Client`; a manual wrapper too |

Hook points: the MCP library's request dispatch (one span for each JSON-RPC message, also inside a batch, on every transport), not the HTTP body. The private methods differ by library version, so CI runs a version matrix (section 8). Every patch is idempotent: a server that is wrapped twice gets one set of spans.

Configuration: code options first, then environment variables (`OODLE_MCP_INTENT`, `OODLE_MCP_FEEDBACK`), then defaults. Content capture (tool arguments, results, prompt arguments, resource contents) is **on by default** (decided 2026-11-28; Braintrust does the same). `capture_content=False` in code, or `OODLE_MCP_CAPTURE_CONTENT=false`, turns it off. An explicit `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false` also turns it off, so a user who set the standard OpenTelemetry switch gets what they asked for. The README must say clearly that the default records tool data in traces.

## 4. Traces

Follow the OpenTelemetry GenAI MCP conventions (`open-telemetry/semantic-conventions-genai`, `docs/gen-ai/mcp.md`).

Server span, kind SERVER, name `{mcp.method.name} {target}`, where target is the tool or prompt name (never the resource URI by default):

- `mcp.method.name`, `jsonrpc.request.id`, `mcp.protocol.version`, `mcp.session.id` (when the transport has one), `gen_ai.operation.name` (`execute_tool`), `gen_ai.tool.name`, `gen_ai.prompt.name`, `mcp.resource.uri` (Opt-In), `network.transport`, `network.protocol.name/version`, `client.address` (on HTTP: first `X-Forwarded-For` hop, else first `Forwarded` `for=`, else the peer address), `user_agent.original`.
- `mcp.client.name/version`: from `initialize`, from `_meta["io.modelcontextprotocol/clientInfo"]` (2026-07-28), or from the User-Agent when neither exists (groot does this today).
- Errors: a JSON-RPC error gives `rpc.status_code` and `error.type` = the code. The codes that mean a bad request (-32700, -32600, -32601, -32602, -32002) keep status UNSET. A tool result with `isError: true` gives `error.type=tool_error` and status ERROR with the first text. An exception that reaches the SDK itself gives the exception class name; this happens on the `execute_tool` helper span, because every supported library turns a tool exception into an `isError` result before the dispatch hook sees it, so the request span shows `tool_error`.
- With content capture on (the default): `gen_ai.tool.call.arguments` and `gen_ai.tool.call.result`, cut to a configurable limit (default 4000 characters), with credential-like keys and binary content redacted (`keep_keys` spares named keys such as pagination tokens). The same rules run on the arguments text of a bug report.
- Notifications: a span for each incoming and outgoing notification is optional (off by default, to keep traces small).

Client span, kind CLIENT: the same name and attributes, plus `server.address` and `server.port` on HTTP.

If an outer GenAI instrumentation already has an `execute_tool` span open for the same tool, the SDK adds its attributes to that span and does not open another one (the conventions ask for this).

## 4a. Attribute names (decided 2026-11-28: no `oodle.*` names in the SDK)

Rule, from the OpenTelemetry naming guide (`semantic-conventions/docs/general/naming.md`): use an existing semantic-convention name when one fits. When no name exists and the concept is useful outside one company, propose it upstream. The SDK uses the proposed name and keeps every proposed name in one constants module, marked `proposed`, so a rename upstream is one change. Agent intent and agent feedback apply to every MCP server and to the later agent module, so they go in the `gen_ai` namespace, not under `oodle.` or `mcp.`.

| Today in groot | SDK name | Source |
|---|---|---|
| `oodle.tool.intent` | `gen_ai.tool.call.intent` | proposed, beside `gen_ai.tool.call.arguments` |
| `oodle.feedback.kind` (`bug`, `feature`) | `gen_ai.feedback.type` (`bug`, `feature_request`) | proposed |
| `oodle.feedback.id` | `gen_ai.feedback.id` | proposed |
| `oodle.feedback.category` | `gen_ai.feedback.category` | proposed |
| `oodle.feedback.severity` | `gen_ai.feedback.severity` | proposed |
| `oodle.feedback.summary`, `.actual`, `.expected`, `.workaround`, `.proposal` | `gen_ai.feedback.summary`, `.actual`, `.expected`, `.workaround`, `.proposal` | proposed |
| `oodle.feedback.goal` | `gen_ai.tool.call.intent` on the feedback span | same concept as intent, so one name |
| `oodle.feedback.tool_name` (the tool the report is about) | `gen_ai.feedback.tool.name` | proposed; `gen_ai.tool.name` on this span is `report_bug` |
| `oodle.feedback.arguments` | `gen_ai.feedback.tool.call.arguments` | proposed |
| `oodle.feedback.model` | `gen_ai.feedback.model` | proposed; not `gen_ai.request.model`, because a span with that name looks like an LLM call to GenAI views |
| `oodle.feedback.client` | `mcp.client.name` (already on the span) | existing; the copy goes |
| `tool.result_preview` | `gen_ai.tool.call.result` | existing; the copy goes |
| `rpc.response.status_code` | `rpc.status_code` | existing |
| metric `oodle.mcp.feedback.reports` | `gen_ai.feedback.reports` (counter: `gen_ai.feedback.type`, `.category`, `.severity`, `gen_ai.feedback.tool.name`) | proposed |
| metric `oodle.mcp.tool.intent.calls` | dropped; count spans that have `gen_ai.tool.call.intent` | |

A report also goes out as a span event named `gen_ai.feedback`, with the same attributes, for backends that read events and not span attributes.

Out of scope for the SDK: `oodle.instance`, `oodle.user` and `oodle.query.source`. They are Oodle tenant and caller attributes that Go and Python services share. Groot keeps adding them. A vendor prefix is the correct form for them.

Upstream: the goal drafts an issue for `open-telemetry/semantic-conventions-genai` that proposes `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group, with the PostHog and Braintrust intent and feedback patterns as prior art. Gaurav files it or approves it before it is filed.

Migration of readers (in the groot PR, section 9): the Production error sweep automation, the team memory note `oodle-mcp.md`, and any saved queries move from `span::oodle.feedback.kind = bug` to `span::gen_ai.feedback.type = bug`. us1, ap1 and eu1 get the new groot at different times, so the sweep queries both names until all three regions run it, and then drops the old name. Groot does not send both names.

## 4b. Domain attributes (decided 2026-11-28)

A server author can add attributes of their own business domain (tenant, customer, plan, caller role) to the data the SDK makes. The SDK does not know these names; the author gives them. Groot uses this for `oodle.instance`, `oodle.query.source` and `user.email`.

Options (same names in both languages, `camelCase` in TypeScript):

- `attributes`: a static map, added to every span the SDK opens. For values that do not change per process (deployment, region).
- `attributes_provider(request) -> map`: called once for each MCP message, before the server span starts, so that samplers see the values. `request` gives the MCP method, the tool or prompt name, `params` (without the intent value), `_meta`, the client info, the session id, and on HTTP transports the request headers. It runs in the context of that message, so context variables that the server's own middleware set are visible. An exception or a slow provider must not fail the call: the SDK logs the exception once per minute, skips the attributes and continues. A value that is not a valid attribute type is dropped.
- `baggage_attributes`: a list of baggage keys. The SDK copies each one from the extracted context onto the span. This lets a client or a gateway send `tenant=...` once, and every server span in the trace gets it.
- `metric_attributes`: an allowlist of domain keys that also go on the duration and feedback metrics. It is empty by default, because each value is a new series. A key on this list must have a small set of values (for example a tenant id, never a user email).

Where the values go:

| Signal | Gets domain attributes |
|---|---|
| server span (`tools/call x`) | yes |
| `execute_tool` helper span and spans the handler opens through the SDK helper | yes (copied from the request) |
| feedback span attributes and the `gen_ai.feedback` event | yes |
| `on_feedback(report)` hook | yes, as `report.attributes` |
| client span | yes, with `attributes` and an `attributes_provider` that gets the outgoing request |
| metrics | only the keys in `metric_attributes` |

Rules: a domain attribute never replaces a semantic-convention attribute that the SDK set (the SDK value wins, and the SDK logs a warning once). The SDK names no domain key. Its tests use `example.tenant` and `example.user`.

Groot (section 9) sets:

- `attributes_provider` that reads its context variables (`_req_instance`, `_req_user_email`, `_req_query_source`) and gives `oodle.instance`, `user.email`, `oodle.query.source`. This replaces `_annotate_current_span` for MCP spans and the `oodle.instance` attribute that codemode/server.py sets by hand.
- `metric_attributes=["oodle.instance"]`, so `mcp_server_operation_duration_seconds` and the feedback counter can be split by instance, as groot's own counter is now. The Grafana dashboard for MCP gets panels by instance for: calls and error rate per tool, p50/p95 duration per tool, intent share, and feedback reports by type and tool.

## 5. Trace context propagation

These are the rules. The test suite must prove each one.

1. **Client inject.** Each outgoing request and notification gets the context of the client span in `params._meta`. The **configured global propagator** writes it (W3C trace context and baggage by default, so `traceparent`, `tracestate` and `baggage`, unprefixed per SEP-414). Keys that the caller already put in `_meta` stay.
2. **Server parent order.** (a) The context from `params._meta`. (b) The context extracted from the HTTP request headers of that message (streamable HTTP and SSE). (c) The ambient context. When (a) is the parent, the span links the HTTP context (the conventions say to link the current ambient context).
3. **No stale parent.** On a stateful streamable HTTP server, the session runs in a task that the first request started, so its ambient context is the span of the first request. The SDK must read (b) from the message's own request and must not trust (c) there: a message with neither (a) nor (b) on a stateful session (the transport has a session id) is a new root, and (a) does not link (c). A test sends two requests on one session and checks for two different parents, and a third without any context for a new root.
4. **Inside the handler**, the server span is current. Spans that the handler makes are its children. Outgoing HTTP calls from `requests`, `httpx` and `fetch`/`undici` auto-instrumentation are its children too and carry its `traceparent` downstream. This also holds for work on worker threads (`asyncio.to_thread`) and in TS async continuations.
5. The context is detached after each message. Concurrent requests never see each other's context.
6. An invalid `traceparent` is ignored (fall back to (b), then (c)). An unsampled parent gives an unsampled span under a ParentBased sampler.
7. Baggage from `_meta` is in the handler's context.
8. stdio: use (a), else start a new root. There is no HTTP context to link.
9. Cross-language: a TypeScript client with a Python server, and the other way round, give one trace id, with the client span as the parent.

## 6. Metrics

The OpenTelemetry Meter API, with names from the conventions and their advisory bucket boundaries `[0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 120, 300]`:

- `mcp.server.operation.duration` and `mcp.client.operation.duration` (histogram, s): `mcp.method.name`, `gen_ai.tool.name`, `gen_ai.prompt.name`, `error.type`, `rpc.status_code`, `mcp.protocol.version`, `network.transport`.
- `mcp.server.session.duration` and `mcp.client.session.duration` for stateful sessions.
- Proposed: `gen_ai.feedback.reports` (counter, section 4a).

Cardinality guard: a method outside the MCP method set becomes `_OTHER`, and so does a tool or prompt name that the server did not register. A client can send any text there.

## 7. Intent and feedback

### Intent (on by default)

- On `tools/list`, add an optional string property to each tool's `inputSchema` (named `intent`, configurable). It is not in `required` and has a short description. A tool that already has that property, and the tools in `exclude_tools`, do not change. The feedback tools are always excluded, because they have their own `goal` field.
- On `tools/call`, take the value out of `arguments` before the library validates them, so the handler and its schema never see it. It goes on the request span (and on the current `execute_tool` span) as **`gen_ai.tool.call.intent`** (section 4a).
- `recover_from_json_args` (empty by default; groot sets `("input_json", "input")`): take an intent that the agent put inside a JSON string argument, as groot's `_pop_nested_intent` does.
- No length limit at validation, because a long intent must not fail a call. The span value is cut to the attribute limit.
- Optional text added to the server instructions (`augment_instructions`, on by default) that tells the agent to send an intent and to report problems.

### Feedback (on by default)

- Two tools, with groot's current lenient schemas: `report_bug` (tool_name, summary, goal, actual; optional expected, arguments, workaround, category, severity, model) and `request_feature` (summary, goal, proposal; optional workaround, tool_name, kind, severity, model). An unknown category or severity maps to a default, so a report is never refused.
- Each tool can be turned off or renamed. The SDK lists both on every `tools/list`, after any filter the server applies, so an agent never has to search for them.
- A report goes to: the span attributes `gen_ai.feedback.*` (section 4a), a `gen_ai.feedback` span event, the `gen_ai.feedback.reports` counter, a JSON log line on the `oodle_sdk.mcp.feedback` logger, and an `on_feedback(report)` hook. The reply holds `report_id` and a "continue the task" message.
- Bug hint (on by default when feedback is on): a result with `isError: true` gets one more text item that names `report_bug`. A hook (`should_hint(result)`) lets a server add the hint to other failures.

Names: see section 4a. The sweep moves to the new names in the groot PR.

## 8. Testing

- Unit: attribute mapping, error classification, intent schema injection and removal, feedback validation, redaction, limits.
- Golden fixtures in `spec/fixtures/`, shared by both languages: each one is a JSON-RPC exchange and the spans and metric points that it must give. The fixtures run through the pure core of the SDK (parent choice, span, intent removal, feedback tools, listing rewrite, metrics, domain attributes), not through a live MCP library, so they stay true across library versions; the version matrix proves that each library hook feeds the core.
- Propagation suite: every rule in section 5, with an in-memory span exporter.
- Library matrix: Python `mcp` (lowest supported 1.x, latest 1.x, 2.x) and standalone `fastmcp` (2.x and latest), on Python 3.10 to 3.13. TS `@modelcontextprotocol/sdk` (lowest supported 1.x and latest) and `@modelcontextprotocol/server`/`client` 2.x, as CJS and ESM, on Node 20, 22 and 24. Transports: stdio, streamable HTTP stateless and stateful, with JSON and SSE replies.
- Auto-instrumentation: `opentelemetry-instrument` e2e (Python), `NodeSDK` and `--import` e2e (TS). No duplicate spans when the SDK is also called by hand. No duplicates when OpenLLMetry's `opentelemetry-instrumentation-mcp` is installed (detect it and warn).
- Cross-language e2e (section 5, rule 9).
- Export e2e: send to an Oodle dev instance over OTLP and read the traces and metrics back through the API.
- Overhead benchmark: the latency added to each tool call (target: under 0.2 ms p50 with content capture off).

## 9. Groot migration

Replace, in `src/py/groot`:

| Today | After |
|---|---|
| `McpRequestTraceMiddleware` (ASGI; reads the HTTP body; sees only the first message of a batch) | SDK server instrumentation on `mcp_server` and `code_mode_server` |
| `mcp_server_operation_duration_seconds` (prometheus_client) | `mcp.server.operation.duration` through an OpenTelemetry MeterProvider with the Prometheus exporter on groot's registry. Keep the exported name and labels, or update the dashboards in the same PR |
| `INTENT_ARGUMENT`, the intent parameter in `_make_tool_fn`, `_pop_nested_intent` | SDK intent with `exclude_tools={"register_session"}` and `recover_from_json_args=("input_json","input")` |
| The MCP path of `ReportBugTool` and `RequestFeatureTool` | SDK feedback tools. `on_feedback` keeps groot's log line, `groot_mcp_agent_feedback_total` and its instance label. The LangChain tools for ADK call the same record function |
| `REPORT_BUG_HINT` on errors | SDK bug hint, plus groot's `should_hint` for backend-failure text |
| `rpc.response.status_code` | `rpc.status_code` (the conventions renamed it); check the saved queries |

Keep in groot: the `execute_tool` span for tool runs inside `call_tool` and code mode (the SDK gives a helper for this span), the role checks, `OodleContextMiddleware`, `_annotate_current_span`.

Gates for the groot PR: all of `test_mcp_request_trace.py` and the intent and feedback cases of `test_mcp_fastmcp.py` pass, or move with the same assertions. `benchmarks/mcp_tokens` shows no listing growth. Staging shows the same spans with the section 4a names and continuous metric series. The updated bug sweep finds a test report in staging.

## 10. Phases

0. Decisions (repository, names, license, publishing): human.
1. `spec/` and this design in the repository; independent review.
2. Python module, tests, matrix CI.
3. TypeScript module, tests, matrix CI.
4. Cross-language and export e2e; overhead benchmark.
5. Release 0.1.0 (PyPI trusted publishing, npm provenance): the human approves.
6. Groot migration PR; staging check.
7. Docs page in oodle-docs-site and the READMEs.

Each phase ends with a PR that a separate reviewer session reviews (backend-pr-review, reviewing-tests) before the next phase starts.

## 11. Comparison that informs the scope

| | Datadog | Braintrust | PostHog | Oodle SDK |
|---|---|---|---|---|
| Server tracing | Py, Go, JS | TS, Py | TS, Py, Go, Ruby, Rust (events, not spans) | TS, Py |
| Client tracing and `_meta` propagation | Py, JS | Py (TS manual) | no | TS, Py |
| Vendor-neutral OTel export | no (ddtrace) | partial | no | yes, API only |
| Intent | opt-in | manual pattern | on by default | on by default |
| Feedback tools | no | manual pattern | `get_more_tools` | on by default |
| OTel metrics | no | no | no | yes, convention names |
