# Oodle MCP Observability: design

Status: approved scope, 2026-11-28. Decisions: public repo `oodle-ai/oodle-sdk`, Apache-2.0, PyPI `oodle-sdk` and npm `@oodle-ai/sdk`, content capture on by default, the goal asks before each first publish.

This file is the design record. The contract that implements it is in [`spec/`](../../spec/README.md); where this document gives a direction, `spec/` gives the exact names, texts and values. A change to a decision here needs a reason in the pull request.

## 1. Goal

Give MCP server authors one open-source SDK (TypeScript, Python, Java and PHP) that:

1. Attaches to an MCP server with one call, or with no code change under OpenTelemetry auto-instrumentation.
2. Sends traces and metrics through the OpenTelemetry API only, so any OTLP backend gets the data (Oodle first).
3. Adds agent **intent** on each tool call and agent **feedback** (`report_bug`, `request_feature`). Both are on by default and each one can be turned off.
4. Propagates trace context correctly from client to server through `params._meta`, on every transport.
5. Lets a host application that has its own MCP tracing, intent and feedback code replace it with the SDK.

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
  java/                     Maven: ai.oodle:oodle-sdk  package: ai.oodle.sdk.mcp
  php/                      Composer: oodle-ai/sdk  namespace: Oodle\Sdk\Mcp
  examples/                 py-fastmcp, py-lowlevel, ts-v1, ts-v2, cross-language
  .github/workflows/        lint, type check, test matrix, release
