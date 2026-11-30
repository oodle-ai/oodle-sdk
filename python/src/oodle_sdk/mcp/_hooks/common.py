# SPDX-License-Identifier: Apache-2.0
"""What every library adapter shares: the core registry, patching, replies."""

from __future__ import annotations

import logging
import time
import weakref
from collections.abc import AsyncGenerator, Callable, Mapping
from contextlib import asynccontextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from typing import Any, cast

from opentelemetry.metrics import MeterProvider
from opentelemetry.trace import TracerProvider

from oodle_sdk._core import semconv
from oodle_sdk._core.jsonvalue import as_object
from oodle_sdk.mcp.config import McpConfig
from oodle_sdk.mcp.core import ClientCore, ServerCore, ServerRegistry
from oodle_sdk.mcp.message import HttpInfo, SessionState, TransportInfo

logger = logging.getLogger("oodle_sdk.mcp")

# Each patched attribute keeps the original under this name, so a second
# instrument() finds the patch and an uninstrument() restores the original.
ORIGINAL_ATTR = "__oodle_original__"
INHERITED_ATTR = "__oodle_inherited__"


@dataclass(frozen=True)
class TransportHint:
    """What a client transport factory tells the session that follows it."""

    kind: str
    url: str | None = None
    # A hint that a transport object left, not a factory: nothing resets it,
    # so the first session that reads it also clears it.
    once: bool = False


# A transport factory (streamable HTTP, stdio) runs in the caller's context
# just before the caller builds the session. It leaves the server URL here,
# and the session hook reads it. The hint is the only link between the two:
# neither library passes the URL to the session.
transport_hint: ContextVar[TransportHint | None] = ContextVar(
    "oodle_mcp_transport_hint", default=None
)


class Hooks:
    """The cores of every instrumented server and client, and the defaults.

    ``auto`` is the instrumentor's mode: a server or client that nobody
    registered gets a core built from the environment. In manual mode such a
    server stays untouched, so ``instrument(server)`` on one server does not
    change the others in the process.
    """

    def __init__(
        self,
        *,
        tracer_provider: TracerProvider | None = None,
        meter_provider: MeterProvider | None = None,
        config: McpConfig | None = None,
        auto: bool = False,
    ) -> None:
        self.tracer_provider = tracer_provider
        self.meter_provider = meter_provider
        self.config = config or McpConfig()
        self.auto = auto
        self._servers: weakref.WeakKeyDictionary[Any, ServerCore] = (
            weakref.WeakKeyDictionary()
        )
        self._clients: weakref.WeakKeyDictionary[Any, ClientCore] = (
            weakref.WeakKeyDictionary()
        )
        self._client_transports: weakref.WeakKeyDictionary[Any, TransportInfo] = (
            weakref.WeakKeyDictionary()
        )
        self._sessions: weakref.WeakKeyDictionary[Any, ServerSessionClock] = (
            weakref.WeakKeyDictionary()
        )
        self._client_clocks: weakref.WeakKeyDictionary[Any, float] = (
            weakref.WeakKeyDictionary()
        )
        self._default_client: ClientCore | None = None

    # -- servers ---------------------------------------------------------------

    def register_server(
        self,
        key: Any,
        config: McpConfig | None,
        registry: ServerRegistry | None,
        *,
        tracer_provider: TracerProvider | None = None,
        meter_provider: MeterProvider | None = None,
    ) -> ServerCore:
        # Each call keeps its own providers: a second server given another
        # provider must report there, not to the first call's.
        core = ServerCore(
            config or self.config,
            registry,
            tracer_provider=tracer_provider or self.tracer_provider,
            meter_provider=meter_provider or self.meter_provider,
        )
        self._servers[key] = core
        return core

    def server_core(
        self, key: Any, registry: Callable[[], ServerRegistry] | None = None
    ) -> ServerCore | None:
        core = self._servers.get(key)
        if core is None and self.auto:
            core = self.register_server(
                key, None, registry() if registry is not None else None
            )
        return core

    def is_server_registered(self, key: Any) -> bool:
        return key in self._servers

    def servers(self) -> list[Any]:
        """Every server that has a core, for the adapter's uninstall."""
        return list(self._servers.keys())

    # -- clients ---------------------------------------------------------------

    def register_client(
        self,
        key: Any,
        config: McpConfig | None,
        *,
        tracer_provider: TracerProvider | None = None,
        meter_provider: MeterProvider | None = None,
    ) -> ClientCore:
        core = ClientCore(
            config or self.config,
            tracer_provider=tracer_provider or self.tracer_provider,
            meter_provider=meter_provider or self.meter_provider,
        )
        self._clients[key] = core
        return core

    def client_core(self, key: Any) -> ClientCore | None:
        core = self._clients.get(key)
        if core is None and self.auto:
            if self._default_client is None:
                self._default_client = ClientCore(
                    self.config,
                    tracer_provider=self.tracer_provider,
                    meter_provider=self.meter_provider,
                )
            core = self._default_client
        return core

    def set_client_transport(self, key: Any, transport: TransportInfo) -> None:
        self._client_transports[key] = transport
        self._client_clocks[key] = time.perf_counter()

    def client_transport(self, key: Any) -> TransportInfo:
        transport = self._client_transports.get(key)
        if transport is None:
            hint = transport_hint.get()
            if hint is not None and hint.once:
                transport_hint.set(None)
            transport = transport_from_hint(hint)
            self.set_client_transport(key, transport)
        return transport

    def end_client_session(self, key: Any, error: BaseException | None) -> None:
        """Record ``mcp.client.session.duration`` once for this session."""
        started = self._client_clocks.pop(key, None)
        core = self.client_core(key)
        transport = self._client_transports.get(key)
        if started is None or core is None or transport is None:
            return
        attrs = session_attributes(transport, error)
        if transport.http:
            address, port = transport.http.server_address()
            if address:
                attrs[semconv.SERVER_ADDRESS] = address
                if port is not None:
                    attrs[semconv.SERVER_PORT] = port
        core.instruments.client_session.record(time.perf_counter() - started, attrs)

    # -- server sessions ---------------------------------------------------------

    def session_clock(self, key: Any) -> ServerSessionClock:
        """The state and start time of one server connection."""
        clock = self._sessions.get(key)
        if clock is None:
            clock = ServerSessionClock()
            self._sessions[key] = clock
        return clock


