# Changelog

All notable changes to this repository are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Each package has its
own version; a line names the package it affects.

## Unreleased

### Added

- spec, python, typescript, java: the tool catalog. Each `tools/list`
  reply updates a catalog of the server's tools, and three gauges report
  it at each collection, one point per tool with `gen_ai.tool.name`:
  `mcp.server.tool.definition.size`, `mcp.server.tool.description.size`
  and `mcp.server.tool.input_schema.size` (bytes). A client puts the
  listing in the context of its model in each session, so the gauges show
  which tools cost the most tokens before any call, and a query that
  compares them with the call counts finds the tools that no agent calls.
- spec, python, typescript, java: `gen_ai.tool.definitions` on the
  `tools/list` server span, with the description and the schema of each
  tool as the client sees them. On by default; turn it off with
  `capture_tool_definitions=False` (`captureToolDefinitions`) or
  `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS=false`. Content capture does not
  turn it off.

### Changed

- spec, python, typescript: **breaking for readers.** A `tools/call` reply
  with `isError: true` gives `error.type` `_OTHER` on the request span and on
  the duration metric, not `tool_error`, as the MCP conventions now ask.
  Queries, dashboards and alerts that filter on `tool_error` must change.
  The `TOOL_ERROR` constant stays and now holds `_OTHER`. The contract
  follows the conventions at commit `398396e1`.
- spec: `mcp.client.name` and `mcp.client.version` are marked proposed, not
  semconv: the MCP conventions have no such attributes. The SDK records the
  same names as before, and the draft upstream proposal now includes them.
- python: the lowest OpenTelemetry is `opentelemetry-api` 1.30 and
  `opentelemetry-instrumentation` 0.51b0 (was 1.26 and 0.47b0). The SDK gives
  its histograms a bucket advisory, which `create_histogram` takes from 1.30
  only; on 1.26 to 1.29 the SDK did not import. Releases up to 0.2.0 declare
  the old floor and have this fault; pin `opentelemetry-api>=1.30` beside
  them. CI now runs the fixture suite on the lowest releases.

### Added

- php: a PHP package, `oodle-ai/sdk` (`Oodle\Sdk\Mcp`), for servers and
  clients of the MCP PHP SDK (`mcp/sdk`) 0.10 and later, on stdio and
  streamable HTTP and on both the 2025-11-25 and the 2026-07-28 protocol.
  `OodleMcp::instrument($builder)` attaches to the server builder and
  `OodleMcp::instrumentClient($transport)` wraps a client transport. The
  only runtime dependency is `open-telemetry/api`. It passes every golden
  fixture, the tool catalog and `gen_ai.tool.definitions` included. Not yet published. `release-php.yml` publishes it from a
  `php-vX.Y.Z` tag through the read-only copy `oodle-ai/oodle-sdk-php`,
  which Packagist reads.
- e2e: PHP joins the cross-language test as client and as server: sixteen
  pairings over stdio and over streamable HTTP.