```

- One package per language. MCP is a module (`oodle_sdk.mcp`, `@oodle-ai/sdk/mcp`), not its own package or repository. The later agent module goes beside it.
- Runtime dependencies are only the OpenTelemetry **API** and the instrumentation base (`opentelemetry-api`, `opentelemetry-instrumentation`; `@opentelemetry/api`, `@opentelemetry/instrumentation`). The TypeScript package also depends on `require-in-the-middle`: `@modelcontextprotocol/sdk` 1.x has no package root export, the shared `require` hook of the instrumentation base resolves the root and skips the package, so the instrumentation installs a hook of its own for the two files that export `Server` and `Client`. The MCP library is an optional peer (`oodle-sdk[mcp]`, an npm peer dependency). The SDK never creates a TracerProvider or a MeterProvider by itself.
- `oodle-sdk[otlp]` / `@oodle-ai/sdk/otlp` gives an optional `configure(endpoint, api_key)` that sets up OTLP trace and metric export to Oodle, for users with no OpenTelemetry setup.
- The PyPI name `oodle` belongs to another project, so the Python distribution is `oodle-sdk`. The npm scope `@oodle-ai` is ours.

## 3. How it attaches

| | Python | TypeScript |
|---|---|---|
| Manual, one call | `oodle_sdk.mcp.instrument(server, intent=..., feedback=...)` for the `mcp` low-level `Server`, `FastMCP` (mcp 1.x), `MCPServer` (mcp 2.x) and standalone `fastmcp` | `instrumentMcpServer(server, opts)` for `McpServer` and `Server` (SDK v1 and v2 packages); `instrumentMcpClient(client)` |
| Auto | `McpInstrumentor` (a `BaseInstrumentor`), entry point `oodle_mcp`, so `opentelemetry-instrument` loads it. `OTEL_PYTHON_DISABLED_INSTRUMENTATIONS=oodle_mcp` turns it off | `OodleMcpInstrumentation` (an `InstrumentationBase`) for `registerInstrumentations` and `NodeSDK({instrumentations})`; `--import @oodle-ai/sdk/mcp/register` for ESM |
| Client | `instrument_client(session)`; the instrumentor also patches `ClientSession` | the instrumentation patches `Client`; a manual wrapper too |

Java (added later, for the MCP Java SDK 2.2 and later): `OodleMcp.instrument(...)` wraps the object the library hands messages to and gives back an object of the same type; `OodleMcp.instrumentClient(transport)` wraps a client transport. There is no zero-code mode yet: the Java SDK has no plugin point that a library can use without a Java agent, and a Java agent is a separate artifact with its own release process. The Java package depends on `opentelemetry-api` only (there is no instrumentation base to share); `mcp-core` and the servlet API are optional.

Where the Java SDK is hooked (from reading the library at 2.2.1):

- The 2025-11-25 API (`io.modelcontextprotocol.server`): the transport provider. stdio and SSE: a wrapper of `McpServerTransportProvider` that wraps each `McpServerSession` (inbound) and the session's transport (the reply). Streamable HTTP: a wrapper of `McpStreamableServerTransportProvider` that wraps the request handlers of the session factory; the handler map is a private field, read by reflection, and a fault there leaves the server untraced, never broken. Stateless HTTP: a wrapper of `McpStatelessServerTransport` around the `McpStatelessServerHandler`.
- The 2026-07-28 API (`io.modelcontextprotocol.modern`): a decorator of `McpRequestManager`, the object every modern transport calls.
- Clients of both APIs: a wrapper of the client transport (`sendMessage` for the request, the inbound handler for the reply).
- The handler context: a Reactor schedule hook carries the OpenTelemetry context to the thread that runs a synchronous handler. `OodleMcpServlet.contextExtractor()` puts the HTTP request (headers, peer, protocol) of each message in the transport context, for rule 2b.

PHP (added later, for the MCP PHP SDK `mcp/sdk` 0.10 and later): `OodleMcp::instrument($builder)` attaches to the server builder before `build()` and returns the hook; `OodleMcp::instrumentClient($transport)` wraps a client transport. The package depends on `open-telemetry/api` only; `mcp/sdk` is a suggested package, and `conflict` refuses the releases before 0.10, which have no event dispatcher or fiber context to attach to. There is no zero-code mode yet: OpenTelemetry PHP auto-instrumentation needs the `opentelemetry` extension, and the builder calls already give one-call setup. The library records no spans of its own, so nothing is turned off. Packagist reads a Git repository with `composer.json` at its root and Composer refuses a prefixed tag such as `php-v0.1.0`, so the release copies `php/` (with its history, `git subtree split`) to the read-only repository `oodle-ai/oodle-sdk-php` and tags the copy `vX.Y.Z` (decided 2026-12-23). The other way, a root `composer.json`, would need plain `vX.Y.Z` tags for PHP alone in a repository of four packages, and every PHP install would download the other languages.

Where the PHP SDK is hooked (from reading the library at 0.10.0):

- The server: the builder's extension points, no patch. An `EventDispatcher` (it calls the host's dispatcher after the SDK) gets `RequestEvent` (the span starts, the intent leaves the request through `setRequest`), `ResponseEvent` (the reply is rewritten through `setResponse`), `ErrorEvent` and `NotificationEvent`. A `FiberContext` (it wraps the host's one) runs each handler with the server span current. A request handler answers `report_bug` and `request_feature`, and a loader gives the cardinality guard the live registry. The builder keeps the host's dispatcher and fiber context in private properties; the SDK reads them by reflection, and a second `instrument` call finds its own dispatcher there and changes nothing.
- The HTTP facts (rule 2b): the events do not carry the HTTP request. Under a web server SAPI one process serves one request, so the hook reads `$_SERVER`; a command-line HTTP loop gives the PSR-7 request through a PSR-15 middleware or `setHttpRequest()`.
- The client: a wrapper of the client transport (`send` for the request, the message callback and `runRequest` for the reply). An `HttpTransport` gives the server URL from a private property; the wrapper keeps the header-aware interface when the transport has it.
- OpenTelemetry PHP keeps the current context per fiber, so the hook reads it without the warning a fiber with no context gives.

Hook points: the MCP library's request dispatch (one span for each JSON-RPC message, also inside a batch, on every transport), not the HTTP body. The private methods differ by library version, so CI runs a version matrix (section 8). Every patch is idempotent: a server that is wrapped twice gets one set of spans.

Where each Python generation is hooked (decided 2026-11-28, from reading the libraries):

- `mcp` 1.x: `Server._handle_request` / `_handle_notification` (the typed request, dumped back to its JSON-RPC dict; `responder.respond` wrapped for the rewritten reply), `ServerSession._received_request` for `initialize` (the session answers it before the server sees it), `Server.run` to link the session to its server, `ClientSession.send_request` (the request rebuilt from the core's wire form, so `_meta` carries the context). Standalone `fastmcp` 2.x subclasses these classes.
- `mcp` 2.x: a context-tier `ServerMiddleware` placed first in `Server.middleware`; `JSONRPCDispatcher.send_raw_request` and `DirectDispatcher.send_raw_request` for the CLIENT span (the direct pair is the in-process test client: no JSON-RPC framing, no ids, no `initialize`; the core is told the message is a request). Standalone `fastmcp` 4.x subclasses the low-level server.
- The server URL reaches the client span through a context variable that the wrapped transport factory (`streamablehttp_client`) sets just before the session is built; `instrument_client(session, server_url=...)` is the fallback.

**One span per message, also when the library records its own.** `mcp` 2.x ships an `OpenTelemetryMiddleware` and a CLIENT span in its dispatcher; `fastmcp` 4 records SERVER and CLIENT spans through its telemetry module. The SDK removes the middleware, turns the dispatcher span helper into a no-op and sets `fastmcp.settings.telemetry_mode` to `off` (not `propagation_only`: in that mode FastMCP still parents handler spans under the `_meta` context, beside the SDK span instead of under it). Two SERVER spans per request would double every count on a dashboard. OpenLLMetry's `opentelemetry-instrumentation-mcp` cannot be turned off from outside; the SDK warns when it is installed.

Configuration: code options first, then environment variables (`OODLE_MCP_INTENT`, `OODLE_MCP_FEEDBACK`), then defaults. Content capture (tool arguments, results, prompt arguments, resource contents) is **on by default** (decided 2026-11-28; Braintrust does the same). `capture_content=False` in code, or `OODLE_MCP_CAPTURE_CONTENT=false`, turns it off. An explicit `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false` also turns it off, so a user who set the standard OpenTelemetry switch gets what they asked for. The README must say clearly that the default records tool data in traces.

## 4. Traces

Follow the OpenTelemetry GenAI MCP conventions (`open-telemetry/semantic-conventions-genai`, `docs/gen-ai/mcp.md`).

Server span, kind SERVER, name `{mcp.method.name} {target}`, where target is the tool or prompt name (never the resource URI by default):

- `mcp.method.name`, `jsonrpc.request.id`, `mcp.protocol.version`, `mcp.session.id` (when the transport has one), `gen_ai.operation.name` (`execute_tool`), `gen_ai.tool.name`, `gen_ai.prompt.name`, `mcp.resource.uri` (Opt-In), `network.transport`, `network.protocol.name/version`, `client.address` (on HTTP: first `X-Forwarded-For` hop, else first `Forwarded` `for=`, else the peer address), `user_agent.original`.
- `mcp.client.name/version` (proposed: the conventions have no attribute for the calling client): from `initialize`, from `_meta["io.modelcontextprotocol/clientInfo"]` (2026-07-28), or from the User-Agent when neither exists.
- Errors: a JSON-RPC error gives `rpc.status_code` and `error.type` = the code. The codes that mean a bad request (-32700, -32600, -32601, -32602, -32002) keep status UNSET. A tool result with `isError: true` gives `error.type=_OTHER` and status ERROR with the first text (the conventions changed this value from `tool_error` to `_OTHER` after `v0.1.0`; the SDK follows, because a reader that filters by the convention value must find these spans). An exception that reaches the SDK itself gives the exception class name; this happens on the `execute_tool` helper span, because every supported library turns a tool exception into an `isError` result before the dispatch hook sees it, so the request span shows `_OTHER`.
- With content capture on (the default): `gen_ai.tool.call.arguments` and `gen_ai.tool.call.result`, cut to a configurable limit (default 4000 characters), with credential-like keys and binary content redacted (`keep_keys` spares named keys such as pagination tokens). The same rules run on the arguments text of a bug report.
- Notifications: a span for each incoming and outgoing notification is optional (off by default, to keep traces small).

Client span, kind CLIENT: the same name and attributes, plus `server.address` and `server.port` on HTTP.

If an outer GenAI instrumentation already has an `execute_tool` span open for the same tool, the SDK adds its attributes to that span and does not open another one (the conventions ask for this).

## 4a. Attribute names (decided 2026-11-28: no vendor-prefixed names in the SDK)

Rule, from the OpenTelemetry naming guide (`semantic-conventions/docs/general/naming.md`): use an existing semantic-convention name when one fits. When no name exists and the concept is useful outside one company, propose it upstream. The SDK uses the proposed name and keeps every proposed name in one constants module, marked `proposed`, so a rename upstream is one change. Agent intent and agent feedback apply to every MCP server and to the later agent module, so they go in the `gen_ai` namespace, not under a vendor prefix or `mcp.`.

| SDK name | Source | Reason |
|---|---|---|
| `gen_ai.tool.call.intent` | proposed | beside `gen_ai.tool.call.arguments`; also the `goal` of a feedback report, which is the same concept |
| `gen_ai.feedback.type` (`bug`, `feature_request`) | proposed | |
| `gen_ai.feedback.id` | proposed | |
| `gen_ai.feedback.category` | proposed | |
| `gen_ai.feedback.severity` | proposed | |
| `gen_ai.feedback.summary`, `.actual`, `.expected`, `.workaround`, `.proposal` | proposed | |
| `gen_ai.feedback.tool.name` (the tool the report is about) | proposed | `gen_ai.tool.name` on this span is `report_bug` |
| `gen_ai.feedback.tool.call.arguments` | proposed | |
| `gen_ai.feedback.model` | proposed | not `gen_ai.request.model`, because a span with that name looks like an LLM call to GenAI views |
| `mcp.client.name`, `mcp.client.version` | proposed | the client that sent the request; no convention name exists, so the SDK proposes these upstream. A report uses the same name, not a feedback copy |
| `mcp.request.size`, `mcp.response.size` | proposed | the size of the message on the wire in bytes (section 6); the RPC conventions record it as `rpc.message.uncompressed_size` on message events |
| `gen_ai.tool.call.result` | existing | no separate preview attribute |
| `rpc.status_code` | existing | the conventions renamed `rpc.response.status_code` |
| metric `gen_ai.feedback.reports` (counter: `gen_ai.feedback.type`, `.category`, `.severity`, `gen_ai.feedback.tool.name`) | proposed | |
| no intent counter | | count the spans that have `gen_ai.tool.call.intent` |

A report also goes out as a span event named `gen_ai.feedback`, with the same attributes, for backends that read events and not span attributes.

Out of scope for the SDK: the tenant and caller attributes of a host application. A vendor prefix is the correct form for them, and they come through the domain attributes of section 4b.

Upstream: `spec/upstream/semconv-proposal.md` drafts an issue for `open-telemetry/semantic-conventions-genai` that proposes `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group, with the PostHog and Braintrust intent and feedback patterns as prior art. A maintainer files it or approves it before it is filed.