@dataclass
class ServerSessionClock:
    """One server connection: its session state and when it began."""

    state: SessionState
    started: float
    ended: bool = False
    # Whether the end hook is registered on the connection.
    armed: bool = False
    # A stateless HTTP session handles each request in its own task and
    # has no end worth a duration.
    stateless: bool = False
    # The transport of the last request, for messages that carry none of
    # their own (notifications, the session end).
    last_transport: TransportInfo | None = None

    def __init__(self) -> None:
        self.state = SessionState()
        self.started = time.perf_counter()
        self.ended = False
        self.armed = False
        self.stateless = False
        self.last_transport = None

    def end(
        self, core: ServerCore, transport: TransportInfo, error: BaseException | None
    ) -> None:
        """Record ``mcp.server.session.duration`` once.

        A stateless HTTP server has no session: each request is its own
        connection, and a duration there would only repeat the request
        duration.
        """
        if self.ended:
            return
        self.ended = True
        if transport.is_http and not self.state.session_id:
            return
        core.instruments.server_session.record(
            time.perf_counter() - self.started, session_attributes(transport, error)
        )


# -- failures inside the SDK ---------------------------------------------------------

# A fault in the SDK repeats on every message. One line per minute tells the
# operator; more would hide the rest of the log.
FAULT_WARNING_INTERVAL_S = 60.0
_last_fault_warning: float | None = None


class Failed:
    """The sentinel ``guarded`` returns when the SDK call raised."""


FAILED = Failed()


