# SPDX-License-Identifier: Apache-2.0
"""The cardinality guard of the client name, and the process identity."""

from __future__ import annotations

import os
import socket
from typing import Any

import pytest
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.resources import Resource

from oodle_sdk._core import semconv
from oodle_sdk.mcp.metrics import (
    MAX_CLIENT_NAMES,
    ClientNames,
    Instruments,
    host_name,
    process_instance_id,
    resource_attributes,
)


def test_client_names_keep_the_first_names_and_fold_the_rest() -> None:
    names = ClientNames(limit=2)
    assert names.admit("claude-code") == "claude-code"
    assert names.admit("cursor") == "cursor"
    assert names.admit("made-up-1") == semconv.OTHER
    assert names.admit("made-up-2") == semconv.OTHER


def test_a_kept_name_stays_kept_after_the_limit() -> None:
    names = ClientNames(limit=1)
    assert names.admit("claude-code") == "claude-code"
    assert names.admit("cursor") == semconv.OTHER
    assert names.admit("claude-code") == "claude-code"


def test_the_default_limit_is_twenty() -> None:
    names = ClientNames()
    kept = [names.admit(f"client-{i}") for i in range(MAX_CLIENT_NAMES + 5)]
    assert MAX_CLIENT_NAMES == 20
    assert kept[:20] == [f"client-{i}" for i in range(20)]
    assert kept[20:] == [semconv.OTHER] * 5


# -- process identity --------------------------------------------------------


def _points(reader: InMemoryMetricReader) -> list[dict[str, Any]]:
    data = reader.get_metrics_data()
    assert data is not None
    return [
        dict(point.attributes or {})
        for rm in data.resource_metrics
        for sm in rm.scope_metrics
        for metric in sm.metrics
        for point in metric.data.data_points
    ]


def _record_everything(instruments: Instruments) -> None:
    attrs = {semconv.MCP_METHOD_NAME: "tools/call"}
    instruments.server_duration.record(0.1, attrs)
    instruments.server_request_size.record(120, attrs)
    instruments.client_duration.record(0.1, attrs)
    instruments.server_session.record(3.0, {})
    instruments.feedback_reports.add(1, {semconv.GEN_AI_FEEDBACK_TYPE: "bug"})


def test_points_name_the_process_when_the_resource_does_not() -> None:
    reader = InMemoryMetricReader()
    provider = MeterProvider(
        metric_readers=[reader], resource=Resource({"service.name": "orders"})
    )
    _record_everything(Instruments(provider))
    points = _points(reader)
    assert len(points) == 5
    ids = {p[semconv.SERVICE_INSTANCE_ID] for p in points}
    assert ids == {f"{socket.gethostname()}:{os.getpid()}"}


def test_the_pod_name_of_the_resource_names_the_process() -> None:
    reader = InMemoryMetricReader()
    provider = MeterProvider(
        metric_readers=[reader],
        resource=Resource({"k8s.pod.name": "orders-7b6ff59889-x4k2p"}),
    )
    Instruments(provider).server_duration.record(0.1, {})
    assert _points(reader) == [
        {semconv.SERVICE_INSTANCE_ID: f"orders-7b6ff59889-x4k2p:{os.getpid()}"}
    ]


def test_the_container_name_joins_the_pod_name() -> None:
    assert (
        host_name({"k8s.pod.name": "pod-1", "k8s.container.name": "app"}) == "pod-1/app"
    )
    assert host_name({"k8s.pod.name": "pod-1"}) == "pod-1"
    assert host_name({"k8s.container.name": "app"}) == socket.gethostname()
    assert host_name(None) == socket.gethostname()


def test_points_carry_no_id_when_the_resource_names_the_process() -> None:
    reader = InMemoryMetricReader()
    provider = MeterProvider(
        metric_readers=[reader],
        resource=Resource({"service.name": "orders", "service.instance.id": "pod-1"}),
    )
    _record_everything(Instruments(provider))
    assert all(semconv.SERVICE_INSTANCE_ID not in p for p in _points(reader))


def test_a_provider_that_hides_its_resource_gets_the_id() -> None:
    assert resource_attributes(object()) is None


def test_a_host_value_for_the_id_is_kept() -> None:
    reader = InMemoryMetricReader()
    provider = MeterProvider(metric_readers=[reader], resource=Resource({}))
    Instruments(provider).server_duration.record(
        0.1, {semconv.SERVICE_INSTANCE_ID: "host-chosen"}
    )
    assert _points(reader) == [{semconv.SERVICE_INSTANCE_ID: "host-chosen"}]


def test_the_id_is_new_after_a_fork(monkeypatch: pytest.MonkeyPatch) -> None:
    parent = process_instance_id("pod-1")
    assert parent == f"pod-1:{os.getpid()}"
    monkeypatch.setattr(os, "getpid", lambda: 4242)
    assert process_instance_id("pod-1") == "pod-1:4242"