A host that recorded its own names before it adopted the SDK moves every reader (saved queries, dashboards, alerts) to the names above. The SDK sends one name for one value, never both.

## 4b. Domain attributes (decided 2026-11-28)

A server author can add attributes of their own business domain (tenant, customer, plan, caller role) to the data the SDK makes. The SDK does not know these names; the author gives them.

Options (same names in every language, `camelCase` in TypeScript and Java):

- `attributes`: a static map, added to every span the SDK opens. For values that do not change per process (deployment, region).
- `attributes_provider(request) -> map`: called once for each MCP message, before the server span starts, so that samplers see the values. `request` gives the MCP method, the tool or prompt name, `params` (without the intent value), `_meta`, the client info, the session id, and on HTTP transports the request headers. It must read the request it is given, not request-scoped context variables, when the server keeps a session: on a stateful session, whether the library runs a message in the task of its own HTTP request or in the task the first request started differs between library generations (the live tests record which does what), so a context variable that per-request middleware set can hold the first request's value there. On a stateless streamable HTTP server each message runs in the task of its own HTTP request, so a context variable that per-request middleware set is safe to read, and the natural source for a value the middleware derived. An exception or a slow provider must not fail the call: the SDK logs the exception once per minute, skips the attributes and continues. A value that is not a valid attribute type is dropped.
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

