# SPDX-License-Identifier: Apache-2.0
"""The instruments of the MCP module, created lazily on the given MeterProvider."""

from __future__ import annotations

import os
import threading
import uuid
from collections.abc import Container, Mapping
from typing import Any, cast

from opentelemetry import metrics
from opentelemetry.metrics import Counter, Histogram, MeterProvider
from opentelemetry.util.types import Attributes

from oodle_sdk import __version__
from oodle_sdk._core import semconv

SCOPE_NAME = "oodle_sdk.mcp"


class _ProcessId:
    """A random id of this process, new after a fork.

    A prefork server (gunicorn, uvicorn workers) loads the SDK in the
    parent and serves in the children; an id made once in the parent
    would be the same in every child.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._id = ""
        self._pid = -1

    def get(self) -> str:
        pid = os.getpid()
        with self._lock:
            if self._pid != pid:
                self._id = str(uuid.uuid4())
                self._pid = pid
            return self._id


_process_id = _ProcessId()


def process_instance_id() -> str:
    """The id of this process on the metric points (see ``_Identity``)."""
    return _process_id.get()


def resource_has_instance_id(provider: object) -> bool | None:
    """Whether the provider's resource names this process.

    None when the provider does not show its resource. The OpenTelemetry
    SDK keeps it in a private field; a field that moves or a provider of
    another kind gives None, and the caller then names the process
    itself.
    """
    config = getattr(provider, "_sdk_config", None)
    resource = getattr(config, "resource", None)
    attributes: object = getattr(resource, "attributes", None)
    if not isinstance(attributes, Mapping):
        return None
    found: Mapping[str, object] = cast("Mapping[str, object]", attributes)
    return bool(found.get(semconv.SERVICE_INSTANCE_ID))


class _Identity:
    """Adds service.instance.id to each point when the resource lacks it.

    Every replica of a service exports the same resource when nothing
    names the process. Their cumulative series then have the same
    identity, and the backend reads the counts of one replica after
    the other as resets. The id keeps one series for each process
    (spec section 5, "Process identity").
    """

    def __init__(self, provider: MeterProvider | None) -> None:
        self._provider = provider
        self._needed: bool | None = None

    def _needs_id(self) -> bool:
        if self._needed is None:
            # Read at the first point, not at start: a host often sets
            # the global provider after it imports the instrumented code.
            provider = self._provider or metrics.get_meter_provider()
            has_id = resource_has_instance_id(provider)
            self._needed = not has_id
        return self._needed

    def stamp(self, attributes: Attributes) -> Attributes:
        if not self._needs_id():
            return attributes
        out = dict(attributes or {})
        out.setdefault(semconv.SERVICE_INSTANCE_ID, process_instance_id())
        return out


class StampedHistogram:
    """A histogram that records with the process identity."""

    __slots__ = ("_histogram", "_identity")

    def __init__(self, histogram: Histogram, identity: _Identity) -> None:
        self._histogram = histogram
        self._identity = identity

    def record(self, amount: float, attributes: Attributes = None) -> None:
        self._histogram.record(amount, self._identity.stamp(attributes))


class StampedCounter:
    """A counter that adds with the process identity."""

    __slots__ = ("_counter", "_identity")

    def __init__(self, counter: Counter, identity: _Identity) -> None:
        self._counter = counter
        self._identity = identity

    def add(self, amount: float, attributes: Attributes = None) -> None:
        self._counter.add(amount, self._identity.stamp(attributes))


class Instruments:
    def __init__(self, provider: MeterProvider | None) -> None:
        meter = (provider or metrics.get_meter_provider()).get_meter(
            SCOPE_NAME, __version__
        )
        self._meter = meter
        self._identity = _Identity(provider)
        self._server_duration: StampedHistogram | None = None
        self._client_duration: StampedHistogram | None = None
        self._server_session: StampedHistogram | None = None
        self._client_session: StampedHistogram | None = None
        self._server_request_size: StampedHistogram | None = None
        self._server_response_size: StampedHistogram | None = None
        self._client_request_size: StampedHistogram | None = None
        self._client_response_size: StampedHistogram | None = None
        self._feedback: StampedCounter | None = None

    def _histogram(self, name: str, description: str) -> StampedHistogram:
        return StampedHistogram(
            self._meter.create_histogram(
                name,
                unit="s",
                description=description,
                explicit_bucket_boundaries_advisory=list(semconv.DURATION_BUCKETS),
            ),
            self._identity,
        )

    def _size_histogram(self, name: str, description: str) -> StampedHistogram:
        return StampedHistogram(
            self._meter.create_histogram(
                name,
                unit="By",
                description=description,
                explicit_bucket_boundaries_advisory=list(semconv.SIZE_BUCKETS),
            ),
            self._identity,
        )

    @property
    def server_duration(self) -> StampedHistogram:
        if self._server_duration is None:
            self._server_duration = self._histogram(
                semconv.METRIC_SERVER_OPERATION_DURATION,
                "MCP request or notification duration as observed on the receiver",
            )
        return self._server_duration

    @property
    def client_duration(self) -> StampedHistogram:
        if self._client_duration is None:
            self._client_duration = self._histogram(
                semconv.METRIC_CLIENT_OPERATION_DURATION,
                "MCP request or notification duration as observed on the sender",
            )
        return self._client_duration

    @property
    def server_session(self) -> StampedHistogram:
        if self._server_session is None:
            self._server_session = self._histogram(
                semconv.METRIC_SERVER_SESSION_DURATION,
                "The duration of the MCP session as observed on the MCP server",
            )
        return self._server_session

    @property
    def client_session(self) -> StampedHistogram:
        if self._client_session is None:
            self._client_session = self._histogram(
                semconv.METRIC_CLIENT_SESSION_DURATION,
                "The duration of the MCP session as observed on the MCP client",
            )
        return self._client_session

    @property
    def server_request_size(self) -> StampedHistogram:
        if self._server_request_size is None:
            self._server_request_size = self._size_histogram(
                semconv.METRIC_SERVER_REQUEST_SIZE,
                "Size of the MCP request messages as observed on the receiver",
            )
        return self._server_request_size

    @property
    def server_response_size(self) -> StampedHistogram:
        if self._server_response_size is None:
            self._server_response_size = self._size_histogram(
                semconv.METRIC_SERVER_RESPONSE_SIZE,
                "Size of the MCP reply messages as observed on the server",
            )
        return self._server_response_size

    @property
    def client_request_size(self) -> StampedHistogram:
        if self._client_request_size is None:
            self._client_request_size = self._size_histogram(
                semconv.METRIC_CLIENT_REQUEST_SIZE,
                "Size of the MCP request messages as observed on the sender",
            )
        return self._client_request_size

    @property
    def client_response_size(self) -> StampedHistogram:
        if self._client_response_size is None:
            self._client_response_size = self._size_histogram(
                semconv.METRIC_CLIENT_RESPONSE_SIZE,
                "Size of the MCP reply messages as observed on the client",
            )
        return self._client_response_size

    @property
    def feedback_reports(self) -> StampedCounter:
        if self._feedback is None:
            self._feedback = StampedCounter(
                self._meter.create_counter(
                    semconv.METRIC_GEN_AI_FEEDBACK_REPORTS,
                    unit="{report}",
                    description="Feedback reports that agents sent",
                ),
                self._identity,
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
