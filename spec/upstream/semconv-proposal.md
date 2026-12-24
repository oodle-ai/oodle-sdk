# Draft issue for open-telemetry/semantic-conventions-genai

> **Status: draft, not filed.** A maintainer of this repository files it, or
> approves it before it is filed. Until then the SDK records these names as
> `proposed` (see [`../mcp/attributes.md`](../mcp/attributes.md), section 11),
> and a rename upstream is one change in each language's constants module.

---

**Title:** Proposal: `gen_ai.tool.call.intent` and a `gen_ai.feedback.*`
group for agent intent and agent feedback on tool calls, and
`mcp.client.name`/`mcp.client.version` for the calling client

## Problem

An MCP server, or any tool runtime an agent calls, sees the tool call but not
the conversation around it. Two pieces of information that the agent has, and
the server does not, are now recorded by several products under vendor or
ad-hoc names:

1. **Intent.** Why the agent makes this call: the user's goal and the step
   the agent is on. Grouped intents tell a tool author what users try to do
   with the tools, and a group of intents with no good tool is a feature to
   build.
2. **Feedback.** A structured report from the agent that a tool failed it, gave
   a wrong or confusing result, had a misleading description, or was missing.
   Headless agents run with no person watching, so this report is the only
   channel through which such a failure reaches the tool author.

Prior art, all with their own names:

- PostHog's MCP server adds an optional intent-like argument to each tool and
  exposes a `get_more_tools` tool through which the agent asks for a capability
  it cannot find. The report is an event, not a span attribute.
- Braintrust documents an intent argument pattern and a `send_feedback` tool
  pattern for MCP servers, recorded as span fields in its own schema.
- An existing production MCP server records a vendor-prefixed intent
  attribute on the `tools/call` span and vendor-prefixed feedback attributes
  on an `execute_tool report_bug` span, with a counter per report kind.

Each backend therefore needs a per-vendor mapping to show "what did agents try
to do" and "what did agents report". The concept is the same in every case and
is not tied to MCP: an agent framework that runs local tools can record the
same two things.

## Proposal

### Span attribute `gen_ai.tool.call.intent`

| Attribute | Type | Requirement level | Stability |
| --- | --- | --- | --- |
| `gen_ai.tool.call.intent` | string | Opt-In | Development |

The agent's stated reason for the tool call, as free text given by the agent
(for example through an optional `intent` argument that the tool runtime
strips before validation). Beside `gen_ai.tool.call.arguments` on
`execute_tool` spans and on MCP `tools/call` spans. Instrumentations SHOULD
bound its length as they do for `gen_ai.tool.call.arguments`.

It is not content in the sense of `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT`:
it is a short statement of purpose, and an instrumentation MAY record it when
content capture is off.

### Attribute group `gen_ai.feedback.*`

Recorded on the `execute_tool` span of the feedback tool itself (so
`gen_ai.tool.name` names the feedback tool, for example `report_bug`), and
emitted as a span event named `gen_ai.feedback` with the same attributes for
backends that read events.

| Attribute | Type | Values | Notes |
| --- | --- | --- | --- |
| `gen_ai.feedback.id` | string | | An id the reply returns to the agent, so a person can find the report. |
| `gen_ai.feedback.type` | string | `bug`, `feature_request` | Open enum. |
| `gen_ai.feedback.category` | string | bug: `error`, `wrong_result`, `confusing_output`, `bad_description`, `slow`, `other`; feature_request: `new_tool`, `tool_change`, `new_skill`, `documentation`, `other` | Open enum. |
| `gen_ai.feedback.severity` | string | `blocked`, `workaround`, `minor` | Open enum. |
| `gen_ai.feedback.summary` | string | | One sentence. |
| `gen_ai.feedback.actual` | string | | What happened (bug). |
| `gen_ai.feedback.expected` | string | | What the agent expected (bug). |
| `gen_ai.feedback.proposal` | string | | What would have helped (feature request). |
| `gen_ai.feedback.workaround` | string | | What the agent did instead. |
| `gen_ai.feedback.model` | string | | The model name the agent gives for itself. Not `gen_ai.request.model`: this span is not a model call. |
| `gen_ai.feedback.tool.name` | string | | The tool the report is about. `gen_ai.tool.name` on the same span is the feedback tool. |
| `gen_ai.feedback.tool.call.arguments` | string | | The arguments of the call the report is about. |

The user's goal in a report is the same concept as the intent of a tool call,
so it is recorded as `gen_ai.tool.call.intent` on the feedback span and not as
a separate `gen_ai.feedback.goal`.

### Span attribute `mcp.resource.contents`

| Attribute | Type | Requirement level | Stability |
| --- | --- | --- | --- |
| `mcp.resource.contents` | any | Opt-In | Development |

The `contents` of a `resources/read` result, beside `mcp.resource.uri` on the
`resources/read` span, with the same content-capture switch, limits and
redaction as `gen_ai.tool.call.result`. Binary `blob` fields are replaced by a
size marker. Today the MCP conventions capture tool results and prompt
variables, but not resource contents, so a trace shows what a tool returned
and not what a resource gave the agent.

### Span attributes `mcp.client.name` and `mcp.client.version`

| Attribute | Type | Requirement level | Stability |
| --- | --- | --- | --- |
| `mcp.client.name` | string | Recommended | Development |
| `mcp.client.version` | string | Recommended | Development |