Example: a multi-tenant host sets

- an `attributes_provider` that reads the request context its own middleware set and gives `example.tenant`, `user.email` and the source of the request;
- `metric_attributes=["example.tenant"]`, so the duration metric and the feedback counter can be split by tenant, while the user email stays off the metrics.

## 5. Trace context propagation

These are the rules. The test suite must prove each one.

1. **Client inject.** Each outgoing request and notification gets the context of the client span in `params._meta`. The **configured global propagator** writes it (W3C trace context and baggage by default, so `traceparent`, `tracestate` and `baggage`, unprefixed per SEP-414). Keys that the caller already put in `_meta` stay.
2. **Server parent order.** (a) The context from `params._meta`. (b) The context extracted from the HTTP request headers of that message (streamable HTTP and SSE). (c) The ambient context. When (a) is the parent, the span links the HTTP context (the conventions say to link the current ambient context).
3. **No stale parent.** On a stateful streamable HTTP server, the session runs in a task that the first request started, so its ambient context is the span of the first request. The SDK must read (b) from the message's own request and must not trust (c) there: a message with neither (a) nor (b) on such a session is a new root, and (a) does not link (c). The library adapter marks the transport of every session that one task serves (stateful streamable HTTP, legacy SSE) when it builds the session; the core does not infer it from the session id header. A test sends two requests on one session and checks for two different parents, and a third without any context for a new root.
4. **Inside the handler**, the server span is current. Spans that the handler makes are its children. Outgoing HTTP calls from `requests`, `httpx` and `fetch`/`undici` auto-instrumentation are its children too and carry its `traceparent` downstream. This also holds for work on worker threads (`asyncio.to_thread`) and in TS async continuations.
5. The context is detached after each message. Concurrent requests never see each other's context.
6. An invalid `traceparent` is ignored (fall back to (b), then (c)). An unsampled parent gives an unsampled span under a ParentBased sampler.
7. Baggage from `_meta` is in the handler's context.
8. stdio: use (a), else start a new root. There is no HTTP context to link.
9. Cross-language: a TypeScript client with a Python server, and the other way round, give one trace id, with the client span as the parent. The same holds for every pair with Java and PHP.

