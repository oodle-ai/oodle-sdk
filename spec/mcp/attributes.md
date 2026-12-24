# MCP spans and metrics: attributes

This document lists every attribute the MCP module records, with its
requirement level, its type, its source and where the value comes from. It
follows the OpenTelemetry GenAI semantic conventions for MCP
(`docs/gen-ai/mcp.md`, at the commit that [`../README.md`](../README.md)
pins). Where this SDK adds to the
conventions or chooses a default, the row says so.

**Requirement levels** are the OpenTelemetry levels: *Required*,
*Conditionally Required* (with the condition), *Recommended*, *Opt-In*.

**Source** is one of:

- `semconv`: the name exists in the OpenTelemetry semantic conventions
  (general, GenAI or MCP).
- `proposed`: no convention name exists, and the concept is useful outside
  one company. The SDK proposes the name upstream
  ([`../upstream/semconv-proposal.md`](../upstream/semconv-proposal.md)) and
  keeps every proposed name in **one constants module per language**, marked
  proposed, so a rename upstream is one change. The full list is in
  [Proposed names](#11-proposed-names).

The SDK records **no vendor-prefixed name** (no `oodle.*`). Vendor attributes
such as a tenant id belong to the host application, which adds them through
[domain attributes](#9-domain-attributes).

## 1. Server span

One span for each JSON-RPC **request** the server receives, on every
transport, also for each request inside a batch. Notifications get a span only
when `trace_notifications` is on.

- **Name:** `{mcp.method.name} {target}`, where target is `gen_ai.tool.name`
  for `tools/call` and `gen_ai.prompt.name` for `prompts/get`. Every other
  method gives the bare method name. The resource URI is never in the name.
- **Kind:** `SERVER`.
- **Parent and links:** see [`propagation.md`](propagation.md).
- **Timing:** from the moment the SDK sees the request to the moment the
  reply is handed to the transport.

| Attribute | Level | Type | Source | Value | Notes |
| --- | --- | --- | --- | --- | --- |
| `mcp.method.name` | Required | string | semconv | `request.method` | The real value, also for a method outside the known set. |
| `jsonrpc.request.id` | Conditionally Required: the request has an `id` that is not `null` | string | semconv | `str(request.id)` | Not set for notifications. |
| `mcp.protocol.version` | Recommended | string | semconv | See [Protocol version](#8-protocol-version). | |
| `mcp.session.id` | Recommended: the transport has a session | string | semconv | The `Mcp-Session-Id` of the streamable HTTP session. | Absent on stateless HTTP and on stdio. |
| `gen_ai.operation.name` | Recommended: `tools/call` only | string | semconv | Constant `execute_tool`. | Not set for other methods. |
| `gen_ai.tool.name` | Conditionally Required: `tools/call` | string | semconv | `params.name` | The real value, also for a tool the server did not register. |
| `gen_ai.prompt.name` | Conditionally Required: `prompts/get` | string | semconv | `params.name` | |
| `mcp.resource.uri` | Conditionally Required: `resources/read`, `resources/subscribe`, `resources/unsubscribe`; `notifications/resources/updated` when traced | string | semconv | `params.uri` | Never in the span name. |
| `gen_ai.tool.call.arguments` | Opt-In in the conventions; **on by default** here | string (JSON) | semconv | `params.arguments` after the intent is removed, then [redacted and cut](#6-content-capture-limits-and-redaction). | Absent when content capture is off. |
| `gen_ai.tool.call.result` | Opt-In in the conventions; **on by default** here | string (JSON) | semconv | The `result` object of a `tools/call` reply (`content`, `structuredContent`, `isError`) as the handler produced it, before the bug hint is added, redacted and cut. | Also recorded when `isError` is true: the error text is what a person needs to debug the call. Absent when content capture is off. |
| `gen_ai.prompt.variables` | Opt-In in the conventions; **on by default** here | string (JSON) | semconv | `params.arguments` of `prompts/get`, redacted and cut. | Absent when content capture is off. |
| `mcp.resource.contents` | On by default | string (JSON) | proposed | `result.contents` of `resources/read`, redacted and cut; `blob` fields are replaced by a size marker. | Absent when content capture is off. |
| `gen_ai.tool.call.intent` | Recommended: `tools/call` with an intent | string | proposed | The `intent` argument, see [`intent.md`](intent.md). Cut to `max_content_chars`. | Set also when content capture is off: the intent is why the agent calls, not what it sends. |
| `rpc.status_code` | Conditionally Required: the reply is a JSON-RPC error | string | semconv | `str(error.code)` | Also set for the codes that are not server errors. |
| `error.type` | Conditionally Required: the operation failed | string | semconv | See [Status and error.type](#4-status-and-errortype). | |
| `network.transport` | Recommended | string | semconv | `tcp` for HTTP, `pipe` for stdio. | |
| `network.protocol.name` | Recommended: HTTP | string | semconv | Constant `http`. | Absent on stdio. |
| `network.protocol.version` | Recommended: HTTP | string | semconv | The HTTP version of the request (`1.1`, `2`). | Absent on stdio. |
| `client.address` | Recommended | string | semconv | The first source that has a value: the first hop of `X-Forwarded-For`; the first `for=` of a `Forwarded` header; the peer address of the connection, when the transport gives it. | The conventions ask for the client behind any intermediary when it is available; without a proxy, the peer is the client. |
| `client.port` | not recorded | | semconv | | `X-Forwarded-For` and `Forwarded` carry no port, and one rule for every source keeps a dashboard from mixing proxy ports with client ports. |
| `jsonrpc.protocol.version` | not recorded | | semconv | | The SDK handles JSON-RPC 2.0 only, and the conventions ask for the value only when it is not `2.0`. |
| `user_agent.original` | Recommended: HTTP | string | semconv | The `User-Agent` header. | |
| `mcp.client.name` | Recommended | string | proposed | See [Client identity](#7-client-identity). | |
| `mcp.client.version` | Recommended | string | proposed | See [Client identity](#7-client-identity). | |
| `mcp.request.size` | Recommended | int | proposed | The [size](#message-size) of the request message as the server received it. | Set also when content capture is off: a size is not content. |
| `mcp.response.size` | Recommended: a reply was sent | int | proposed | The [size](#message-size) of the reply as the client sees it, after the SDK's own changes to it (the listing, the instructions, the bug hint). | Absent for a notification and when the handler raised. |
| `gen_ai.tool.definitions` | Opt-In in the conventions; **on by default** here | string (JSON) | semconv | `tools/list` only: the tools of the reply as the client sees them (with the intent property and the feedback tools), in the form of the conventions: see [Tool definitions](#tool-definitions). | Absent when `capture_tool_definitions` is off. Not cut and not redacted. |
| domain attributes | as configured | string, int, float, bool | host application | See [Domain attributes](#9-domain-attributes). | Never a name the SDK set. |

## 2. Client span

One span for each request the client sends. Notifications get a span only
when `trace_notifications` is on.

- **Name:** the same rule as the server span.
- **Kind:** `CLIENT`.
- **Parent:** the ambient context of the caller. The span context is injected
  into `params._meta` ([`propagation.md`](propagation.md), P1).
- **Timing:** from the moment the SDK sees the outgoing request to the moment
  the reply (or the transport error) arrives.

| Attribute | Level | Type | Source | Value | Notes |
| --- | --- | --- | --- | --- | --- |
| `mcp.method.name` | Required | string | semconv | `request.method` | |
| `jsonrpc.request.id` | Conditionally Required: a request | string | semconv | `str(request.id)` | |
| `mcp.protocol.version` | Recommended | string | semconv | The version the session negotiated in `initialize`; the requested version on the `initialize` span itself. | |
| `mcp.session.id` | Recommended: the transport has a session | string | semconv | The `Mcp-Session-Id` the server gave. | |
| `gen_ai.operation.name` | Recommended: `tools/call` only | string | semconv | Constant `execute_tool`. | |
| `gen_ai.tool.name` | Conditionally Required: `tools/call` | string | semconv | `params.name` | |
| `gen_ai.prompt.name` | Conditionally Required: `prompts/get` | string | semconv | `params.name` | |
| `mcp.resource.uri` | Conditionally Required: resource methods | string | semconv | `params.uri` | |
| `gen_ai.tool.call.arguments` | On by default | string (JSON) | semconv | `params.arguments`, redacted and cut. | The client does not remove an intent and never records `gen_ai.tool.call.intent`: the server owns that rule, and an `intent` key goes to the server inside the arguments. |
| `gen_ai.tool.call.result` | On by default | string (JSON) | semconv | The reply `result`, redacted and cut. | |
| `gen_ai.prompt.variables` | On by default | string (JSON) | semconv | `params.arguments` of `prompts/get`. | |
| `rpc.status_code` | Conditionally Required: JSON-RPC error reply | string | semconv | `str(error.code)` | |
| `error.type` | Conditionally Required: failure | string | semconv | See [Status and error.type](#4-status-and-errortype). | |
| `network.transport` | Recommended | string | semconv | `tcp` for HTTP, `pipe` for stdio. | |
| `network.protocol.name` | Recommended: HTTP | string | semconv | Constant `http`. | |
| `network.protocol.version` | Recommended: HTTP, when the HTTP client exposes it | string | semconv | | |
| `server.address` | Recommended: HTTP | string | semconv | The host of the server URL. | |
| `server.port` | Recommended: HTTP, when `server.address` is set | int | semconv | The port of the server URL, or the scheme default. | |
| `mcp.request.size` | Recommended | int | proposed | The [size](#message-size) of the request as it goes on the wire, with the `_meta` the SDK injected. | Set also when content capture is off. |
| `mcp.response.size` | Recommended: a reply came back | int | proposed | The [size](#message-size) of the reply as received. | Absent for a notification and when the transport failed. |
| domain attributes | as configured | | host application | `attributes` and an `attributes_provider` that gets the outgoing request. | |

## 3. The `execute_tool` helper span and the feedback span

A host application that runs tools behind a wrapper tool (a `call_tool` tool
that dispatches to the real tools, or a code-mode tool that runs scripts)
needs one span for each real tool run, because the request span names only
the wrapper. The SDK gives a helper for this span. The feedback
tools use the same helper, so a report always sits on an
`execute_tool {tool}` span; the span name `execute_tool report_bug` does not
change, because readers query it by name.

- **Name:** `execute_tool {gen_ai.tool.name}`.
- **Kind:** `INTERNAL`.
- **Parent:** the current context (the request span, in a handler).

| Attribute | Level | Type | Source | Value |
| --- | --- | --- | --- | --- |
| `gen_ai.operation.name` | Required | string | semconv | Constant `execute_tool`. |
| `gen_ai.tool.name` | Required | string | semconv | The tool the helper runs. |
| `gen_ai.tool.call.arguments` | On by default | string (JSON) | semconv | The arguments given to the helper, redacted and cut. |
| `gen_ai.tool.call.result` | On by default | string (JSON) | semconv | The value the wrapped function returns, redacted and cut. |
| `gen_ai.tool.call.intent` | When the enclosing request carried one | string | proposed | Copied from the request span, so that a query on the tool span finds it. |
| `mcp.client.name`, `mcp.client.version` | When the enclosing request has them | string | proposed | Copied from the request span, so that a query on the tool span can filter by client. |
| `error.type` | Conditionally Required: the wrapped function raised, or the caller set a type | string | semconv | The exception class name (`RuntimeError`, `Error`), or the string the caller gives. |
| domain attributes | as configured | | host application | Copied from the request. |

The helper sets status `ERROR` with the exception text when the function
raises, and re-raises.

### Feedback attributes

A `report_bug` or `request_feature` call records these on its
`execute_tool {tool}` span. Empty fields are not set.

| Attribute | Type | Source | Value |
| --- | --- | --- | --- |
| `gen_ai.feedback.id` | string | proposed | A new UUID4 as 32 hex characters. The reply returns it as `report_id`. |
| `gen_ai.feedback.type` | string | proposed | `bug` for `report_bug`, `feature_request` for `request_feature`. |
| `gen_ai.feedback.category` | string | proposed | The bug `category`, or the feature `kind`, after the default mapping in [`feedback.schema.json`](feedback.schema.json). |
| `gen_ai.feedback.severity` | string | proposed | `blocked`, `workaround` or `minor`, after the default mapping. |
| `gen_ai.feedback.tool.name` | string | proposed | The tool the report is about (the `tool_name` argument). `gen_ai.tool.name` on this span is `report_bug` or `request_feature`. Not set when the argument is empty or `none` (case-insensitive): the schema offers `none` to an agent that reports no tool, and `none` as a tool name would mislead a dashboard. |
| `gen_ai.feedback.tool.call.arguments` | string | proposed | The `arguments` argument: the JSON of the call that failed, after [redaction](#6-content-capture-limits-and-redaction) when it parses as JSON. Bug only. |
| `gen_ai.feedback.summary` | string | proposed | |
| `gen_ai.tool.call.intent` | string | proposed | The `goal` argument: what the user asked and the step the agent was on. The same concept as the intent of a tool call, so one name. |
| `gen_ai.feedback.actual` | string | proposed | Bug only. |
| `gen_ai.feedback.expected` | string | proposed | Bug only. |
| `gen_ai.feedback.proposal` | string | proposed | Feature only. |
| `gen_ai.feedback.workaround` | string | proposed | |
| `gen_ai.feedback.model` | string | proposed | The `model` argument. Not `gen_ai.request.model`: a span with that name looks like an LLM call to GenAI views. |
| `mcp.client.name` | string | proposed | Copied from the request span (section 3). There is no separate feedback copy of the client name. |

The feedback span also carries the reply (`report_id` and the message) as `gen_ai.tool.call.result` when content capture is on, like every helper span carries the value its function gives back.

A host that receives a feedback call through its own code (a wrapper tool that dispatches to the real tools, a code runner, an agent path outside MCP) records it through `record_feedback(tool_name, arguments)` on the server core, which opens the same span, counts and publishes the report, and gives back the same `tools/call` result as a direct call. Inside a request the report takes the client, the trace and the domain attributes of that request; outside one, the `attributes_provider` is called with the feedback call itself as the request (`tools/call`, the feedback tool name and its arguments), so a report filed from an agent path outside MCP carries the same domain attributes. A wrapper tool that finds the intent inside its nested arguments gives it to `set_intent(value)`, so the request span and the helper spans opened after it carry it.
| domain attributes | | host application | See section 9. |

The span keeps the full text of each field. Only the log line is cut (see
`feedback.schema.json`, `Report`).

The span also gets one **event** named `gen_ai.feedback` with the same
attributes as the list above (every `gen_ai.feedback.*` that is set,
`gen_ai.tool.call.intent`, and the domain attributes), for backends that read
events and not span attributes.

The free-text fields (`summary`, `actual`, `expected`, `proposal`,
`workaround`) are **not** redacted: they are what the agent chose to report,
and a cut or masked report is hard to act on. The `arguments` field is the
same data that `gen_ai.tool.call.arguments` redacts one span up, so when it
parses as a JSON value the SDK applies the redaction rules of section 6 to it
before the value reaches the span, the event, the log line and the hook, and
then serializes it again (compact). A value that does not parse stays as the
agent sent it. The `arguments` field is never cut on the span.

## 4. Status and `error.type`

| Case | Span status | Status description | `error.type` | `rpc.status_code` |
| --- | --- | --- | --- | --- |
| Reply has `result`, and `result.isError` is not `true` | `UNSET` | | not set | not set |
| Server side: reply has `error` with code `-32700`, `-32600`, `-32601`, `-32602` or `-32002` | `UNSET` | | not set | the code |
| Server side: reply has `error` with any other code | `ERROR` | `error.message` | the code as a string | the code |
| Client side: reply has `error` with any code | `ERROR` | `error.message` | the code as a string | the code |
| Reply `result.isError` is `true` | `ERROR` | The `text` of the first text content item, cut to 500 characters; empty when there is none | `_OTHER` | not set |
| An exception reaches the SDK and no reply is produced | `ERROR` | The exception text | The exception class name | not set |
| Client side: the HTTP response ends the request without a JSON-RPC message | `ERROR` | The HTTP reason | The HTTP status code as a string | not set |
| Client side: a transport error or timeout | `ERROR` | The exception text | The exception class name | not set |

The codes in the second row say the caller sent a request the server could
not serve. They are not server failures and must not raise the error rate of
the server. On the client side the conventions count every JSON-RPC error
code as an error: the client did send a request that failed.

The conventions give no type of their own for an `isError` result and ask
for `_OTHER` there. Releases before this rule recorded `tool_error`; a query
that filters on that value must change to `_OTHER`. The status description
keeps the error text, so it tells one tool error from another.

Every supported MCP library turns an exception in a tool handler into an
`isError` result before the dispatch hook sees it, so a tool exception gives
`_OTHER` on the request span. The exception class name appears on the
`execute_tool` helper span (section 3), where the SDK sees the exception
itself.

## 5. Metrics

The duration histograms use the advisory bucket boundaries of the
conventions: `[0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 120,
300]`, unit `s`. The size histograms use `[100, 250, 500, 1000, 2500, 5000,
10000, 25000, 50000, 100000, 250000, 500000, 1000000]`, unit `By`. Every
metric attribute that a client can choose passes the
[cardinality guard](#10-cardinality-guard); the table marks those with
*guarded*. Domain attributes reach a metric only through the
`metric_attributes` allowlist (section 9).

### Process identity

A metric series is one resource, one scope and one set of point
attributes. Replicas of one service that export the same resource write
the same series, and a backend reads their cumulative values one after
the other as resets: the counts and the buckets are wrong. The resource
attribute `service.instance.id` keeps the replicas apart, and the
OpenTelemetry SDKs do not all set it: OpenTelemetry Python sets a random
one in recent releases only, and OpenTelemetry JavaScript does not.

So every metric point of this SDK carries `service.instance.id` when the
resource of its MeterProvider has none:

- The value is `<host>:<pid>`, so a reader can tell which pod a series
  came from. The host is the resource's `k8s.pod.name`, with
  `/<k8s.container.name>` when the resource has one, else the hostname,
  which Kubernetes sets to the pod name
  (`orders-mcp-server-7b6ff59889-x4k2p:12`). The pid tells the workers
  of a prefork server or a Node cluster apart: they share the pod name,
  and the SDK cannot tell a single-process server from one with workers.
  Python reads the pid on each point, so a child made by fork gets its
  own id.
- When the resource has `service.instance.id`, the points do not carry
  it: the resource already names the process.
- When the SDK cannot read the resource (a MeterProvider that is not the
  OpenTelemetry SDK's), the points carry it.
- A value of the key that the host put in `metric_attributes` stays.

A process gives one series for each attribute set, as with any
per-process resource; a restart starts new series, as a new pod does. Queries add the
series up (`sum by (...)`) and do not select one process.

### `mcp.server.operation.duration` (histogram, s; semconv)

Recorded once for each request the server span covers, with the span's
duration. Also recorded for notifications when they are traced.

| Attribute | Level | Notes |
| --- | --- | --- |
| `mcp.method.name` | Required | guarded |
| `gen_ai.operation.name` | Recommended: `tools/call` only | constant `execute_tool`, so no new series |
| `gen_ai.tool.name` | Conditionally Required: `tools/call` | guarded |
| `gen_ai.prompt.name` | Conditionally Required: `prompts/get` | guarded |
| `error.type` | Conditionally Required: failure | The same value as the span. Exception class names are bounded by the code, so they pass unguarded. |
| `rpc.status_code` | Conditionally Required: JSON-RPC error reply | |
| `mcp.protocol.version` | Recommended | |
| `network.transport` | Recommended | |
| `network.protocol.name` | Recommended: HTTP | constant `http` |
| `network.protocol.version` | Recommended: HTTP, when known | `1.1` or `2` |
| `mcp.client.name` | Recommended: the span has it | guarded (section 10). The coding agent that called, so a dashboard can split calls, failures and latency by agent without reading spans. Not `mcp.client.version`: a version is a new series on each client release. |
| keys in `metric_attributes` | as configured | host application |

`mcp.resource.uri` is Opt-In on this metric in the conventions and never goes
on it here: a URI is one series for each resource.

### `mcp.client.operation.duration` (histogram, s; semconv)

The same attributes as the server metric, except `mcp.client.name` (the
client is the process itself), plus `server.address` and
`server.port` on HTTP. `error.type` and `rpc.status_code` follow the client
row of section 4, so every JSON-RPC error code is an error here.

### `mcp.server.request.size` and `mcp.server.response.size` (histogram, By; proposed)

Recorded with the duration, with the same attributes as
`mcp.server.operation.duration`. `mcp.server.request.size` is recorded once
for each message the server span covers; `mcp.server.response.size` once for
each reply the server sends, so not for a notification and not when the
handler raised. The values are the `mcp.request.size` and `mcp.response.size`
of the span. Recorded also when content capture is off.

The reason for the metric: the reply of a tool call goes into the context of
the model that called it, so the size of the replies, split by
`gen_ai.tool.name`, shows which tools cost the agent the most tokens. The
unit is bytes, not tokens: the SDK has no tokenizer and must not pull one in,
and a byte count is the same for every model.

### `mcp.client.request.size` and `mcp.client.response.size` (histogram, By; proposed)

The same, as observed on the client, with the attributes of
`mcp.client.operation.duration`. `mcp.client.response.size` is not recorded
when the transport failed before a reply came back.

### The tool catalog: `mcp.server.tool.definition.size`, `mcp.server.tool.description.size` and `mcp.server.tool.input_schema.size` (gauge, By; proposed)

A client puts the tool listing in the context of its model at the start of
each session, before the first call. A tool with a long description or a
large schema costs tokens in every session, also when no agent calls it.
These gauges give each tool's share of that cost, and the list of the tools
the server offers, which a query compares with the tools that agents call.

The server keeps a **catalog** of the tools in its `tools/list` replies, as
the client sees them (after the intent property and the feedback tools are
added). Each reply updates the sizes of the tools it lists. A tool that a
later reply does not list stays in the catalog until the process ends: a
server can list other tools to other callers, and a tool that one caller
sees is part of the server. The SDK observes the gauges from the catalog at
each collection, so a tool keeps its series while the process runs, also
in a time range with no listing. Before the first listing there is no
point. The SDK does not read the catalog from the server registry: the
registry holds names, not the listing.

| Gauge | Value |
| --- | --- |
| `mcp.server.tool.definition.size` | The [size](#message-size) of the tool object in the reply: compact JSON, UTF-8. The sum over the tools is the share of the listing in the context; `mcp.server.response.size` of `tools/list` adds the envelope. |
| `mcp.server.tool.description.size` | The UTF-8 bytes of the `description` string. `0` when the tool has none. |
| `mcp.server.tool.input_schema.size` | The size of `inputSchema` as compact JSON, UTF-8. `0` when the tool has none. |

| Attribute | Notes |
| --- | --- |
| `gen_ai.tool.name` | The name in the listing. The listing is the known set of the [cardinality guard](#10-cardinality-guard), so no guard applies; the catalog keeps the first 1000 names of the process and ignores later ones. |

The gauges carry no domain attributes and no `mcp.client.name`: the
catalog belongs to the server process, not to one caller. They carry
`service.instance.id` as every point of the SDK does
([Process identity](#process-identity)). When more than one server core in
one process reports a tool, the point holds the largest size. The gauges
are recorded also when content capture and `capture_tool_definitions` are
off: a size is not content.

### `mcp.server.session.duration` and `mcp.client.session.duration` (histogram, s; semconv)

Recorded once when a session ends: a streamable HTTP session with an
`Mcp-Session-Id`, or a stdio connection. Not recorded for stateless HTTP.

| Attribute | Level |
| --- | --- |
| `mcp.protocol.version` | Recommended |
| `network.protocol.name` | Recommended: HTTP |
| `error.type` | Conditionally Required: the session ended with an error (exception class name) |
| `server.address`, `server.port` | Client side, HTTP |

### `gen_ai.feedback.reports` (counter; proposed)

Incremented once for each accepted report.

| Attribute | Notes |
| --- | --- |
| `gen_ai.feedback.type` | `bug` or `feature_request` |
| `gen_ai.feedback.category` | after default mapping |
| `gen_ai.feedback.severity` | after default mapping |
| `gen_ai.feedback.tool.name` | the reported tool, guarded; absent when the report names none |
| keys in `metric_attributes` | host application |

There is no intent counter. The share of calls with an intent is a count of
spans that have `gen_ai.tool.call.intent` over the count of `tools/call` spans.

## 6. Content capture, limits and redaction

### The switch

Content capture is **on by default**. It is off when any of these holds, in
this order of precedence:

1. The code option `capture_content=False` (or `True`, which wins over the
   environment).
2. `OODLE_MCP_CAPTURE_CONTENT` is set to `false` (case-insensitive; `0` and
   `no` also count).
3. `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT` is set to `false`
   (the standard OpenTelemetry switch; a user who set it gets what they asked
   for). A value of `true` there does not turn capture on when rule 2 turned
   it off.

Content attributes: `gen_ai.tool.call.arguments`, `gen_ai.tool.call.result`,
`gen_ai.prompt.variables`, `mcp.resource.contents`. `gen_ai.tool.call.intent`
and the `gen_ai.feedback.*` attributes are not content and stay on.
`gen_ai.tool.definitions` has a switch of its own (see
[Tool definitions](#tool-definitions)).

### Encoding

A content attribute is a **JSON string**. The conventions ask for an
`AnyValue` for `gen_ai.tool.call.arguments`, `gen_ai.tool.call.result` and
`gen_ai.prompt.variables`; this SDK deviates, because the OpenTelemetry
attribute APIs in Python and JavaScript accept primitive values and
homogeneous arrays only, and a JSON string is the form that the Oodle UI reads
today. When both SDKs accept complex attribute values, the string form goes
and the deviation ends. Every language serializes compactly, with no
whitespace between tokens and with non-ASCII characters kept as they are
(`json.dumps(v, separators=(",", ":"), ensure_ascii=False)`,
`JSON.stringify(v)`, and in PHP `json_encode` with unescaped slashes,
Unicode and line terminators). Numbers follow each language's JSON serializer
(Python writes `1.0`, JavaScript writes `1`; `NaN` is `NaN` in Python and
`null` in JavaScript), so a fixture that compares an exact string uses ASCII
text and integers only.

### Tool definitions

`gen_ai.tool.definitions` on a `tools/list` server span holds the tools of
the reply as the client sees them, as a JSON string (see
[Encoding](#encoding)). Each MCP tool becomes one element in the form of the
conventions: `type` is `function`, `inputSchema` becomes `parameters`, and
every other member of the tool (`name`, `title`, `description`,
`outputSchema`, `annotations`, `_meta`) stays as it is. A reply with no
`tools` array gives no attribute.

The switch is `capture_tool_definitions`: on by default, and off with
`capture_tool_definitions=False` in code or with
`OODLE_MCP_CAPTURE_TOOL_DEFINITIONS=false`; the environment can only turn
it off. It does not follow `capture_content`: a tool definition is the
text that the server gives to every client that lists its tools, not data
of a user, and the reason to turn it off is the span size. For the same
reason the value is not redacted (a schema property named `token` is a
name, not a secret) and not cut: a cut array is not JSON, and the
conventions give the attribute no size limit. The size of the whole value
is `mcp.response.size` of the span, near enough.

### Message size

`mcp.request.size` and `mcp.response.size` are the length in bytes of the
whole JSON-RPC message (the `jsonrpc`, `id`, `method` and `params` or `result`
or `error` members), serialized compactly as in [Encoding](#encoding) and
encoded as UTF-8, before any redaction or cut. A non-ASCII character counts
its UTF-8 bytes, so the size is not the character count of the content
attribute. The size is of the SDK's own serialization of the message, so the
bytes a transport sends can differ from it by whitespace and framing; it is
not the HTTP body size. A batch is measured one message at a time.

### Limits

`max_content_chars` (default `4000`, environment `OODLE_MCP_MAX_CONTENT_CHARS`)
bounds each content attribute. The unit is the **Unicode code point**: Python
`len` counts code points, and the TypeScript package counts the same way
(`Array.from(s)`), so one value is cut at the same place in both. When a
serialized value is longer than the limit, the SDK keeps the first
`max_content_chars` code points and appends the marker
`... [cut from N chars]`, where N is the code-point length before the cut. The
SDK cuts the status description of an `isError` result to 500 code points, with no
marker.

### Redaction

Redaction runs on the structured value before serialization, through every
nested object and array.

1. **Credential-like keys.** Normalize the key: lowercase, then remove `-`,
   `_` and spaces. If the normalized key equals or ends with one of
   `password`, `passwd`, `pwd`, `secret`, `token`, `apikey`, `accesskey`,
   `secretkey`, `privatekey`, `authorization`, `cookie`, `credential`,
   `credentials`, `bearer`, the value becomes the string `[REDACTED]`. The
   option `redact_keys` adds normalized keys to this list. The ends-with rule
   on `token` also redacts pagination keys such as `next_token` and
   `page_token`; the option `keep_keys` names normalized keys that the rule
   must leave as they are, and a key in `keep_keys` wins over the list.
2. **Credential-like values.** A string that matches
   `^(Bearer|Basic) \S+` becomes `[REDACTED]`.
3. **Binary content.** In a content item of type `image` or `audio`, and in a
   resource content with a `blob`, the `data` or `blob` field becomes
   `[N chars omitted]`, where N is the length of the encoded data. `type` and
   `mimeType` stay.

Redaction by key name cannot find every secret. The README and SECURITY.md
say so, and name the switch that turns capture off.

## 7. Client identity

`mcp.client.name` and `mcp.client.version` come from the first source that
has a `name`. Both names are proposed: the MCP conventions have no attribute
for the client that sent a request (section 11).

1. `params._meta["io.modelcontextprotocol/clientInfo"]` of this request
   (protocol `2026-07-28` and later send it on every request).
2. `params.clientInfo` when the request is `initialize`.
3. The `clientInfo` remembered from `initialize` on this session (stdio and
   stateful HTTP).
4. The first product token of the `User-Agent` header, split at `/`:
   `claude-code/2.1.283 (sdk-cli)` gives name `claude-code` and version
   `2.1.283`; a token without `/` gives a name only.

## 8. Protocol version

`mcp.protocol.version` comes from the first source that has a value:

1. `params._meta["io.modelcontextprotocol/protocolVersion"]`.
2. The `MCP-Protocol-Version` HTTP header.
3. `params.protocolVersion` when the request is `initialize`.
4. The version remembered from `initialize` on this session.

## 9. Domain attributes

A server author can add attributes of their own business domain (tenant,
customer, plan, caller role) to the data the SDK makes. The SDK names none of
them; the author gives the names. The tests of the SDK use these names and
no other:

| Test name | Role in the tests |
| --- | --- |
| `example.tenant` | the key the provider gives and the metric allowlist names |
| `example.user` | a second provider key |
| `example.region` | a static key |
| `example.plan` | a key in baggage, the static map and the provider |
| `example.called` | a provider key that reads the tool name |
| `example.nested` | a value that is not an attribute type |

### Options

Same names in every language (`camelCase` in TypeScript, Java and PHP).

| Option | Default | Meaning |
| --- | --- | --- |
| `attributes` | `{}` | A static map, added to every span the SDK opens. For values that do not change in a process (deployment, region). |
| `attributes_provider(request)` | none | A function called **once for each MCP message, before the span starts**, so that samplers see the values. It must read the request it is given (`headers`, `meta`, `params`), not request-scoped context variables, when the server keeps a session: on a stateful session, whether the library runs a message in the task of its own HTTP request or in the task the first request started differs between library generations, so a context variable that per-request middleware set can hold the first request's value there. On a stateless streamable HTTP server each message runs in the task of its own HTTP request, so a value that per-request middleware derived and set in a context variable is safe to read there. |
| `baggage_attributes` | `[]` | Baggage keys. The SDK copies each one from the extracted context (`_meta`, then HTTP headers) onto the span. A client or a gateway sends `tenant=...` once, and every server span in the trace gets it. |
| `metric_attributes` | `[]` | An allowlist of domain keys that also go on the duration and feedback metrics. Empty by default, because each value is a new series. A key here must have a small set of values (a tenant id, never a user email). |

The `request` the provider gets has: `method`, `tool_name` or `prompt_name`
(when applicable), `params` (with the intent value already removed),
`meta` (`params._meta`), `client_name`, `client_version`, `session_id`, and on
HTTP transports `headers` (lowercase names). On the client side the provider
gets the outgoing request in the same shape, without `headers`.

### Rules

1. **A provider never fails the call.** An exception, a return value that is
   not a map, or a slow provider leaves the attributes out and the call runs.
   The SDK logs the exception at `WARNING` on the logger `oodle_sdk.mcp`, at
   most once per minute for each provider, with the text
   `attributes_provider failed`.
2. **Values are attribute types.** A value that is not a string, int, float
   or bool (or a homogeneous list of one of those) is dropped, with the same
   rate-limited warning.
3. **A domain key never replaces a convention attribute.** If a domain map
   has a key the SDK sets on that span (any key in sections 1 to 3 and 11),
   the SDK value wins and the SDK logs one warning per key for each
   instrumented server or client: `domain attribute ignored: <key> is set
   by the SDK`.
4. **Precedence among domain sources:** `attributes_provider` wins over
   `baggage_attributes`, which wins over `attributes`.

### Where the values go

| Signal | Gets domain attributes |
| --- | --- |
| server span | yes |
| `execute_tool` helper span and spans the handler opens through the SDK helper | yes, copied from the request |
| feedback span attributes and the `gen_ai.feedback` event | yes |
| `on_feedback(report)` hook | yes, as `report.attributes` |
| client span | yes: `attributes`, and `attributes_provider` with the outgoing request |
| duration metrics, `gen_ai.feedback.reports` | only the keys in `metric_attributes` |

## 10. Cardinality guard

A client can send any text as a method, tool or prompt name, and each new
value is a new time series. Metric attributes therefore pass a guard; span
attributes keep the real value, because a span is one record and a wrong name
is what a person needs to see.

| Attribute | Known set | Replacement |
| --- | --- | --- |
| `mcp.method.name` | The well-known values of `mcp.method.name` in the conventions. | `_OTHER` |
| `gen_ai.tool.name`, `gen_ai.feedback.tool.name` | Server: the tools the server has registered at the time of the call, plus the feedback tools. When the SDK cannot read the registered tools (zero-code mode on a low-level server, a server whose listing is only asynchronous), it learns them from the server's own `tools/list` replies; before the first listing, every name passes. Client: the names from the last `tools/list` result on the session; before any listing, every name passes. | `_OTHER` |
| `gen_ai.prompt.name` | Server: the registered prompts, or the names learned from the server's `prompts/list` replies. Client: the last `prompts/list` result; before any listing, every name passes. | `_OTHER` |
| `mcp.client.name` | Server only: the first 20 distinct names the process records. A client chooses its own name, so there is no registered set; the agents that call a server are few, and a stream of made-up names stops at 20 series. | `_OTHER` |

`_OTHER` is the fallback value the conventions define for `error.type`; the
SDK uses the same token for the other guarded attributes so that one query
finds every guarded value.

## 11. Proposed names

Every name below is `proposed`: it has no convention today. Each language
keeps them in one constants module (`oodle_sdk/_core/semconv.py`,
`src/core/semconv.ts`), each marked proposed, so an upstream rename is one
change. The draft upstream issue is
[`../upstream/semconv-proposal.md`](../upstream/semconv-proposal.md).

| Name | Kind | Beside |
| --- | --- | --- |
| `gen_ai.tool.call.intent` | span attribute | `gen_ai.tool.call.arguments` |
| `gen_ai.feedback.id` | span attribute | |
| `gen_ai.feedback.type` | span attribute, metric attribute | values `bug`, `feature_request` |
| `gen_ai.feedback.category` | span attribute, metric attribute | |
| `gen_ai.feedback.severity` | span attribute, metric attribute | values `blocked`, `workaround`, `minor` |
| `gen_ai.feedback.summary` | span attribute | |
| `gen_ai.feedback.actual` | span attribute | |
| `gen_ai.feedback.expected` | span attribute | |
| `gen_ai.feedback.workaround` | span attribute | |
| `gen_ai.feedback.proposal` | span attribute | |
| `gen_ai.feedback.model` | span attribute | |
| `gen_ai.feedback.tool.name` | span attribute, metric attribute | `gen_ai.tool.name` |
| `gen_ai.feedback.tool.call.arguments` | span attribute | `gen_ai.tool.call.arguments` |
| `gen_ai.feedback` | span event | |
| `gen_ai.feedback.reports` | counter | |
| `mcp.resource.contents` | span attribute | `mcp.resource.uri`; the draft proposes it beside `gen_ai.tool.call.result` |
| `mcp.client.name` | span attribute | `mcp.session.id`; the `name` of the MCP `clientInfo` |
| `mcp.client.version` | span attribute | `mcp.client.name`; the `version` of the MCP `clientInfo` |
| `mcp.request.size` | span attribute | `rpc.message.uncompressed_size` holds the same measure as an event attribute in the RPC conventions |
| `mcp.response.size` | span attribute | `mcp.request.size` |
| `mcp.server.request.size` | histogram | `mcp.server.operation.duration`; the RPC conventions have `rpc.server.request.size` |
| `mcp.server.response.size` | histogram | `mcp.server.operation.duration`; the RPC conventions have `rpc.server.response.size` |
| `mcp.client.request.size` | histogram | `mcp.client.operation.duration`; the RPC conventions have `rpc.client.request.size` |
| `mcp.client.response.size` | histogram | `mcp.client.operation.duration`; the RPC conventions have `rpc.client.response.size` |
| `mcp.server.tool.definition.size` | gauge | `mcp.server.response.size`; one point for each tool of the listing |
| `mcp.server.tool.description.size` | gauge | `mcp.server.tool.definition.size` |
| `mcp.server.tool.input_schema.size` | gauge | `mcp.server.tool.definition.size` |

### Hosts with names of their own

A host that recorded vendor-prefixed names before it adopted the SDK moves
every reader (saved queries, dashboards, alerts) to the names in this
section. The SDK sends one name for one value, never both. A vendor prefix
stays correct for the tenant and caller attributes of a host; they come
through `attributes_provider` and `metric_attributes` (section 9) and the
SDK never names them.
