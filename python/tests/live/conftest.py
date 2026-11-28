# SPDX-License-Identifier: Apache-2.0
"""Live tests: a real MCP library with the SDK attached, in one process.

These tests need the ``mcp`` package (and ``fastmcp`` for its tests). They
skip when the package is missing, so the fixture suite runs without it.
"""

from __future__ import annotations

import importlib.metadata
from dataclasses import dataclass, field
from typing import Any

import pytest
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.trace import ReadableSpan, TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from oodle_sdk.mcp import instrumentor


def mcp_major() -> int | None:
    try:
        return int(importlib.metadata.version("mcp").split(".", 1)[0])
    except importlib.metadata.PackageNotFoundError:
        return None


def has_fastmcp() -> bool:
    try:
        importlib.metadata.version("fastmcp")
    except importlib.metadata.PackageNotFoundError:
        return False
    return True


@dataclass
class Telemetry:
    tracer_provider: TracerProvider
    meter_provider: MeterProvider
    exporter: InMemorySpanExporter
    reader: InMemoryMetricReader
    hook_calls: list[Any] = field(default_factory=list)

    def spans(self) -> list[ReadableSpan]:
        return sorted(
            self.exporter.get_finished_spans(), key=lambda s: s.start_time or 0
        )

    def spans_named(self, name: str) -> list[ReadableSpan]:
        return [s for s in self.spans() if s.name == name]

    def metric_points(self, name: str) -> list[tuple[dict[str, Any], Any]]:
        out: list[tuple[dict[str, Any], Any]] = []
        data = self.reader.get_metrics_data()
        if data is None:
            return out
        for rm in data.resource_metrics:
            for sm in rm.scope_metrics:
                for metric in sm.metrics:
                    if metric.name != name:
                        continue
                    for point in metric.data.data_points:
                        value = getattr(point, "count", None)
                        if value is None:
                            value = point.value
                        out.append((dict(point.attributes or {}), value))
        return out


def make_telemetry() -> Telemetry:
    """One in-memory tracer and meter provider pair."""
    exporter = InMemorySpanExporter()
    tracer_provider = TracerProvider()
    tracer_provider.add_span_processor(SimpleSpanProcessor(exporter))
    reader = InMemoryMetricReader()
    meter_provider = MeterProvider(metric_readers=[reader])
    return Telemetry(tracer_provider, meter_provider, exporter, reader)


@pytest.fixture
def telemetry() -> Any:
    yield make_telemetry()
    # Every test leaves the library as it found it.
    instrumentor.uninstrument()