## 6. Metrics

The OpenTelemetry Meter API, with names from the conventions and their advisory bucket boundaries `[0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 120, 300]`:

- `mcp.server.operation.duration` and `mcp.client.operation.duration` (histogram, s): `mcp.method.name`, `gen_ai.tool.name`, `gen_ai.prompt.name`, `error.type`, `rpc.status_code`, `mcp.protocol.version`, `network.transport`.
- `mcp.server.session.duration` and `mcp.client.session.duration` for stateful sessions.
- Proposed: `gen_ai.feedback.reports` (counter, section 4a).
- Proposed: `mcp.server.request.size`, `mcp.server.response.size`, `mcp.client.request.size` and `mcp.client.response.size` (histogram, By; buckets `[100, 250, 500, 1000, 2500, 5000, 10000, 25000, 50000, 100000, 250000, 500000, 1000000]`), with the attributes of the duration metrics. The value is the length of the compact UTF-8 JSON of the whole JSON-RPC message, recorded also when content capture is off: a size is not content. The reply of a tool call goes into the context of the model that called it, so the response size by `gen_ai.tool.name` shows which tools cost an agent the most tokens. Bytes, not tokens: the SDK has no tokenizer and must not pull one in, and a byte count holds for every model. The same two values go on the request span as `mcp.request.size` and `mcp.response.size`, so one trace shows the size also when the content attribute is cut. The RPC conventions have `rpc.server.request.size` and `rpc.server.response.size`; the MCP conventions have no size metric yet, so the names are proposed.
- Proposed: `mcp.server.tool.definition.size`, `mcp.server.tool.description.size` and `mcp.server.tool.input_schema.size` (observable gauge, By), one point per tool with `gen_ai.tool.name` only. A client puts the whole listing in the context of its model in each session, so a tool costs tokens also when no agent calls it; the response size shows what the calls cost, these gauges show what the listing costs. The server keeps a catalog of the tools in its `tools/list` replies (as the client sees them, intent property and feedback tools included) and the gauges read it at each collection, so a tool keeps its series while the process runs and a query can compare the listed tools with the called ones to find the unused ones. A tool that a later listing leaves out stays until the process ends, because a server can list other tools to other callers. One set of gauges per meter, so two server cores in one process do not export one series twice. A gauge, not a histogram recorded per listing: a histogram has no point in a time range without a listing, and the first point of a new series is lost to `increase()`.
- `gen_ai.tool.definitions` (semconv, Opt-In there, on by default here) on the `tools/list` server span: the tools of the reply in the form of the conventions (`type: function`, `inputSchema` as `parameters`), so a reader sees the description and the schema that cost the tokens. Its own switch `capture_tool_definitions` (environment `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS`), not `capture_content`: a definition is what the server gives every client, not data of a user, and the reason to turn it off is the span size. Not redacted (a schema property named `token` is a name, not a secret) and not cut (a cut array is not JSON, and the conventions give the attribute no size limit).

