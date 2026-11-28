# SPDX-License-Identifier: Apache-2.0
"""Domain attribute rules that depend on time or on state between messages.

Each rule is observed through ``ServerCore.receive`` and the log, the way a
host sees it; the test does not reach into the resolver.
"""

from __future__ import annotations

import logging
import time
from typing import Any

import pytest
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from oodle_sdk.mcp import McpConfig, ProviderRequest
from oodle_sdk.mcp.core import ServerCore
from oodle_sdk.mcp.domain import PROVIDER_WARNING_INTERVAL_S
from oodle_sdk.mcp.message import TransportInfo

LOGGER = "oodle_sdk.mcp"


def _core(**options: Any) -> ServerCore:
    return ServerCore(McpConfig(**options), None)


def _receive(core: ServerCore) -> None:
    inbound = core.receive(
        {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
        TransportInfo(kind="stdio"),
    )
    inbound.complete({"jsonrpc": "2.0", "id": 1, "result": {"tools": []}})


def _failing(_: ProviderRequest) -> dict[str, str]:
    raise RuntimeError("boom")


def test_the_first_warning_is_logged_right_after_boot(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    # A monotonic clock near zero must not look like a recent warning.
    monkeypatch.setattr(time, "monotonic", lambda: 1.0)
    core = _core(attributes_provider=_failing)

    with caplog.at_level(logging.WARNING, logger=LOGGER):
        _receive(core)

    assert [r.getMessage() for r in caplog.records] == [
        "attributes_provider failed: RuntimeError: boom"
    ]


def test_repeated_provider_failures_warn_once_per_interval(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    clock = {"now": 100.0}
    monkeypatch.setattr(time, "monotonic", lambda: clock["now"])
    core = _core(attributes_provider=_failing)

    with caplog.at_level(logging.WARNING, logger=LOGGER):
        for _ in range(3):
            _receive(core)
        clock["now"] += PROVIDER_WARNING_INTERVAL_S
        _receive(core)

    assert len(caplog.records) == 2


def test_warning_state_is_per_instance(caplog: pytest.LogCaptureFixture) -> None:
    # Two servers in one process each warn about the same key.
    with caplog.at_level(logging.WARNING, logger=LOGGER):
        _core(attributes={"mcp.method.name": "x"})
        _core(attributes={"mcp.method.name": "x"})

    assert [r.getMessage() for r in caplog.records] == [
        "domain attribute ignored: mcp.method.name is set by the SDK"
    ] * 2


def test_an_empty_list_is_a_valid_attribute_value(
    caplog: pytest.LogCaptureFixture,
) -> None:
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    with caplog.at_level(logging.WARNING, logger=LOGGER):
        core = ServerCore(
            McpConfig(attributes={"example.tags": []}), None, tracer_provider=provider
        )
        _receive(core)

    assert not caplog.records
    (span,) = exporter.get_finished_spans()
    assert dict(span.attributes or {})["example.tags"] == ()
