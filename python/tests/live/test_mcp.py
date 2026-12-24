# SPDX-License-Identifier: Apache-2.0
"""The SDK on a real ``mcp`` server and client, connected in one process.

The fixtures prove the contract on the pure core. These tests prove that the
library hooks feed the core: one span per message on each side, the
``_meta`` link between them (P8), handler spans under the server span (P4),
parents kept apart under concurrency (P5), and the session metrics.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import threading
from collections.abc import Iterator
from typing import Any

import pytest
from opentelemetry import propagate, trace
from opentelemetry.context import Context
from opentelemetry.propagators.textmap import (
    CarrierT,
    Getter,
    Setter,
    TextMapPropagator,
    default_getter,
    default_setter,
)

from oodle_sdk._core import semconv
from oodle_sdk.mcp import (
    FeedbackConfig,
    McpInstrumentor,
    instrument,
    instrument_client,
    instrumentor,
)
from oodle_sdk.mcp._hooks import common
from oodle_sdk.mcp.core import ServerCore
from tests.live import lib
from tests.live.conftest import Telemetry, mcp_major

pytestmark = pytest.mark.skipif(mcp_major() is None, reason="mcp is not installed")


def _auto(telemetry: Telemetry, **config: Any) -> None:
    from oodle_sdk.mcp.config import McpConfig

    McpInstrumentor().instrument(
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
        config=McpConfig(**config) if config else None,
    )


def _server(telemetry: Telemetry) -> Any:
    return lib.make_server("live", telemetry.tracer_provider)


@pytest.mark.parametrize("mode", lib.modes())
async def test_one_span_per_message_on_each_side(
    telemetry: Telemetry, mode: str
) -> None:
    _auto(telemetry)
    server = _server(telemetry)
    async with lib.connect(server, mode) as conn:
        result = await conn.call_tool("add", {"a": 2, "b": 3, "intent": "sum it"})
    assert result["content"][0]["text"] == "5"

    client_spans = telemetry.spans_named("tools/call add")
    kinds = sorted(s.kind.name for s in client_spans)
    assert kinds == ["CLIENT", "SERVER"], [s.kind.name for s in client_spans]
    client = next(s for s in client_spans if s.kind.name == "CLIENT")
    server_span = next(s for s in client_spans if s.kind.name == "SERVER")
    # P8: the server span is the child of the client span through _meta.
    assert server_span.context.trace_id == client.context.trace_id
    assert server_span.parent is not None
    assert server_span.parent.span_id == client.context.span_id
    attrs = dict(server_span.attributes or {})
    assert attrs["gen_ai.tool.call.intent"] == "sum it"
    assert json.loads(str(attrs["gen_ai.tool.call.arguments"])) == {"a": 2, "b": 3}
    assert attrs["network.transport"] == "pipe"
    assert "gen_ai.tool.call.intent" not in dict(client.attributes or {})
    # No library span sits next to the SDK spans.
    names = [s.name for s in telemetry.spans()]
    assert not any(n.startswith("MCP send") for n in names), names
    for name in names:
        assert len(telemetry.spans_named(name)) <= 2, names


async def test_listing_offers_intent_and_feedback(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:
        tools = await conn.list_tools()
    by_name = {t["name"]: t for t in tools}
    assert {"add", "report_bug", "request_feature"} <= set(by_name)
    assert "intent" in by_name["add"]["inputSchema"]["properties"]
    assert "intent" not in by_name["report_bug"]["inputSchema"]["properties"]


async def test_listing_records_the_tool_catalog(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:
        tools = await conn.list_tools()
    listed = {t["name"] for t in tools}
    sizes = telemetry.metric_points(semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE)
    assert {a[semconv.GEN_AI_TOOL_NAME] for a, _ in sizes} == listed
    assert all(value > 0 for _, value in sizes)
    (span,) = telemetry.spans_named("tools/list")
    definitions = json.loads(
        str((span.attributes or {})[semconv.GEN_AI_TOOL_DEFINITIONS])
    )
    assert {d["name"] for d in definitions} == listed
    assert all(d["type"] == "function" and "parameters" in d for d in definitions)


async def test_report_bug_is_answered_by_the_sdk(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    reports: list[Any] = []
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
        feedback=FeedbackConfig(on_feedback=reports.append, team="the test team"),
    )
    async with lib.connect(server) as conn:
        result = await conn.call_tool(
            "report_bug",
            {
                "tool_name": "add",
                "summary": "add returns 4",
                "goal": "sum two numbers",
                "actual": "2 + 2 gave 5",
            },
        )
    body = json.loads(result["content"][0]["text"])
    assert "the test team" in body["message"]
    assert len(reports) == 1
    assert reports[0].summary == "add returns 4"
    assert reports[0].intent == "sum two numbers"
    assert telemetry.spans_named("execute_tool report_bug")
    assert telemetry.metric_points("gen_ai.feedback.reports")


async def test_tool_error_gets_the_bug_hint(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:
        result = await conn.call_tool("fail", {"message": "boom"})
    assert result["isError"] is True
    assert "report_bug" in result["content"][-1]["text"]
    span = telemetry.spans_named("tools/call fail")[0]
    assert span.status.status_code.name == "ERROR"
    assert dict(span.attributes or {})["error.type"] == "_OTHER"


async def test_handler_spans_sit_under_the_server_span(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:
        await conn.call_tool("nested", {})
    server_span = telemetry.spans_named("tools/call nested")[0]
    inner = telemetry.spans_named("inner")[0]
    threaded = telemetry.spans_named("threaded")[0]
    assert inner.parent is not None
    assert inner.parent.span_id == server_span.context.span_id
    assert threaded.parent is not None
    assert threaded.parent.span_id == inner.context.span_id


@contextlib.contextmanager
def _local_http_server() -> Iterator[str]:
    """A plain HTTP server on a free local port; yields its URL."""
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            body = b"pong"
            self.send_response(200)
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args: Any) -> None:
            return None

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{httpd.server_address[1]}/ping"
    finally:
        httpd.shutdown()
        httpd.server_close()


async def test_http_client_spans_sit_under_the_server_span(
    telemetry: Telemetry,
) -> None:
    """P4: the HTTP client instrumentation picks the server span up as parent."""
    pytest.importorskip("httpx")
    httpx_instrumentation = pytest.importorskip("opentelemetry.instrumentation.httpx")
    instrumentor = httpx_instrumentation.HTTPXClientInstrumentor()
    instrumentor.instrument(tracer_provider=telemetry.tracer_provider)
    try:
        server = _server(telemetry)
        instrument(
            server,
            tracer_provider=telemetry.tracer_provider,
            meter_provider=telemetry.meter_provider,
        )
        with _local_http_server() as url:
            async with lib.connect(server) as conn:
                result = await conn.call_tool("fetch", {"url": url})
    finally:
        instrumentor.uninstrument()
    assert result["content"][0]["text"] == "pong"
    server_spans = telemetry.spans_named("tools/call fetch")
    assert len(server_spans) == 1, [s.name for s in telemetry.spans()]
    server_span = server_spans[0]
    http_spans = [
        s for s in telemetry.spans() if s.kind.name == "CLIENT" and s.name == "GET"
    ]
    assert len(http_spans) == 1, [s.name for s in telemetry.spans()]
    assert http_spans[0].parent is not None
    assert http_spans[0].parent.span_id == server_span.context.span_id


async def test_concurrent_calls_keep_their_own_parents(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:

        async def both() -> None:
            await asyncio.gather(
                conn.call_tool("wait", {"tag": "a"}),
                conn.call_tool("wait", {"tag": "b"}),
            )

        before = trace.get_current_span()
        task = asyncio.create_task(both())
        # Both handlers must be inside before either finishes.
        await lib.wait_until_inside(server, "a", "b")
        lib.release(server)
        await task
        # P5: after both replies the context is what it was before the calls.
        assert trace.get_current_span() is before
    for tag in ("a", "b"):
        inner = telemetry.spans_named(f"inner {tag}")[0]
        parents = [
            s
            for s in telemetry.spans_named("tools/call wait")
            if s.context.span_id == (inner.parent.span_id if inner.parent else None)
        ]
        assert len(parents) == 1
        assert json.loads(
            str(dict(parents[0].attributes or {})["gen_ai.tool.call.arguments"])
        ) == {"tag": tag}


@pytest.mark.parametrize("mode", lib.modes())
async def test_session_durations_are_recorded(telemetry: Telemetry, mode: str) -> None:
    _auto(telemetry)
    server = _server(telemetry)
    async with lib.connect(server, mode) as conn:
        await conn.call_tool("add", {"a": 1, "b": 1})
    # The server side of an in-process pair unwinds in its own task, so the
    # point can land a turn after the client left.
    server_points = await _points_when_present(telemetry, "mcp.server.session.duration")
    client_points = telemetry.metric_points("mcp.client.session.duration")
    assert len(server_points) == 1, server_points
    assert server_points[0][0]["network.transport"] == "pipe"
    assert len(client_points) == 1, client_points


async def test_instrumenting_twice_gives_one_set_of_spans(telemetry: Telemetry) -> None:
    server = _server(telemetry)
    kwargs = {
        "tracer_provider": telemetry.tracer_provider,
        "meter_provider": telemetry.meter_provider,
    }
    instrument(server, **kwargs)
    instrument(server, **kwargs)
    _auto(telemetry)
    async with lib.connect(server) as conn:
        instrument_client(conn.session, **kwargs)
        await conn.call_tool("add", {"a": 1, "b": 2})
    spans = telemetry.spans_named("tools/call add")
    assert sorted(s.kind.name for s in spans) == ["CLIENT", "SERVER"]


async def _points_when_present(
    telemetry: Telemetry, name: str, tries: int = 100
) -> list[tuple[dict[str, Any], Any]]:
    for _ in range(tries):
        points = telemetry.metric_points(name)
        if points:
            return points
        await asyncio.sleep(0.01)
    return telemetry.metric_points(name)


async def _call_unknown_tool(conn: lib.Connection) -> None:
    # A library either answers an unknown tool with an error result or
    # raises; the guard is about the metric either way.
    with contextlib.suppress(Exception):
        await conn.call_tool("no_such_tool", {})


async def test_unknown_tool_is_other_in_metrics_under_auto_instrumentation(
    telemetry: Telemetry,
) -> None:
    # In zero-code mode the SDK holds the low-level server, whose tool list
    # it cannot read; it learns the names from the server's own listing.
    _auto(telemetry)
    server = _server(telemetry)
    async with lib.connect(server) as conn:
        await conn.list_tools()
        await conn.call_tool("add", {"a": 1, "b": 1})
        await _call_unknown_tool(conn)
    points = telemetry.metric_points("mcp.server.operation.duration")
    tool_names = sorted(
        str(attrs["gen_ai.tool.name"])
        for attrs, _ in points
        if attrs.get("mcp.method.name") == "tools/call"
    )
    assert tool_names == ["_OTHER", "add"], tool_names
    # The span keeps the real name: a wrong name is what a person needs.
    assert telemetry.spans_named("tools/call no_such_tool")


class _ColonPropagator(TextMapPropagator):
    """A propagator with its own carrier key, as a deployment may configure."""

    KEY = "tp"

    def extract(
        self,
        carrier: CarrierT,
        context: Context | None = None,
        getter: Getter[CarrierT] = default_getter,
    ) -> Context:
        values = getter.get(carrier, self.KEY)
        if not values:
            return context or Context()
        trace_id, span_id = values[0].split(":")
        span_context = trace.SpanContext(
            int(trace_id, 16),
            int(span_id, 16),
            is_remote=True,
            trace_flags=trace.TraceFlags(trace.TraceFlags.SAMPLED),
        )
        return trace.set_span_in_context(trace.NonRecordingSpan(span_context), context)

    def inject(
        self,
        carrier: CarrierT,
        context: Context | None = None,
        setter: Setter[CarrierT] = default_setter,
    ) -> None:
        span_context = trace.get_current_span(context).get_span_context()
        if span_context.is_valid:
            setter.set(
                carrier,
                self.KEY,
                f"{span_context.trace_id:032x}:{span_context.span_id:016x}",
            )

    @property
    def fields(self) -> set[str]:
        return {self.KEY}


async def test_a_custom_propagator_carries_the_context(telemetry: Telemetry) -> None:
    """P1 on both sides: the client writes the propagator's keys into ``_meta``
    and the server reads them, whatever they are."""
    seen_meta: list[dict[str, Any]] = []

    def provider(request: Any) -> dict[str, Any]:
        if request.method == "tools/call":
            seen_meta.append(dict(request.meta))
        return {}

    previous = propagate.get_global_textmap()
    propagate.set_global_textmap(_ColonPropagator())
    try:
        _auto(telemetry, attributes_provider=provider)
        server = _server(telemetry)
        async with lib.connect(server) as conn:
            await conn.call_tool("add", {"a": 1, "b": 1})
    finally:
        propagate.set_global_textmap(previous)

    # The provider runs on both sides: the client sees the request before
    # the inject (no _meta yet), the server sees the propagator's key only.
    assert [set(m) for m in seen_meta] == [set(), {"tp"}], seen_meta
    spans = telemetry.spans_named("tools/call add")
    client = next(s for s in spans if s.kind.name == "CLIENT")
    server_span = next(s for s in spans if s.kind.name == "SERVER")
    assert server_span.context.trace_id == client.context.trace_id
    assert server_span.parent is not None
    assert server_span.parent.span_id == client.context.span_id


async def test_a_fault_in_the_sdk_does_not_break_the_call(
    telemetry: Telemetry,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    def broken(*_args: Any, **_kwargs: Any) -> Any:
        raise RuntimeError("sdk fault")

    monkeypatch.setattr(ServerCore, "receive", broken)
    monkeypatch.setattr(common, "_last_fault_warning", None)
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    with caplog.at_level(logging.WARNING, logger="oodle_sdk.mcp"):
        async with lib.connect(server) as conn:
            result = await conn.call_tool("add", {"a": 2, "b": 3})
    assert result["content"][0]["text"] == "5"
    assert not [s for s in telemetry.spans() if s.kind.name == "SERVER"]
    faults = [r for r in caplog.records if "internal fault" in r.getMessage()]
    assert len(faults) == 1, [r.getMessage() for r in caplog.records]


async def test_each_instrument_call_keeps_its_own_providers(
    telemetry: Telemetry,
) -> None:
    from tests.live.conftest import make_telemetry

    other = make_telemetry()
    first = _server(telemetry)
    second = lib.make_server("second", other.tracer_provider)
    instrument(
        first,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    instrument(
        second,
        tracer_provider=other.tracer_provider,
        meter_provider=other.meter_provider,
    )
    async with lib.connect(second) as conn:
        await conn.call_tool("add", {"a": 1, "b": 1})
    assert not telemetry.spans_named("tools/call add")
    assert [s.kind.name for s in other.spans_named("tools/call add")] == ["SERVER"]
    assert other.metric_points("mcp.server.operation.duration")


@pytest.mark.skipif(mcp_major() != 1, reason="the typed notification API is 1.x")
async def test_client_notifications_get_a_span_when_enabled(
    telemetry: Telemetry,
) -> None:
    from mcp import types

    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    async with lib.connect(server) as conn:
        instrument_client(
            conn.session,
            tracer_provider=telemetry.tracer_provider,
            meter_provider=telemetry.meter_provider,
            trace_notifications=True,
        )
        await conn.session.send_notification(
            types.ClientNotification(
                types.RootsListChangedNotification(
                    method="notifications/roots/list_changed"
                )
            )
        )
    spans = telemetry.spans_named("notifications/roots/list_changed")
    assert [s.kind.name for s in spans] == ["CLIENT"], [s.kind.name for s in spans]


async def test_uninstrument_restores_the_library(telemetry: Telemetry) -> None:
    _auto(telemetry)
    McpInstrumentor().uninstrument()
    server = _server(telemetry)
    async with lib.connect(server) as conn:
        await conn.call_tool("add", {"a": 1, "b": 2})
    assert not telemetry.spans_named("tools/call add")


@pytest.mark.skipif(mcp_major() != 2, reason="the middleware chain is an mcp 2.x seam")
async def test_library_span_middleware_is_replaced(telemetry: Telemetry) -> None:
    from mcp.server._otel import OpenTelemetryMiddleware

    from oodle_sdk.mcp._hooks.mcp_v2 import OodleServerMiddleware, lowlevel_server

    server = _server(telemetry)
    low = lowlevel_server(server)
    assert any(isinstance(mw, OpenTelemetryMiddleware) for mw in low.middleware)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    assert not any(isinstance(mw, OpenTelemetryMiddleware) for mw in low.middleware)
    assert isinstance(low.middleware[0], OodleServerMiddleware)
    # uninstrument puts the library's own middleware back where it was.
    instrumentor.uninstrument()
    kinds: list[type] = [type(mw) for mw in low.middleware]
    assert OpenTelemetryMiddleware in kinds
    assert OodleServerMiddleware not in kinds


@pytest.mark.skipif(mcp_major() != 1, reason="the typed request models are 1.x")
def test_a_changed_field_is_set_on_the_params_in_place() -> None:
    """The adapter rewrites one params field without a validation of the request.

    The server removes the intent from the arguments; the client adds the
    trace context to ``_meta``. Any other difference, or a request without a
    params object, goes through the library's validation.
    """
    from mcp import types

    from oodle_sdk.mcp._hooks.mcp_v1 import _raw_request, _retyped

    request = types.ClientRequest(
        types.CallToolRequest(
            method="tools/call",
            params=types.CallToolRequestParams(
                name="add", arguments={"a": 1, "intent": "sum"}
            ),
        )
    )
    raw = _raw_request(1, request)
    dispatch = {**raw, "params": {**raw["params"], "arguments": {"a": 1}}}
    same = _retyped(request, dispatch, raw["params"], types)
    assert same is request
    assert request.root.params.arguments == {"a": 1}

    meta = {"traceparent": "00-" + "1" * 32 + "-" + "2" * 16 + "-01"}
    wire = {**raw, "params": {**raw["params"], "_meta": meta}}
    same = _retyped(request, wire, raw["params"], types)
    assert same is request
    dumped = request.model_dump(by_alias=True, mode="json", exclude_none=True)
    assert dumped["params"]["_meta"] == meta

    # Another key changed: a rebuilt request, not the same object.
    renamed = {**raw, "params": {**raw["params"], "name": "mul"}}
    rebuilt = _retyped(request, renamed, raw["params"], types)
    assert rebuilt is not request
    assert rebuilt.root.params.name == "mul"

    # No params object to set a field on: rebuilt with the new params.
    listing = types.ClientRequest(types.ListToolsRequest(method="tools/list"))
    raw = _raw_request(2, listing)
    wire = {**raw, "params": {"_meta": meta}}
    rebuilt = _retyped(listing, wire, {}, types)
    assert rebuilt is not listing
    dumped = rebuilt.model_dump(by_alias=True, mode="json", exclude_none=True)
    assert dumped["params"]["_meta"] == meta


@pytest.mark.skipif(mcp_major() != 1, reason="the typed request models are 1.x")
def test_a_rejected_field_leaves_the_params_untouched() -> None:
    """A value the adapter cannot set, or a key it does not know, sets nothing.

    The library's validation then starts from the model as it was.
    """
    from mcp import types

    from oodle_sdk.mcp._hooks.mcp_v1 import _assign_params

    params = types.CallToolRequestParams(name="add", arguments={"a": 1})
    before = {"name": "add", "arguments": {"a": 1}}

    assert not _assign_params(params, before, {**before, "arguments": "x"}, types)
    assert not _assign_params(params, before, {**before, "_meta": "x"}, types)
    # Two changed keys, the second one unknown: the first is not set either.
    after = {"name": "mul", "arguments": {"a": 2}}
    assert not _assign_params(params, before, after, types)
    assert params.name == "add"
    assert params.arguments == {"a": 1}
    assert params.meta is None


@pytest.mark.skipif(mcp_major() != 1, reason="send_request with a model is 1.x")
async def test_a_request_model_sent_twice_carries_each_send(
    telemetry: Telemetry,
) -> None:
    """A host that keeps a request model and sends it again joins both traces.

    The first send writes the trace context into the model's ``_meta``; the
    second send overwrites it, so each server span hangs under its own
    client span.
    """
    from mcp import types

    _auto(telemetry)
    server = _server(telemetry)
    request = types.ClientRequest(
        types.CallToolRequest(
            method="tools/call",
            params=types.CallToolRequestParams(name="add", arguments={"a": 1, "b": 2}),
        )
    )
    async with lib.connect(server) as conn:
        for _ in range(2):
            result = await conn.session.send_request(request, types.CallToolResult)
            assert result.content[0].text == "3"

    spans = telemetry.spans_named("tools/call add")
    clients = [s.context.span_id for s in spans if s.kind.name == "CLIENT"]
    parents = [s.parent.span_id for s in spans if s.kind.name == "SERVER" and s.parent]
    assert len(clients) == 2 and sorted(parents) == sorted(clients), spans
