# SPDX-License-Identifier: Apache-2.0
"""Domain attribute rules that depend on time or on state between messages."""

from __future__ import annotations

import logging

import pytest
from opentelemetry.context import Context

from oodle_sdk.mcp import McpConfig, ProviderRequest
from oodle_sdk.mcp.config import resolve
from oodle_sdk.mcp.domain import PROVIDER_WARNING_INTERVAL_S, DomainAttributes


def _request() -> ProviderRequest:
    return ProviderRequest(method="tools/list", params={}, meta={})


def _domain(**options: object) -> DomainAttributes:
    return DomainAttributes(resolve(McpConfig(**options)))  # type: ignore[arg-type]


def _failing(_: ProviderRequest) -> dict[str, str]:
    raise RuntimeError("boom")


def test_the_first_warning_is_logged_right_after_boot(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    # A monotonic clock near zero must not look like a recent warning.
    monkeypatch.setattr("oodle_sdk.mcp.domain.time.monotonic", lambda: 1.0)
    domain = _domain(attributes_provider=_failing)

    with caplog.at_level(logging.WARNING, logger="oodle_sdk.mcp"):
        assert domain.for_message(_request(), None) == {}  # type: ignore[arg-type]

    assert [r.getMessage() for r in caplog.records] == [
        "attributes_provider failed: RuntimeError: boom"
    ]


def test_repeated_provider_failures_warn_once_per_interval(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    clock = {"now": 100.0}
    monkeypatch.setattr("oodle_sdk.mcp.domain.time.monotonic", lambda: clock["now"])
    domain = _domain(attributes_provider=_failing)

    with caplog.at_level(logging.WARNING, logger="oodle_sdk.mcp"):
        for _ in range(3):
            domain.for_message(_request(), Context())
        clock["now"] += PROVIDER_WARNING_INTERVAL_S
        domain.for_message(_request(), Context())

    assert len(caplog.records) == 2


def test_warning_state_is_per_instance(caplog: pytest.LogCaptureFixture) -> None:
    # Two servers in one process each warn about the same key.
    with caplog.at_level(logging.WARNING, logger="oodle_sdk.mcp"):
        _domain(attributes={"mcp.method.name": "x"})
        _domain(attributes={"mcp.method.name": "x"})

    assert [r.getMessage() for r in caplog.records] == [
        "domain attribute ignored: mcp.method.name is set by the SDK"
    ] * 2