The `name` and `version` of the MCP client that sent the request, on the MCP
server span. The source is the `clientInfo` of the request `_meta`
(`io.modelcontextprotocol/clientInfo`, protocol `2026-07-28` and later), then
the `clientInfo` of `initialize` on the same session. When neither exists,
an instrumentation MAY use the first product token of the HTTP `User-Agent`
header. Today the MCP conventions identify the peer only by address
(`client.address`), so a backend cannot split errors or latency by the agent
that called (one IDE against another). Instrumentations that run tools for a
request (`execute_tool` spans) MAY copy the two values there.

### Metric `gen_ai.feedback.reports`

| Name | Instrument | Unit | Description |
| --- | --- | --- | --- |
| `gen_ai.feedback.reports` | Counter | `{report}` | Feedback reports that agents sent |

Attributes: `gen_ai.feedback.type`, `gen_ai.feedback.category`,
`gen_ai.feedback.severity`, `gen_ai.feedback.tool.name` (bounded to the
tools the server has, else `_OTHER`).

### Metrics `mcp.server.request.size`, `mcp.server.response.size`, `mcp.client.request.size`, `mcp.client.response.size`

| Name | Instrument | Unit | Description |
| --- | --- | --- | --- |
| `mcp.server.request.size` | Histogram | `By` | Size of the MCP request messages as observed on the receiver |
| `mcp.server.response.size` | Histogram | `By` | Size of the MCP reply messages as observed on the server |
| `mcp.client.request.size` | Histogram | `By` | Size of the MCP request messages as observed on the sender |
| `mcp.client.response.size` | Histogram | `By` | Size of the MCP reply messages as observed on the client |

The same attributes as `mcp.server.operation.duration` and
`mcp.client.operation.duration`. The value is the length in bytes of the
JSON-RPC message, serialized compactly and encoded as UTF-8. The RPC
conventions have `rpc.server.request.size`, `rpc.server.response.size`,
`rpc.client.request.size` and `rpc.client.response.size`; the MCP conventions
took `mcp.server.operation.duration` from `rpc.server.duration` and have no
size metric yet.

The reply of a tool call goes into the context of the model that called it.
A size histogram split by `gen_ai.tool.name` shows which tools cost an agent
the most tokens, which no duration or count shows. Bytes, not tokens: an
instrumentation has no tokenizer, and a byte count is the same for every
model.

### Span attributes `mcp.request.size` and `mcp.response.size`

| Attribute | Type | Requirement level | Stability |
| --- | --- | --- | --- |
| `mcp.request.size` | int | Recommended | Development |
| `mcp.response.size` | int | Recommended | Development |

The same two measures on the request span, so that one trace shows the size
of each reply also when the content attribute is cut or content capture is
off. The RPC conventions record this as `rpc.message.uncompressed_size` on a
`message` event; MCP instrumentations record no message events, and an
attribute is what a trace query filters on.

### Metrics `mcp.server.tool.definition.size`, `mcp.server.tool.description.size`, `mcp.server.tool.input_schema.size`

| Metric | Instrument | Unit | Description |
| --- | --- | --- | --- |
| `mcp.server.tool.definition.size` | Gauge | `By` | Size of each tool definition in the MCP tools/list reply |
| `mcp.server.tool.description.size` | Gauge | `By` | Size of the description of each tool in the MCP tools/list reply |
| `mcp.server.tool.input_schema.size` | Gauge | `By` | Size of the input schema of each tool in the MCP tools/list reply |

One point for each tool the server lists, with `gen_ai.tool.name`. A client
puts the listing in the context of its model in each session, so a long
description or a large schema costs tokens in every session, also when no
agent calls the tool. The response-size metric shows the cost of the calls;
these gauges show the cost of the listing, and with the call counts they
show the tools that no agent calls. The value is the compact UTF-8 JSON of
the tool object (of the description string, of `inputSchema`), as for the
message sizes.

## Why `gen_ai` and not `mcp`

Intent and feedback are properties of an agent's tool call, whatever the
transport. An agent framework that runs local tools, or a tool runtime behind
another RPC, records the same two things. The MCP conventions already reuse
`gen_ai.tool.*` for tool calls, so these names sit beside them.

## Questions for the group

1. Is `gen_ai.tool.call.intent` acceptable as Opt-In, or should it be
   Recommended when the agent gave one?
2. Should the feedback report be a span event only, an attribute group only,
   or both (this proposal: both, because backends differ in what they index)?
3. Is `gen_ai.feedback.type` the right name, given that `type` is also used
   in content items? `gen_ai.feedback.category` holds the bug category or the
   feature-request kind, and `type` tells which; one attribute for both keeps
   the dashboards simple.
4. Should `mcp.resource.contents` live in the MCP conventions beside
   `mcp.resource.uri`, or in `gen_ai` as a tool-result-like capture?
5. Should `mcp.client.name` and `mcp.client.version` also go on the
   `mcp.server.operation.duration` metric? Client names are a small set in
   practice, but a client can send any text, so this proposal keeps them on
   spans only.
6. Should the size metrics measure the JSON-RPC message, as the RPC
   conventions do, or the `result` of a `tools/call` only, which is what
   reaches the model? This proposal measures the message: one definition for
   every method, and the envelope is a few dozen bytes.

7. Should the tool-size gauges be one gauge with an attribute for the part
   (`definition`, `description`, `input_schema`)? This proposal uses three
   names, so that a sum over a gauge never adds a part to the whole.

## Reference implementation

`oodle-ai/oodle-sdk` (Python and TypeScript) records these names today, marked
as proposed, with golden fixtures that both languages pass.
