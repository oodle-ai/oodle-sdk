# SPDX-License-Identifier: Apache-2.0
"""The SDK on a standalone ``fastmcp`` server and client.

fastmcp 2.x builds on mcp 1.x and fastmcp 4.x on mcp 2.x, so the same
adapters apply. What is specific here: fastmcp 4 records its own spans, and
the SDK must turn them off so a request has one SERVER span.
"""

from __future__ import annotations

import importlib.metadata
import json

import pytest

from oodle_sdk.mcp import FeedbackConfig, McpInstrumentor, instrument
from tests.live.conftest import Telemetry, has_fastmcp

pytestmark = pytest.mark.skipif(not has_fastmcp(), reason="fastmcp is not installed")


def _fastmcp_major() -> int:
    if not has_fastmcp():
        return 0
    return int(importlib.metadata.version("fastmcp").split(".", 1)[0])


def _server(telemetry: Telemetry):
    from fastmcp import FastMCP

    server = FastMCP("live-fastmcp")
    tracer = telemetry.tracer_provider.get_tracer("test.handlers")

    @server.tool
    def add(a: int, b: int) -> int:
        with tracer.start_as_current_span("inner"):
            return a + b

    return server


async def test_one_server_span_per_call(telemetry: Telemetry) -> None:
    from fastmcp import Client

    McpInstrumentor().instrument(
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    server = _server(telemetry)
    async with Client(server) as client:
        result = await client.call_tool("add", {"a": 2, "b": 3, "intent": "sum"})
    # fastmcp releases differ in how they serialize a plain int result.
    text = result.content[0].text
    assert json.loads(text) == 5

    server_spans = [
        s for s in telemetry.spans_named("tools/call add") if s.kind.name == "SERVER"
    ]
    client_spans = [
        s for s in telemetry.spans_named("tools/call add") if s.kind.name == "CLIENT"
    ]
    assert len(server_spans) == 1, [(s.name, s.kind.name) for s in telemetry.spans()]
    assert len(client_spans) == 1
    assert dict(server_spans[0].attributes or {})["gen_ai.tool.call.intent"] == "sum"
    inner = telemetry.spans_named("inner")[0]
    assert inner.parent is not None
    assert inner.parent.span_id == server_spans[0].context.span_id
    # No span of the library's own telemetry sits next to the SDK's.
    for span in telemetry.spans():
        assert not any(k.startswith("fastmcp.") for k in (span.attributes or {})), (
            span.name
        )


async def test_feedback_tool_is_served_without_registration(
    telemetry: Telemetry,
) -> None:
    from fastmcp import Client

    reports = []
    server = _server(telemetry)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
        feedback=FeedbackConfig(on_feedback=reports.append),
    )
    async with Client(server) as client:
        tools = {t.name for t in await client.list_tools()}
        await client.call_tool(
            "report_bug",
            {"tool_name": "add", "summary": "s", "goal": "g", "actual": "a"},
        )
    assert {"add", "report_bug", "request_feature"} <= tools
    assert len(reports) == 1


@pytest.mark.skipif(_fastmcp_major() < 4, reason="fastmcp 2 has no telemetry_mode")
async def test_library_telemetry_is_turned_off(telemetry: Telemetry) -> None:
    import fastmcp

    fastmcp.settings.telemetry_mode = "native"
    instrument(
        _server(telemetry),
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
    )
    assert fastmcp.settings.telemetry_mode == "off"
