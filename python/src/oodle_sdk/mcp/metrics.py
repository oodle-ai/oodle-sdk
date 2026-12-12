# SPDX-License-Identifier: Apache-2.0
"""The instruments of the MCP module, created lazily on the given MeterProvider."""

from __future__ import annotations

import threading
from collections.abc import Container
from typing import Any

from opentelemetry import metrics
from opentelemetry.metrics import Counter, Histogram, MeterProvider

from oodle_sdk import __version__
from oodle_sdk._core import semconv

SCOPE_NAME = "oodle_sdk.mcp"


class Instruments:
    def __init__(self, provider: MeterProvider | None) -> None:
        meter = (provider or metrics.get_meter_provider()).get_meter(
            SCOPE_NAME, __version__
        )
        self._meter = meter
        self._server_duration: Histogram | None = None
        self._client_duration: Histogram | None = None
        self._server_session: Histogram | None = None
        self._client_session: Histogram | None = None
        self._server_request_size: Histogram | None = None
        self._server_response_size: Histogram | None = None
        self._client_request_size: Histogram | None = None
        self._client_response_size: Histogram | None = None
        self._feedback: Counter | None = None

    def _histogram(self, name: str, description: str) -> Histogram:
        return self._meter.create_histogram(
            name,
            unit="s",
            description=description,
            explicit_bucket_boundaries_advisory=list(semconv.DURATION_BUCKETS),
        )

    def _size_histogram(self, name: str, description: str) -> Histogram:
        return self._meter.create_histogram(
            name,
            unit="By",
            description=description,
            explicit_bucket_boundaries_advisory=list(semconv.SIZE_BUCKETS),
        )

    @property
    def server_duration(self) -> Histogram:
        if self._server_duration is None:
            self._server_duration = self._histogram(
                semconv.METRIC_SERVER_OPERATION_DURATION,
                "MCP request or notification duration as observed on the receiver",
            )
        return self._server_duration

    @property
    def client_duration(self) -> Histogram:
        if self._client_duration is None:
            self._client_duration = self._histogram(
                semconv.METRIC_CLIENT_OPERATION_DURATION,
                "MCP request or notification duration as observed on the sender",
            )
        return self._client_duration

    @property
    def server_session(self) -> Histogram:
        if self._server_session is None:
            self._server_session = self._histogram(
                semconv.METRIC_SERVER_SESSION_DURATION,
                "The duration of the MCP session as observed on the MCP server",
            )
        return self._server_session

    @property
    def client_session(self) -> Histogram:
        if self._client_session is None:
            self._client_session = self._histogram(
                semconv.METRIC_CLIENT_SESSION_DURATION,
                "The duration of the MCP session as observed on the MCP client",
            )
        return self._client_session

    @property
    def server_request_size(self) -> Histogram:
        if self._server_request_size is None:
            self._server_request_size = self._size_histogram(
                semconv.METRIC_SERVER_REQUEST_SIZE,
                "Size of the MCP request messages as observed on the receiver",
            )
        return self._server_request_size

    @property
    def server_response_size(self) -> Histogram:
        if self._server_response_size is None:
            self._server_response_size = self._size_histogram(
                semconv.METRIC_SERVER_RESPONSE_SIZE,
                "Size of the MCP reply messages as observed on the server",
            )
        return self._server_response_size

    @property
    def client_request_size(self) -> Histogram:
        if self._client_request_size is None:
            self._client_request_size = self._size_histogram(
                semconv.METRIC_CLIENT_REQUEST_SIZE,
                "Size of the MCP request messages as observed on the sender",
            )
        return self._client_request_size

    @property
    def client_response_size(self) -> Histogram:
        if self._client_response_size is None:
            self._client_response_size = self._size_histogram(
                semconv.METRIC_CLIENT_RESPONSE_SIZE,
                "Size of the MCP reply messages as observed on the client",
            )
        return self._client_response_size

    @property
    def feedback_reports(self) -> Counter:
        if self._feedback is None:
            self._feedback = self._meter.create_counter(
                semconv.METRIC_GEN_AI_FEEDBACK_REPORTS,
                unit="{report}",
                description="Feedback reports that agents sent",
            )
        return self._feedback


def guard(value: str | None, known: Container[str] | None) -> str | None:
    """Keep a value the server knows; replace any other with _OTHER.

    ``known`` is None when the set is not known yet (a client before its
    first listing); then every value passes.
    """
    if value is None or known is None:
        return value
    return value if value in known else semconv.OTHER


# How many client names a server keeps as metric values. A client chooses
# its own name, so the names are not a known set; the first ones a process
# sees are the coding agents that call it, and later names go to _OTHER so a
# stream of made-up names cannot make a series for each.
MAX_CLIENT_NAMES = 20


class ClientNames:
    """The client names a server keeps on its metrics (spec section 10)."""

    __slots__ = ("_limit", "_lock", "_names")

    def __init__(self, limit: int = MAX_CLIENT_NAMES) -> None:
        self._limit = limit
        self._lock = threading.Lock()
        self._names: set[str] = set()

    def admit(self, name: str) -> str:
        """The name, when it is one of the first ``limit`` names; else _OTHER."""
        if name in self._names:
            return name
        with self._lock:
            if name in self._names:
                return name
            if len(self._names) >= self._limit:
                return semconv.OTHER
            self._names.add(name)
            return name


def metric_attributes(
    span_attributes: dict[str, Any],
    *,
    known_tools: Container[str] | None,
    known_prompts: Container[str] | None,
    domain: dict[str, Any],
) -> dict[str, Any]:
    """The duration-metric attributes of one message."""
    out: dict[str, Any] = {}
    method = span_attributes.get(semconv.MCP_METHOD_NAME)
    if isinstance(method, str):
        out[semconv.MCP_METHOD_NAME] = guard(method, semconv.KNOWN_METHODS)
    tool = span_attributes.get(semconv.GEN_AI_TOOL_NAME)
    if isinstance(tool, str):
        out[semconv.GEN_AI_TOOL_NAME] = guard(tool, known_tools)
    prompt = span_attributes.get(semconv.GEN_AI_PROMPT_NAME)
    if isinstance(prompt, str):
        out[semconv.GEN_AI_PROMPT_NAME] = guard(prompt, known_prompts)
    for key in (
        semconv.GEN_AI_OPERATION_NAME,
        semconv.ERROR_TYPE,
        semconv.RPC_STATUS_CODE,
        semconv.MCP_PROTOCOL_VERSION,
        semconv.NETWORK_TRANSPORT,
        semconv.NETWORK_PROTOCOL_NAME,
        semconv.NETWORK_PROTOCOL_VERSION,
        semconv.SERVER_ADDRESS,
        semconv.SERVER_PORT,
    ):
        if key in span_attributes:
            out[key] = span_attributes[key]
    out.update(domain)
    return out