Cardinality guard: a method outside the MCP method set becomes `_OTHER`, and so does a tool or prompt name that the server did not register. A client can send any text there.

## 7. Intent and feedback

### Intent (on by default)

- On `tools/list`, add an optional string property to each tool's `inputSchema` (named `intent`, configurable). It is not in `required` and has a short description. A tool that already has that property, and the tools in `exclude_tools`, do not change. The feedback tools are always excluded, because they have their own `goal` field.
- On `tools/call`, take the value out of `arguments` before the library validates them, so the handler and its schema never see it. It goes on the request span (and on the current `execute_tool` span) as **`gen_ai.tool.call.intent`** (section 4a).
- `recover_from_json_args` (empty by default): the names of arguments that hold JSON text. When the agent put the intent inside such an argument, the SDK takes it out of that JSON and records it. A host whose tools take a JSON-text argument names those arguments.
- No length limit at validation, because a long intent must not fail a call. The span value is cut to the attribute limit.
- Optional text added to the server instructions (`augment_instructions`, on by default) that tells the agent to send an intent and to report problems.

### Feedback (on by default)

- A host that receives a feedback call through its own code (a wrapper tool, a code runner, an agent path outside MCP) calls `record_feedback(tool_name, arguments)` on the server core: the same span, counter, log line and hook as a direct call, and the same reply. `set_intent(value)` records an intent a wrapper found inside its nested arguments on the request span, so the helper spans opened after it copy it. `ToolRun.set_error(type, description)` marks a helper span failed when the wrapper catches the exception itself. The names the SDK records are public as `oodle_sdk.semconv` and the `semconv` export of `@oodle-ai/sdk`, so a host reads them from one place.
- A bug report that names no tool and no actual problem (`actual` empty, none-like, or one word) gets the category `empty`: a model that is made to call a tool files such a report, and a triage query skips the category. Such a report is accepted with an empty `actual`, not refused: the refusal would hide the shape the triage query looks for. An agent that sends `empty` for a real problem gets `other`, and a none-like name stays a tool name when the server registered that tool.
- `record_feedback` outside a request calls the `attributes_provider` with the feedback call as the request, so a report filed from an agent path outside MCP carries the same domain attributes as one filed through MCP.

- Two tools, with lenient schemas: `report_bug` (tool_name, summary, goal, actual; optional expected, arguments, workaround, category, severity, model) and `request_feature` (summary, goal, proposal; optional workaround, tool_name, kind, severity, model). An unknown category or severity maps to a default, so a report is never refused.
- Each tool can be turned off or renamed. The SDK lists both on every `tools/list`, after any filter the server applies, so an agent never has to search for them.
- A report goes to: the span attributes `gen_ai.feedback.*` (section 4a), a `gen_ai.feedback` span event, the `gen_ai.feedback.reports` counter, a JSON log line on the `oodle_sdk.mcp.feedback` logger, and an `on_feedback(report)` hook. The reply holds `report_id` and a "continue the task" message. A bug report with the category `empty` gets a message that says the report names no problem and that the agent calls the bug tool only after a tool failed it, because the thanks would confirm a model that files reports without a problem in them; `empty_report_message` replaces that text.
- Bug hint (on by default when feedback is on): a result with `isError: true` gets one more text item that names `report_bug`. A hook (`should_hint(result)`) lets a server add the hint to other failures.

Names: see section 4a.

## 8. Testing