def guarded(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    """Call an SDK step so that a fault in it never reaches the library.

    The hooks run inside the library's message loop; an exception there ends
    the session or loses the reply. Instead the step is skipped, the message
    goes through untraced, and the fault is logged at most once per minute.
    """
    global _last_fault_warning
    try:
        return fn(*args, **kwargs)
    except Exception:
        now = time.monotonic()
        if (
            _last_fault_warning is None
            or now - _last_fault_warning >= FAULT_WARNING_INTERVAL_S
        ):
            _last_fault_warning = now
            logger.warning(
                "oodle_sdk.mcp skipped one message after an internal fault",
                exc_info=True,
            )
        return FAILED


def session_attributes(
    transport: TransportInfo, error: BaseException | None
) -> dict[str, Any]:
    attrs: dict[str, Any] = {}
    if transport.session.protocol_version:
        attrs[semconv.MCP_PROTOCOL_VERSION] = transport.session.protocol_version
    attrs[semconv.NETWORK_TRANSPORT] = transport.network_transport
    if transport.is_http:
        attrs[semconv.NETWORK_PROTOCOL_NAME] = semconv.PROTOCOL_HTTP
    if error is not None:
        attrs[semconv.ERROR_TYPE] = type(error).__name__
    return attrs


def transport_from_hint(hint: TransportHint | None) -> TransportInfo:
    if hint is None or hint.kind == "stdio":
        return TransportInfo(kind="stdio")
    return TransportInfo(kind="streamable_http", http=HttpInfo(url=hint.url))


def http_info_from_request(request: Any) -> HttpInfo | None:
    """Read the HTTP facts off an ASGI request object (Starlette or alike).

    Everything is read through ``getattr`` because the request type belongs
    to the web framework, not to the MCP library, and either can change it.
    """
    headers: Any = getattr(request, "headers", None)
    if headers is None:
        return None
    try:
        items: Any = headers.items()
        header_map = {str(k): str(v) for k, v in items}
    except (AttributeError, TypeError):
        return None
    scope = as_object(getattr(request, "scope", None))
    http_version: Any = scope.get("http_version") if scope is not None else None
    client: Any = getattr(request, "client", None)
    peer: Any = getattr(client, "host", None) if client is not None else None
    url: Any = getattr(request, "url", None)
    return HttpInfo(
        headers=header_map,
        http_version=http_version if isinstance(http_version, str) else None,
        url=str(url) if url is not None else None,
        peer_address=peer if isinstance(peer, str) else None,
    )


# -- JSON-RPC replies ----------------------------------------------------------------


def result_reply(request_id: Any, result: Mapping[str, Any] | None) -> dict[str, Any]:
    """A JSON-RPC result reply around ``result``.

    A dict goes in as it is: the adapter sees by identity whether the core
    gave the result back untouched.
    """
    body: dict[str, Any]
    if result is None:
        body = {}
    elif type(result) is dict:
        body = cast("dict[str, Any]", result)
    else:
        body = dict(result)
    return {"jsonrpc": "2.0", "id": request_id, "result": body}


def error_reply(
    request_id: Any, code: int, message: str, data: Any = None
) -> dict[str, Any]:
    error: dict[str, Any] = {"code": code, "message": message}
    if data is not None:
        error["data"] = data
    return {"jsonrpc": "2.0", "id": request_id, "error": error}


def dump(value: Any) -> dict[str, Any]:
    """A pydantic model, or a dict, as the JSON dict the wire would carry."""
    if value is None:
        return {}
    if type(value) is dict:
        return dict(cast("dict[str, Any]", value))
    model_dump = getattr(value, "model_dump", None)
    if callable(model_dump):
        dumped: Any = model_dump(by_alias=True, mode="json", exclude_none=True)
        if type(dumped) is dict:
            return cast("dict[str, Any]", dumped)
        return as_object(dumped) or {}
    return as_object(value) or {}


def result_of(reply: Mapping[str, Any] | None) -> dict[str, Any]:
    if reply is None:
        return {}
    return as_object(reply.get("result")) or {}


# -- patching ------------------------------------------------------------------------


def patch(owner: Any, name: str, make: Callable[[Any], Any]) -> None:
    """Replace ``owner.name`` with ``make(original)``, once.

    The original stays reachable on the replacement, so ``unpatch`` can
    restore it and a repeated ``patch`` is a no-op. This is what makes a
    double ``instrument()`` give one set of spans.
    """
    current = getattr(owner, name)
    if hasattr(current, ORIGINAL_ATTR):
        return
    replacement = make(current)
    setattr(replacement, ORIGINAL_ATTR, current)
    # An attribute a class inherits must go back to inherited on unpatch, or
    # the subclass keeps a copy that a later patch of the base cannot see.
    setattr(replacement, INHERITED_ATTR, name not in vars(owner))
    setattr(owner, name, replacement)


def unpatch(owner: Any, name: str) -> None:
    current = getattr(owner, name, None)
    original = getattr(current, ORIGINAL_ATTR, None)
    if original is None:
        return
    if getattr(current, INHERITED_ATTR, False):
        delattr(owner, name)
    else:
        setattr(owner, name, original)


def hinting_init(kind: str, original: Any) -> Any:
    """Wrap a transport class's ``__init__`` so the session after it knows the URL.

    The factory wrapper above does not reach a host that bound the factory's
    name before the SDK was installed (``from ... import ...``); the class
    attribute is read at call time, so this one does.
    """

    def __init__(self: Any, url: Any = None, *args: Any, **kwargs: Any) -> None:
        original(self, url, *args, **kwargs)
        hint = transport_hint.get()
        # A factory hint resets itself and wins. A hint from an earlier
        # transport object that no session read (its connect failed) must not
        # name a server this session never talked to: the new object wins.
        if hint is None or hint.once:
            transport_hint.set(
                TransportHint(kind, url if isinstance(url, str) else None, once=True)
            )

    return __init__


def hinting_factory(kind: str, original: Any) -> Any:
    """Wrap a transport factory so the session built after it knows the URL."""

    @asynccontextmanager
    async def factory(
        url: Any = None, *args: Any, **kwargs: Any
    ) -> AsyncGenerator[Any, None]:
        hint = TransportHint(kind, url if isinstance(url, str) else None)
        token = transport_hint.set(hint)
        try:
            if url is None:
                manager = original(*args, **kwargs)
            else:
                manager = original(url, *args, **kwargs)
            async with manager as streams:
                yield streams
        finally:
            transport_hint.reset(token)

    return factory
