# SPDX-License-Identifier: Apache-2.0
"""The SDK on a real ``mcp`` server and client, connected in one process.

The fixtures prove the contract on the pure core. These tests prove that the
library hooks feed the core: one span per message on each side, the
``_meta`` link between them (P8), handler spans under the server span (P4),
parents kept apart under concurrency (P5), and the session metrics.
"""

from __future__ import annotations

import asyncio
import json
from typing import Any

import pytest

from oodle_sdk.mcp import FeedbackConfig, McpInstrumentor, instrument, instrument_client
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
    assert dict(span.attributes or {})["error.type"] == "tool_error"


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

        task = asyncio.create_task(both())
        # Both handlers must be inside before either finishes.
        for _ in range(200):
            if (
                len(telemetry.spans_named("inner a") + telemetry.spans_named("inner b"))
                == 0
            ):
                await asyncio.sleep(0.005)
        lib.release(server)
        await task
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
    # Give the server loop its turn to unwind the connection.
    await asyncio.sleep(0)
    server_points = telemetry.metric_points("mcp.server.session.duration")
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