- Unit: attribute mapping, error classification, intent schema injection and removal, feedback validation, redaction, limits.
- Golden fixtures in `spec/fixtures/`, shared by all languages: each one is a JSON-RPC exchange and the spans and metric points that it must give. The fixtures run through the pure core of the SDK (parent choice, span, intent removal, feedback tools, listing rewrite, metrics, domain attributes), not through a live MCP library, so they stay true across library versions; the version matrix proves that each library hook feeds the core.
- Propagation suite: every rule in section 5, with an in-memory span exporter.
- Library matrix: Python `mcp` (lowest supported 1.x, latest 1.x, 2.x) and standalone `fastmcp` (2.x and latest), on Python 3.10 to 3.13 (the lowest library on the lowest Python, the newest on the newest; the hooks touch library internals that the fixture suite does not reach). The lowest 1.x is 1.21.1: the lowest release that imports on current pydantic (older releases import a private pydantic helper that pydantic 2.12 removed); the hook points are the same from 1.10 on. The 2.x in-process client has two modes, the stream pair with the `initialize` handshake and the direct pair without framing; the live tests run both. TS `@modelcontextprotocol/sdk` (lowest supported 1.x and latest) and `@modelcontextprotocol/server`/`client` 2.x, as CJS and ESM, on Node 22 and 24 (the OpenTelemetry JS packages the SDK depends on need Node 22.15 or later, so Node 20 is out of the matrix). Transports: stdio, streamable HTTP stateless and stateful, with JSON and SSE replies.
- Fault isolation: every SDK step inside a library hook is guarded; a fault skips the span, logs once per minute, and the message goes through unchanged. A test makes the core raise and checks that the tool call still answers.
- Auto-instrumentation: `opentelemetry-instrument` e2e (Python), `NodeSDK` and `--import` e2e (TS). No duplicate spans when the SDK is also called by hand. No duplicates when OpenLLMetry's `opentelemetry-instrumentation-mcp` is installed (detect it and warn).
- Cross-language e2e (section 5, rule 9).
- Export e2e: send to an Oodle instance over OTLP and read the traces and metrics back through its API.
- Overhead benchmark: the latency added to each tool call by one instrumented side (target: under 0.2 ms p50 with content capture off). A deployment instruments one side per process, so that is what one process adds to a call; a process that is both a server and a client (a gateway that calls another server for each request) pays each side's cost on its own hop of one end-to-end call. The benchmark also runs both sides in one process, and that number counts two instrumented hops.

## 9. Adoption by a host with its own instrumentation

A host that already records MCP spans, an intent argument and feedback tools of its own replaces them in this order:

| Today in the host | After |
|---|---|
| An HTTP middleware that reads the request body (it sees only the first message of a batch) | SDK server instrumentation on each MCP server object |
| A duration histogram through a metrics client of its own | `mcp.server.operation.duration` through an OpenTelemetry MeterProvider; keep the exported name and labels, or update the dashboards in the same change |
| An intent parameter added to each tool function by hand | SDK intent, with `exclude_tools` for tools that must not get it and `recover_from_json_args` for JSON-text arguments |
| Feedback tools of its own | SDK feedback tools; `on_feedback` keeps the host's own log line and counter |
| A hint text appended to error results by hand | SDK bug hint, plus `should_hint` for failures the host recognises in the result text |
| `rpc.response.status_code` | `rpc.status_code` (the conventions renamed it); check the saved queries |

The host keeps: the `execute_tool` span for tool runs inside a wrapper tool (the SDK gives a helper for this span), its access checks, and the middleware that sets its request context (the `attributes_provider` reads that context).

Gates: the host's own tests for tracing, intent and feedback pass or move with the same assertions; the tool listing does not grow beyond the intent property and the two feedback tools; a pre-production run shows the same spans under the section 4a names and continuous metric series.

## 10. Phases

0. Decisions (repository, names, license, publishing): human.
1. `spec/` and this design in the repository; independent review.
2. Python module, tests, matrix CI.
3. TypeScript module, tests, matrix CI.
4. Cross-language and export e2e; overhead benchmark.
5. Release 0.1.0 (PyPI trusted publishing, npm provenance): the human approves.
6. First host adoption (section 9).
7. Docs page on docs.oodle.ai and the READMEs.

Each phase ends with a PR that gets an independent review before the next phase starts.

## 11. Comparison that informs the scope

| | Datadog | Braintrust | PostHog | Oodle SDK |
|---|---|---|---|---|
| Server tracing | Py, Go, JS | TS, Py | TS, Py, Go, Ruby, Rust (events, not spans) | TS, Py, Java, PHP |
| Client tracing and `_meta` propagation | Py, JS | Py (TS manual) | no | TS, Py, Java, PHP |
| Vendor-neutral OTel export | no (ddtrace) | partial | no | yes, API only |
| Intent | opt-in | manual pattern | on by default | on by default |
| Feedback tools | no | manual pattern | `get_more_tools` | on by default |
| OTel metrics | no | no | no | yes, convention names |
