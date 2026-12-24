# SPDX-License-Identifier: Apache-2.0
"""The tool catalog: its switch, its limit and one point per tool and process."""

from __future__ import annotations

from typing import Any

import pytest
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import (
    InMemorySpanExporter,
)

from oodle_sdk._core import semconv
from oodle_sdk.mcp import McpConfig, ServerCore, TransportInfo
from oodle_sdk.mcp.catalog import ToolCatalog
from oodle_sdk.mcp.config import ENV_CAPTURE_TOOL_DEFINITIONS, resolve

PLAIN = McpConfig(intent=False, feedback=False)


def _providers() -> tuple[TracerProvider, InMemorySpanExporter, MeterProvider, Any]:
    exporter = InMemorySpanExporter()
    tracer_provider = TracerProvider()
    tracer_provider.add_span_processor(SimpleSpanProcessor(exporter))
    reader = InMemoryMetricReader()
    meter_provider = MeterProvider(
        metric_readers=[reader],
        resource=Resource({semconv.SERVICE_INSTANCE_ID: "test"}),
    )
    return tracer_provider, exporter, meter_provider, reader


def _list(core: ServerCore, tools: list[dict[str, Any]]) -> None:
    inbound = core.receive(
        {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
        TransportInfo(kind="stdio"),
    )
    with inbound:
        inbound.complete({"jsonrpc": "2.0", "id": 1, "result": {"tools": tools}})


def _gauge(reader: InMemoryMetricReader, name: str) -> list[tuple[str, int]]:
    data = reader.get_metrics_data()
    if data is None:
        return []
    return sorted(
        (str((point.attributes or {})[semconv.GEN_AI_TOOL_NAME]), int(point.value))
        for rm in data.resource_metrics
        for sm in rm.scope_metrics
        for metric in sm.metrics
        if metric.name == name
        for point in metric.data.data_points
    )


def test_the_environment_turns_the_definitions_off(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv(ENV_CAPTURE_TOOL_DEFINITIONS, "false")
    assert resolve().capture_tool_definitions is False


def test_the_environment_does_not_turn_the_definitions_on(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv(ENV_CAPTURE_TOOL_DEFINITIONS, "true")
    assert (
        resolve(McpConfig(capture_tool_definitions=False)).capture_tool_definitions
        is False
    )


def test_content_capture_off_keeps_the_definitions() -> None:
    assert resolve(McpConfig(capture_content=False)).capture_tool_definitions is True


def test_the_catalog_keeps_the_first_names_up_to_its_limit() -> None:
    catalog = ToolCatalog(limit=2)
    catalog.update([{"name": "a"}, {"name": "b"}, {"name": "c"}])
    catalog.update([{"name": "a", "description": "now longer"}, {"name": "d"}])
    snapshot = catalog.snapshot()
    assert sorted(snapshot) == ["a", "b"]
    assert snapshot["a"].description == len("now longer")


def test_two_cores_on_one_meter_give_one_point_for_each_tool() -> None:
    tracer_provider, _, meter_provider, reader = _providers()
    first = ServerCore(
        PLAIN, tracer_provider=tracer_provider, meter_provider=meter_provider
    )
    second = ServerCore(
        PLAIN, tracer_provider=tracer_provider, meter_provider=meter_provider
    )
    _list(first, [{"name": "search", "description": "short"}])
    _list(second, [{"name": "search", "description": "a longer text"}, {"name": "x"}])
    assert _gauge(reader, semconv.METRIC_SERVER_TOOL_DESCRIPTION_SIZE) == [
        ("search", len("a longer text")),
        ("x", 0),
    ]


def test_the_gauges_report_after_every_collection_without_a_new_listing() -> None:
    tracer_provider, _, meter_provider, reader = _providers()
    core = ServerCore(
        PLAIN, tracer_provider=tracer_provider, meter_provider=meter_provider
    )
    _list(core, [{"name": "search", "inputSchema": {"type": "object"}}])
    expected = [("search", len('{"type":"object"}'))]
    assert _gauge(reader, semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE) == expected
    assert _gauge(reader, semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE) == expected


def test_no_listing_gives_no_point() -> None:
    tracer_provider, _, meter_provider, reader = _providers()
    ServerCore(PLAIN, tracer_provider=tracer_provider, meter_provider=meter_provider)
    assert _gauge(reader, semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE) == []