- spec, python, typescript: every metric point carries
  `service.instance.id` (`<pod or host>:<pid>`, the pod from the
  resource's `k8s.pod.name` or the hostname) when the resource of the
  MeterProvider has none. Replicas
  of one service that exported the same resource wrote the same cumulative
  series, so a backend read their counts as resets and showed wrong counts
  and latency. A resource that names the process already gets no change.
- spec, python, typescript: `mcp.client.name` on the server duration and
  size metrics, so a dashboard splits calls, failures and latency by the
  coding agent that called without reading spans. The value passes a
  cardinality guard: the first 20 distinct names a process records keep
  their value, and later names are `_OTHER`. The client metrics do not get
  it, and neither metric gets `mcp.client.version`.
- spec, python, typescript: the size histograms `mcp.server.request.size`,
  `mcp.server.response.size`, `mcp.client.request.size` and
  `mcp.client.response.size` (bytes of the compact UTF-8 JSON of each
  JSON-RPC message, with the attributes of the duration metrics, recorded
  also when content capture is off), and the span attributes
  `mcp.request.size` and `mcp.response.size` with the same values. The
  response size by `gen_ai.tool.name` shows which tools fill an agent's
  context the most. All six names are proposed; the draft upstream proposal
  includes them. A fixture can assert a histogram's `sum`.
- spec: the language-neutral MCP contract: `spec/mcp/attributes.md` (every
  attribute with its source, `semconv` or `proposed`, and the domain
  attribute options), `spec/mcp/intent.md`, `spec/mcp/feedback.schema.json`,
  `spec/mcp/propagation.md`, the fixture format and the golden fixtures in
  `spec/fixtures/`.
- spec: `absent_metrics` in the fixture format names instruments that must
  record no point after an exchange; `notification_opens_no_span` uses it.
- spec: a bug report that names no tool and no actual problem (`actual`
  empty, none-like or one word) gets the category `empty` (a model made to
  call a tool files such a report) and is
  accepted with an empty `actual` instead of refused and answered with a
  message that says the report names no problem (the `empty_report_message`
  option replaces the text); an agent cannot set `empty` itself, and a none-like tool name stays when the server registered
  a tool by that name; the feedback span carries the reply as
  `gen_ai.tool.call.result`; an `attributes_provider` on a stateless server
  may read context variables.
- python, typescript: the surface for a host that runs tools behind a
  wrapper of its own: `record_feedback(tool_name, arguments)` records a
  report the host's code received and gives the `tools/call` result,
  `set_intent(value)` records an intent found inside nested arguments,
  `ToolRun.set_error(type, description)` marks a helper span failed, and
  the attribute names are public as `oodle_sdk.semconv` and the `semconv`
  export of `@oodle-ai/sdk`; `recordFeedback` returns a `FeedbackResult`,
  the `CallToolResult` shape a wrapper tool returns as it is.
- spec: the draft upstream proposal `spec/upstream/semconv-proposal.md` for
  `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group.
- docs: the design record `docs/design/mcp.md`.
- docs: the READMEs carry copy-paste quickstarts for both languages, the
  zero-code setup, the configuration table with the domain attributes, the
  attribute table with the proposed names marked, and the content-capture
  note.
- ci: the release workflows (`release-python.yml`, `release-typescript.yml`)
  on tag push, with PyPI and npm trusted publishing behind an environment
  approval, every action pinned to a commit and moved by Dependabot, and
  `docs/releasing.md`.
- e2e: the cross-language end-to-end test (`e2e/cross-language`): a client
  in one language with a server in the other, over stdio and over streamable
  HTTP, both instrumented, give one trace with the client span as the parent;
  all four pairings run in CI on both transports.
- python, typescript: an overhead benchmark per package
  (`python/benchmarks/overhead.py`, `typescript/bench/overhead.mjs`).

## python 0.3.0 - 2026-12-24

### Added

- spec, python: the tool catalog. Each `tools/list` reply updates a
  catalog of the server's tools, and three gauges report it at each
  collection, one point per tool with `gen_ai.tool.name`:
  `mcp.server.tool.definition.size`, `mcp.server.tool.description.size`
  and `mcp.server.tool.input_schema.size` (bytes). A client puts the
  listing in the context of its model in each session, so the gauges show
  which tools cost the most tokens before any call, and a query that
  compares them with the call counts finds the tools that no agent calls.
- spec, python: `gen_ai.tool.definitions` on the `tools/list` server span,
  with the description and the schema of each tool as the client sees
  them. On by default; turn it off with `capture_tool_definitions=False`
  or `OODLE_MCP_CAPTURE_TOOL_DEFINITIONS=false`. Content capture does not
  turn it off.

### Changed

- python: the lowest OpenTelemetry is `opentelemetry-api` 1.30 and
  `opentelemetry-instrumentation` 0.51b0 (was 1.26 and 0.47b0). The SDK gives
  its histograms a bucket advisory, which `create_histogram` takes from 1.30
  only; on 1.26 to 1.29 the SDK did not import. CI now runs the fixture
  suite on the lowest releases.

## java 0.1.0 - 2026-12-19

The first Java release, on Maven Central as `ai.oodle:oodle-sdk`. It
records the same spans, metrics, intent and feedback as Python 0.2.0 and
TypeScript 0.1.0, by the contract in `spec/` (`error.type` `_OTHER` for
`isError: true`, the size histograms, `mcp.client.name` on the server
metrics, `service.instance.id` on every metric point).

### Added

- java: a Java package, `ai.oodle:oodle-sdk` (`ai.oodle.sdk.mcp`), for
  servers and clients of the MCP Java SDK 2.2 and later, on both of its
  APIs (2025-11-25 and 2026-07-28) and on stdio, SSE, streamable HTTP and
  stateless HTTP. `OodleMcp.instrument` and `OodleMcp.instrumentClient` wrap
  the object the library hands messages to; the core passes every golden
  fixture. `release-java.yml` publishes it to Maven Central from a
  `java-vX.Y.Z` tag, signed, behind an environment approval.
- e2e: the cross-language test runs all nine pairings of Python,
  TypeScript and Java, over stdio and over streamable HTTP.

## typescript 0.1.0 - 2026-12-19

### Changed

- spec, python, typescript: **breaking for readers.** A `tools/call` reply
  with `isError: true` gives `error.type` `_OTHER` on the request span and on
  the duration metric, not `tool_error`, as the MCP conventions now ask.
  Queries, dashboards and alerts that filter on `tool_error` must change.
  The `TOOL_ERROR` constant stays and now holds `_OTHER`. The contract
  follows the conventions at commit `398396e1`.
- spec: `mcp.client.name` and `mcp.client.version` are marked proposed, not
  semconv: the MCP conventions have no such attributes. The SDK records the
  same names as before, and the draft upstream proposal now includes them.

### Added

- spec, python, typescript: every metric point carries
  `service.instance.id` (`<pod or host>:<pid>`, the pod from the
  resource's `k8s.pod.name` or the hostname) when the resource of the
  MeterProvider has none. Replicas
  of one service that exported the same resource wrote the same cumulative
  series, so a backend read their counts as resets and showed wrong counts
  and latency. A resource that names the process already gets no change.
- spec, python, typescript: `mcp.client.name` on the server duration and
  size metrics, so a dashboard splits calls, failures and latency by the
  coding agent that called without reading spans. The value passes a
  cardinality guard: the first 20 distinct names a process records keep
  their value, and later names are `_OTHER`. The client metrics do not get
  it, and neither metric gets `mcp.client.version`.
- spec, python, typescript: the size histograms `mcp.server.request.size`,
  `mcp.server.response.size`, `mcp.client.request.size` and
  `mcp.client.response.size` (bytes of the compact UTF-8 JSON of each
  JSON-RPC message, with the attributes of the duration metrics, recorded
  also when content capture is off), and the span attributes
  `mcp.request.size` and `mcp.response.size` with the same values. The
  response size by `gen_ai.tool.name` shows which tools fill an agent's
  context the most. All six names are proposed; the draft upstream proposal
  includes them. A fixture can assert a histogram's `sum`.
- spec: the language-neutral MCP contract: `spec/mcp/attributes.md` (every
  attribute with its source, `semconv` or `proposed`, and the domain
  attribute options), `spec/mcp/intent.md`, `spec/mcp/feedback.schema.json`,
  `spec/mcp/propagation.md`, the fixture format and the golden fixtures in
  `spec/fixtures/`.
- spec: `absent_metrics` in the fixture format names instruments that must
  record no point after an exchange; `notification_opens_no_span` uses it.
- spec: a bug report that names no tool and no actual problem (`actual`
  empty, none-like or one word) gets the category `empty` (a model made to
  call a tool files such a report) and is
  accepted with an empty `actual` instead of refused and answered with a
  message that says the report names no problem (the `empty_report_message`
  option replaces the text); an agent cannot set `empty` itself, and a none-like tool name stays when the server registered
  a tool by that name; the feedback span carries the reply as
  `gen_ai.tool.call.result`; an `attributes_provider` on a stateless server
  may read context variables.
- python, typescript: the surface for a host that runs tools behind a
  wrapper of its own: `record_feedback(tool_name, arguments)` records a
  report the host's code received and gives the `tools/call` result,
  `set_intent(value)` records an intent found inside nested arguments,
  `ToolRun.set_error(type, description)` marks a helper span failed, and
  the attribute names are public as `oodle_sdk.semconv` and the `semconv`
  export of `@oodle-ai/sdk`; `recordFeedback` returns a `FeedbackResult`,
  the `CallToolResult` shape a wrapper tool returns as it is.
- spec: the draft upstream proposal `spec/upstream/semconv-proposal.md` for
  `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group.
- docs: the design record `docs/design/mcp.md`.
- docs: the READMEs carry copy-paste quickstarts for both languages, the
  zero-code setup, the configuration table with the domain attributes, the
  attribute table with the proposed names marked, and the content-capture
  note.
- ci: the release workflows (`release-python.yml`, `release-typescript.yml`)
  on tag push, with PyPI and npm trusted publishing behind an environment
  approval, every action pinned to a commit and moved by Dependabot, and
  `docs/releasing.md`.
- e2e: the cross-language end-to-end test (`e2e/cross-language`): a client
  in one language with a server in the other, over stdio and over streamable
  HTTP, both instrumented, give one trace with the client span as the parent;
  all four pairings run in CI on both transports.
- python, typescript: an overhead benchmark per package
  (`python/benchmarks/overhead.py`, `typescript/bench/overhead.mjs`).
- typescript: the pure core of `@oodle-ai/sdk/mcp` (`ServerCore`, `ClientCore`,
  the `toolSpan` helper), the constants module with the proposed names,
  configuration, content redaction and limits, domain attributes, intent,
  feedback and metrics, and the golden-fixture harness that runs every
  fixture in `spec/fixtures`. The package needs Node 22.15 or later.
- typescript: the library hooks: `instrumentMcpServer(server)`,
  `instrumentMcpClient(client)` and `OodleMcpInstrumentation` (an
  `InstrumentationBase`, also as `@oodle-ai/sdk/mcp/register` for `-r` and
  `--import`, which installs the ESM loader hook itself) for
  `@modelcontextprotocol/sdk` 1.13 and later and
  `@modelcontextprotocol/server` and `client` 2.x, with one SERVER span per
  request and one CLIENT span per call, the session duration metrics, and
  live tests over the in-memory transport pair of each library.
- typescript: a server behind a Node HTTP transport records `client.address`
  from the socket's peer when no forwarding header names the client; the
  library gives the handler the headers of a request, not its socket.

## python 0.2.0 - 2026-12-15

### Changed

- spec, python, typescript: **breaking for readers.** A `tools/call` reply
  with `isError: true` gives `error.type` `_OTHER` on the request span and on
  the duration metric, not `tool_error`, as the MCP conventions now ask.
  Queries, dashboards and alerts that filter on `tool_error` must change.
  The `TOOL_ERROR` constant stays and now holds `_OTHER`. The contract
  follows the conventions at commit `398396e1`.
- spec: `mcp.client.name` and `mcp.client.version` are marked proposed, not
  semconv: the MCP conventions have no such attributes. The SDK records the
  same names as before, and the draft upstream proposal now includes them.

### Added

- spec, python, typescript: every metric point carries
  `service.instance.id` (`<pod or host>:<pid>`, the pod from the
  resource's `k8s.pod.name` or the hostname) when the resource of the
  MeterProvider has none. Replicas
  of one service that exported the same resource wrote the same cumulative
  series, so a backend read their counts as resets and showed wrong counts
  and latency. A resource that names the process already gets no change.
- spec, python, typescript: `mcp.client.name` on the server duration and
  size metrics, so a dashboard splits calls, failures and latency by the
  coding agent that called without reading spans. The value passes a
  cardinality guard: the first 20 distinct names a process records keep
  their value, and later names are `_OTHER`. The client metrics do not get
  it, and neither metric gets `mcp.client.version`.
- spec, python, typescript: the size histograms `mcp.server.request.size`,
  `mcp.server.response.size`, `mcp.client.request.size` and
  `mcp.client.response.size` (bytes of the compact UTF-8 JSON of each
  JSON-RPC message, with the attributes of the duration metrics, recorded
  also when content capture is off), and the span attributes
  `mcp.request.size` and `mcp.response.size` with the same values. The
  response size by `gen_ai.tool.name` shows which tools fill an agent's
  context the most. All six names are proposed; the draft upstream proposal
  includes them. A fixture can assert a histogram's `sum`.

## python 0.1.1 - 2026-12-07

### Changed

- python: a bug report that names no tool gets the category `empty` also
  when `actual` is one word (a placeholder, a stand-in word), not only when
  it is none-like; `not applicable` is none-like. A named tool, or a
  sentence in `actual`, keeps the agent's category.

## python 0.1.0 - 2026-12-05

### Added

- spec: the language-neutral MCP contract: `spec/mcp/attributes.md` (every
  attribute with its source, `semconv` or `proposed`, and the domain
  attribute options), `spec/mcp/intent.md`, `spec/mcp/feedback.schema.json`,
  `spec/mcp/propagation.md`, the fixture format and the golden fixtures in
  `spec/fixtures/`.
- spec: `absent_metrics` in the fixture format names instruments that must
  record no point after an exchange; `notification_opens_no_span` uses it.
- spec: a bug report that names no tool and no actual problem gets the
  category `empty` (a model made to call a tool files such a report) and is
  accepted with an empty `actual` instead of refused; the
  feedback span carries the reply as `gen_ai.tool.call.result`; an
  `attributes_provider` on a stateless server may read context variables.
- python, typescript: the surface for a host that runs tools behind a
  wrapper of its own: `record_feedback(tool_name, arguments)` records a
  report the host's code received and gives the `tools/call` result,
  `set_intent(value)` records an intent found inside nested arguments,
  `ToolRun.set_error(type, description)` marks a helper span failed, and
  the attribute names are public as `oodle_sdk.semconv` and the `semconv`
  export of `@oodle-ai/sdk`.
- spec: the draft upstream proposal `spec/upstream/semconv-proposal.md` for
  `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group.
- docs: the design record `docs/design/mcp.md`.
- docs: the READMEs carry copy-paste quickstarts for both languages, the
  zero-code setup, the configuration table with the domain attributes, the
  attribute table with the proposed names marked, and the content-capture
  note.
- ci: the release workflows (`release-python.yml`, `release-typescript.yml`)
  on tag push, with PyPI and npm trusted publishing behind an environment
  approval, every action pinned to a commit and moved by Dependabot, and
  `docs/releasing.md`.
- e2e: the cross-language end-to-end test (`e2e/cross-language`): a client
  in one language with a server in the other, over stdio and over streamable
  HTTP, both instrumented, give one trace with the client span as the parent;
  all four pairings run in CI on both transports.
- python, typescript: an overhead benchmark per package
  (`python/benchmarks/overhead.py`, `typescript/bench/overhead.mjs`).
- python: the pure core of `oodle_sdk.mcp` (`ServerCore`, `ClientCore`, the
  `execute_tool` helper span), the constants module with the proposed names,
  configuration, content redaction and limits, domain attributes, intent,
  feedback and metrics, and the golden-fixture harness that runs every
  fixture in `spec/fixtures`.
- python: the library hooks: `instrument(server)`, `instrument_client(session)`
  and `McpInstrumentor` (entry point `oodle_mcp`) for `mcp` 1.21.1 and later,
  `mcp` 2.x, and standalone `fastmcp` 2.x and 4.x, with one SERVER span per
  request and one CLIENT span per call; the session duration metrics; live
  tests against each library generation, a stateful streamable HTTP session
  driven over the library's ASGI app (rule P3), and the `oodle_mcp` entry
  point under `opentelemetry-instrument`.
- python: the server cardinality guard learns the tool and prompt names from
  the server's own listings when the registered set cannot be read (zero-code
  mode on a low-level server); the server reads `_meta` through the
  configured propagator whatever its keys; every SDK step inside a library
  hook is guarded, so a fault in the SDK never ends a session or loses a
  reply; `instrument()` and `instrument_client()` honour the providers of
  each call; the library adapter marks sessions that one task serves, so the
  stale-parent rule (P3) no longer depends on the session id header; client
  notifications on `mcp` 1.x get a span when `trace_notifications` is on.
- python: an untraced message (a notification with `trace_notifications`
  off) records no duration point; before, a point with empty attributes
  could reach the histogram. The live tests cover the HTTP client span under
  the server span (P4, `httpx` with its OpenTelemetry instrumentation). The
  mcp 1.x adapter dumps each reply once and the core builds the provider's
  request view only when a provider is set; `python/benchmarks/overhead.py`
  measures the latency the SDK adds to one tool call.
- python: less work per message in the mcp 1.x adapter and the core: the
  rewrite of one params field (the intent removed, `_meta` added) is set on
  the params model in place instead of a validation of the whole request;
  the cardinality guard reads the tool and prompt names as a live view and
  builds no set per message; a reply the core leaves as it is comes back as
  the same object. `benchmarks/overhead.py` reports the added latency per
  instrumented side (about 0.17 ms server, 0.13 ms client, content capture
  off) and with both sides in one process; `typescript/bench/overhead.mjs`
  reports the same four runs.
- python: a client names its server (`server.address`, `server.port`) also
  when the host bound `streamablehttp_client` by name before it called
  `instrument_client`: the hint now also comes from the transport object the
  factory builds.
