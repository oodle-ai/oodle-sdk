# Golden fixtures

Each file in this directory is one JSON-RPC exchange and everything the SDK
core must produce for it: the rewritten messages, the spans, the metric
points, the log lines and the hook calls. Both language packages run every
fixture. `fixture.schema.json` is the format; `uv run
spec/tools/validate_fixtures.py` checks the files against it.

## Why the fixtures run through the core, not through a live library

How a library answers an unknown tool, or whether it turns a handler exception
into an `isError` result or a JSON-RPC error, differs by library and version.
A fixture that depended on that would be true for one version only. So a
fixture gives both the request and the reply, and the harness feeds them to
the **core**. The core is the pure part of the SDK: it chooses the parent,
starts and ends the span, removes the intent, answers the feedback tools,
rewrites the listing, and records the metrics. The version matrix tests prove
that each library hook feeds the core correctly.

## The harness contract

For each fixture, in each language:

1. Build a `TracerProvider` with an in-memory exporter and a `ParentBased`
   sampler over `ALWAYS_ON`, and a `MeterProvider` with an in-memory reader.
   Register the propagators `tracecontext` and `baggage` as the global
   propagator. Capture log records of the logger `oodle_sdk.mcp.feedback` and
   the calls of an `on_feedback` hook.
2. Create the core with `config` and with the `server` registry (the tool,
   prompt and resource names the server has, and the listing it produces).
   Options not given take their defaults. When `config.attributes_provider`
   is given, install a provider that returns that map after it resolves the
   `$header`, `$meta` and `$tool_name` values from the request it receives;
   with `$raise` the provider raises an error of that class name, and with
   `$return` it returns that value as it is. Capture `WARNING` records of the
   logger `oodle_sdk.mcp` too.
3. Set the ambient context from `ambient`: when `ambient.traceparent` is
   present, make the span context it names current (as a remote,
   non-recording span). With `ambient.baggage`, set that baggage too. No
   `ambient` means an empty context.
4. For each item of `exchange`, in order:
   - **server side:** give `request` to the core together with the
     `transport` facts; the core returns the request the handler would see,
     which must match `expect.handler_requests[i]` (a `null` there means the
     core did not dispatch, because it answered itself or dropped a
     notification). Then give `reply` to the core (a `null` reply means
     "nothing came back", as for a notification); the core returns the reply
     the client sees, which must match `expect.replies[i]`. While the
     handler runs, the harness records the baggage and the current span it
     sees; they must match `expect.handler_context[i]` when given.
   - **client side:** give `request` to the core; the message that goes on
     the wire must match `expect.sent_requests[i]`. Then give `reply` to the
     core; the reply the caller sees must match `expect.replies[i]`.
5. After the exchange, the finished spans must match `expect.spans` (same
   count, same order of start), the metric points must match
   `expect.metrics`, the log records must match `expect.log`, and the hook
   calls must match `expect.feedback_hook`.

## Matching

Expected values match **structurally**:

- An object matches when every expected key matches; extra actual keys are
  allowed, except where `absent_attributes` or `$absent` says otherwise.
- An array matches element by element, and the lengths must be equal.
- A scalar matches by equality.
- An object with exactly one `$` key is a matcher:

| Matcher | Meaning |
| --- | --- |
| `{"$any": true}` | Any value, but the key must exist. |
| `{"$absent": true}` | The key must not exist. |
| `{"$regex": "..."}` | A string that matches the regular expression (search, not full match; anchor with `^` and `$`). |
| `{"$startsWith": "..."}` | A string with that prefix. |
| `{"$contains": "..."}` | A string that contains that text. |
| `{"$json": <value>}` | A JSON string whose parsed value matches `<value>` structurally. |
| `{"$length": n}` | A string of exactly `n` characters. |
| `{"$traceparentOf": "<span name>"}` | A W3C `traceparent` whose trace id and span id are those of the expected span with that name. |

## Span expectations

| Field | Meaning |
| --- | --- |
| `name`, `kind` | Exact. |
| `status.code` | `UNSET`, `OK` or `ERROR`. `status.description` is matched when given. |
| `parent` | `"none"`: no parent. `"ambient"`: the ambient span context. `"meta"`: the span context from `_meta.traceparent` of the request. `{"span": "<name>"}`: the expected span with that name. |
| `trace_id` | The 32-hex trace id, or a matcher. |
| `links` | The list of linked contexts, in order: `"ambient"` or `"meta"`. An empty list means no links. |
| `attributes` | Structural match on the attribute map. |
| `absent_attributes` | Keys that must not be on the span. |
| `events` | Element-wise on the span events: `name` exact, `attributes` structural. |

A span that is not sampled is not exported; a fixture that expects none says
so with an empty `spans` list.

## Metric expectations

| Field | Meaning |
| --- | --- |
| `name` | The instrument name. |
| `attributes` | Exact match on the attribute set of the data point: every expected key present with its value, and no other key. |
| `count` | Histograms: the number of recordings in that point. |
| `value` | Counters: the sum. |

Points that the fixture does not list may exist only for instruments it does
not name at all; for a named instrument, the listed points are all of them.

## Session metrics

`mcp.server.session.duration` and `mcp.client.session.duration` depend on a
session start and end, which an exchange does not model. The matrix tests
cover them.

## Identifiers used in the fixtures

| Id | Value | Role |
| --- | --- | --- |
| Ambient (HTTP) trace | `4bf92f3577b34da6a3ce929d0e0e4736` | The HTTP server span of the transport, or the caller's span on the client side. |
| Ambient span | `00f067aa0ba902b7` | |
| `_meta` trace | `0af7651916cd43dd8448eb211c80319c` | The client span of the MCP client. |
| `_meta` span | `b7ad6b7169203331` | |
