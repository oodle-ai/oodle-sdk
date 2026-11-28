# Trace context propagation

These nine rules make an agent prompt and every tool call it makes one trace.
Each rule has an id. Each language has **one test per rule**, named after the
rule, and the fixtures that cover the static part of a rule cite the id in
their `rules` list.

## P1. Client inject

Each outgoing request and notification gets the context of the client span in
`params._meta`. The **configured global propagator** writes it, so with the
default W3C propagators the keys are `traceparent`, `tracestate` and
`baggage`, unprefixed (SEP-414). The SDK **overwrites** the keys that the
configured propagator owns (its `fields`), because a stale `traceparent` that
the caller copied from another message would make the server span a child of
the wrong span and break the trace in silence. Every other key the caller put
in `_meta` stays.

*Test:* send a `tools/call` with `_meta: {"x-app": "kept", "traceparent":
<stale>}` under a recording parent span; the message on the wire has
`traceparent` equal to the client span's context (the stale value is gone),
`x-app` is still `kept`, and when the caller set baggage, `baggage` is present
too. With a non-default global propagator (a test
propagator that writes key `tp`), the key `tp` appears and `traceparent` does
not.

## P2. Server parent order

The parent of the server span is the first of:

- (a) the context extracted from `params._meta` of this message;
- (b) the context extracted from the HTTP headers of the request that carried
  this message (streamable HTTP, SSE);
- (c) the ambient context.

When (a) is the parent and (b) or (c) holds a valid span context, the server
span **links** that context. The conventions ask for the link because the HTTP
server span and the MCP span are in different traces, and the link is the
way back to the HTTP trace.

*Test:* one request with `traceparent` in both `_meta` and the HTTP headers;
the span's trace id is the `_meta` one and it has one link whose trace id is
the HTTP one. A second request with headers only has the HTTP trace id as
parent and no link.

## P3. No stale parent on stateful sessions

On a stateful streamable HTTP server, the session runs in a task that the
first request started, so the ambient context inside that task is the span of
the **first** request. The SDK must take (b) from the request that carried
the message, never from the task's ambient context, and must not use (c)
at all on such a session: a message with neither (a) nor (b) starts a new
root, and when (a) is the parent there is no link to (c). The library
adapter knows when it builds a session that one task will serve every
message of it (a stateful streamable HTTP session, a legacy SSE session) and
marks the transport; the core does not infer it from a header. In the
fixtures a session id marks such a session. On stateless HTTP and on stdio
the ambient context is the context of the message itself, and (c) applies
as P2 says.

*Test:* open one stateful session and send two requests with two different
`traceparent` headers and no `_meta`; the two server spans have two different
parents, each equal to its own request's header. A third request with no
`traceparent` and no `_meta` is a new root.

## P4. The server span is current inside the handler

Inside the handler, the server span is the current span. Spans the handler
starts are its children. HTTP calls the handler makes through `requests`,
`httpx`, `fetch` or `undici` auto-instrumentation are its children too, and
carry its `traceparent` downstream. This holds on worker threads
(`asyncio.to_thread`, `run_in_executor`) and across async continuations
(`await`, promise chains).

*Test:* a tool handler starts a child span, then calls a local HTTP server
through the instrumented client from a worker thread. The child span and the
HTTP client span have the server span as parent. The local HTTP server
received a `traceparent` with the server span's trace id.

## P5. Detach after each message

The context attached for a message is detached when the reply is handed to
the transport. Concurrent requests never see each other's context.

*Test:* two concurrent `tools/call` requests whose handlers wait on each other
(a barrier) and each read the current span; each reads its own span, and after
both replies the current span is the one that was current before.

## P6. Invalid and unsampled parents

An invalid `traceparent` in `_meta` (bad version, bad length, all-zero ids) is
ignored: the parent falls back to (b), then (c). An unsampled parent
(`traceparent` ending in `-00`) gives an unsampled server span under a
`ParentBased` sampler, so the span is not exported.

*Test:* a request with `_meta.traceparent = "00-xyz-abc-01"` and a valid HTTP
header has the HTTP trace id as parent and no link; a request whose `_meta`
`traceparent` ends in `-00` produces no exported span while the metric is
still recorded.

## P7. Baggage reaches the handler

Baggage from `_meta` (or from the HTTP headers when they are the parent) is
in the handler's context: `baggage.get_baggage("k")` /
`propagation.getBaggage(context.active())` returns the value.

*Test:* `_meta: {"traceparent": ..., "baggage": "userId=alice"}`; the handler
reads `userId` = `alice`.

## P8. stdio

On stdio there is no HTTP context: the parent is (a), else (c), else a new
root. There is never a link, and `network.transport` is `pipe`.

*Test:* over an in-memory stdio pair, a request with `_meta.traceparent` has
that trace id and no links; a request without `_meta`, with no ambient span,
starts a new trace (no parent, no links).

## P9. Cross-language

A TypeScript client with a Python server, and a Python client with a
TypeScript server, give one trace id with the client span as the parent of the
server span.

*Test:* phase 4 end-to-end, over stdio and over streamable HTTP; both
directions.

## Fixture coverage

The validator derives this table from the `rules` list of each fixture and
fails when the two differ, and when a rule has neither a fixture nor a live
test.

| Rule | Fixtures | Also needs a live test |
| --- | --- | --- |
| P1 | `client_tools_call_injects_meta` | yes: `test_a_custom_propagator_carries_the_context` (Python), `a custom propagator carries the context` (TypeScript); a propagator with its own `_meta` key, read by the server |
| P2 | `propagation_http_header_wins_over_ambient`, `propagation_meta_wins_over_http_and_links_it`, `tools_call_records_arguments_result_and_intent` | |
| P3 | `propagation_each_request_has_its_own_http_parent`, `propagation_stateful_session_ignores_ambient` | yes: `test_each_request_takes_its_own_http_parent` (Python), `streamable HTTP: each request takes its own HTTP parent...` (TypeScript); both drive a stateful session with raw HTTP requests |
| P4 | | yes: `test_handler_spans_sit_under_the_server_span` (threads), `test_http_client_spans_sit_under_the_server_span` (an `httpx` client span under the server span; skips on `mcp>=2`, which depends on `httpx2`) |
| P5 | | yes: `test_concurrent_calls_keep_their_own_parents` |
| P6 | `propagation_invalid_traceparent_falls_back`, `propagation_unsampled_parent_is_not_exported` | |
| P7 | `propagation_baggage_reaches_the_handler` | |
| P8 | `propagation_stdio_new_root_without_meta` | yes: `test_one_span_per_message_on_each_side` (in-memory pair) |
| P9 | | yes: cross-language |
