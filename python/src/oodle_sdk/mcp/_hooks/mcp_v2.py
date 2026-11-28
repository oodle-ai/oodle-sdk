# SPDX-License-Identifier: Apache-2.0
"""Adapter for the ``mcp`` 2.x library (low-level ``Server``, ``MCPServer``).

Hook points:

* ``Server.middleware`` is the library's own seam: a context-tier middleware
  wraps every inbound request and notification, sees the raw params before
  validation, and returns the result dict that goes on the wire. The
  adapter's middleware feeds the core and replaces the library's
  ``OpenTelemetryMiddleware``, which would open a second SERVER span.
* ``JSONRPCDispatcher.send_raw_request`` sends every outgoing request on
  both sides. The adapter wraps it for the CLIENT span and turns the
  library's own client span into a no-op, so each request has one span.

Standalone ``fastmcp`` 4.x subclasses the low-level server, so the
middleware covers it too; its own spans are turned off through its
``telemetry_mode`` setting (see ``quiet_fastmcp``).
"""

from __future__ import annotations

import contextlib
import dataclasses
import inspect
import logging
import weakref
from collections.abc import Callable, Generator
from contextlib import contextmanager
from importlib import import_module
from typing import Any, cast

from opentelemetry import trace

from oodle_sdk._core.jsonvalue import as_object
from oodle_sdk.mcp._hooks import common
from oodle_sdk.mcp._hooks.common import FAILED, Hooks, guarded
from oodle_sdk.mcp.core import ServerCore, ServerRegistry
from oodle_sdk.mcp.message import TransportInfo

logger = logging.getLogger("oodle_sdk.mcp")

_hooks: Hooks | None = None
_patched: list[tuple[Any, str]] = []
REMOVED_MIDDLEWARE_ATTR = "_oodle_removed_middleware"

INVALID_PARAMS = -32602


def lowlevel_server(server: Any) -> Any:
    """The low-level ``Server`` behind an ``MCPServer`` or a ``FastMCP``."""
    for attr in ("_lowlevel_server", "_mcp_server"):
        inner = getattr(server, attr, None)
        if inner is not None:
            return inner
    return server


def registry_for(server: Any) -> ServerRegistry:
    """Tool and prompt names for the cardinality guard, read at call time.

    A low-level server registers handlers, not tools, and a FastMCP server
    lists its tools asynchronously. In both cases there is no list to read
    synchronously, and every tool name passes the guard.
    """
    tools = getattr(server, "_tool_manager", None)
    if tools is None or inspect.iscoroutinefunction(getattr(tools, "list_tools", None)):
        return ServerRegistry(tools=None, prompts=None)
    prompts = getattr(server, "_prompt_manager", None)

    def tool_names() -> set[str]:
        return {t.name for t in tools.list_tools()}

    def prompt_names() -> set[str]:
        return {p.name for p in prompts.list_prompts()} if prompts else set()

    return ServerRegistry(
        tools=tool_names,
        prompts=prompt_names,
        instructions=getattr(server, "instructions", None),
    )


# -- server side ----------------------------------------------------------------------


class OodleServerMiddleware:
    """One middleware per low-level server; the outermost in the chain."""

    def __init__(self, server: Any) -> None:
        self._server = weakref.ref(server)
        self._mcp_error: type[Exception] = import_module(
            "mcp.shared.exceptions"
        ).MCPError
        self._validation_error: type[Exception] = import_module(
            "pydantic"
        ).ValidationError

    def _core(self) -> ServerCore | None:
        server = self._server()
        if server is None or _hooks is None:
            return None
        return _hooks.server_core(server, lambda: registry_for(server))

    @staticmethod
    def _transport(ctx: Any, core: ServerCore, hooks: Hooks) -> TransportInfo:
        # The connection lives as long as the session; the per-request
        # ServerSession object does not. The session state hangs off the
        # connection when there is one.
        connection = getattr(ctx.session, "_connection", None)
        clock = hooks.session_clock(
            connection if connection is not None else ctx.session
        )
        state = clock.state
        request = ctx.request
        http = common.http_info_from_request(request) if request is not None else None
        kind = "streamable_http" if http is not None else "stdio"
        if connection is not None and state.session_id is None:
            state.session_id = getattr(connection, "session_id", None)
        # A stateful HTTP connection is one long-lived task; its ambient
        # context belongs to whoever started the connection, not to the
        # request. A stateless request has no session id and its own task.
        transport = TransportInfo(
            kind=kind,
            http=http,
            session=state,
            session_task=http is not None and bool(state.session_id),
        )
        if connection is not None:
            if state.protocol_version is None and ctx.method != "initialize":
                version = getattr(connection, "protocol_version", None)
                if isinstance(version, str):
                    state.protocol_version = version
            exit_stack = getattr(connection, "exit_stack", None)
            if exit_stack is not None and not clock.armed:
                clock.armed = True
                exit_stack.callback(clock.end, core, transport, None)
        return transport

    def _in_era_shape(self, ctx: Any, result: dict[str, Any]) -> dict[str, Any]:
        """Add what a 2026-era result must carry: ``resultType``, the server stamp."""
        if ctx.protocol_version not in _modern_versions():
            return result
        result.setdefault("resultType", "complete")
        server = self._server()
        stamp = getattr(server, "server_info_stamp", None)
        key = _server_info_meta_key()
        if stamp is not None and key is not None:
            meta = as_object(result.get("_meta")) or {}
            meta.setdefault(key, stamp)
            result["_meta"] = meta
        return result

    async def __call__(self, ctx: Any, call_next: Any) -> Any:
        core = self._core()
        if core is None or _hooks is None:
            return await call_next(ctx)
        message: dict[str, Any] = {"jsonrpc": "2.0", "method": ctx.method}
        if ctx.request_id is not None:
            message["id"] = ctx.request_id
        if ctx.params is not None:
            message["params"] = dict(ctx.params)
        # Every SDK step is guarded: a fault here must not end the session
        # or lose the reply, so the message goes through untraced instead.
        inbound = guarded(self._receive, core, message, ctx, _hooks)
        if inbound is FAILED:
            return await call_next(ctx)
        if inbound.dispatch is None:
            # The core answered a feedback tool itself; no handler runs, so
            # the answer skips the library's serializer and must take the
            # shape of the connection's era itself.
            return self._in_era_shape(ctx, common.result_of(inbound.complete(None)))
        if inbound.dispatch.get("params") != message.get("params"):
            ctx = dataclasses.replace(ctx, params=inbound.dispatch.get("params"))
        try:
            result = await call_next(ctx)
        except self._mcp_error as exc:
            error = getattr(exc, "error", None)
            guarded(
                inbound.complete,
                common.error_reply(
                    ctx.request_id,
                    getattr(error, "code", 0),
                    getattr(error, "message", str(exc)),
                    getattr(error, "data", None),
                ),
            )
            raise
        except self._validation_error:
            guarded(
                inbound.complete,
                common.error_reply(
                    ctx.request_id, INVALID_PARAMS, "Invalid request parameters"
                ),
            )
            raise
        except BaseException as exc:
            guarded(inbound.fail, exc)
            raise
        if ctx.request_id is None:
            guarded(inbound.complete, None)
            return result
        reply = guarded(
            inbound.complete, common.result_reply(ctx.request_id, common.dump(result))
        )
        if reply is FAILED or reply is None:
            return result
        return common.result_of(reply)

    def _receive(
        self, core: ServerCore, message: dict[str, Any], ctx: Any, hooks: Hooks
    ) -> Any:
        return core.receive(message, self._transport(ctx, core, hooks))


def _modern_versions() -> frozenset[str]:
    runner = import_module("mcp.server.runner")
    versions = getattr(runner, "MODERN_PROTOCOL_VERSIONS", None)
    return frozenset(versions) if versions is not None else frozenset()


def _server_info_meta_key() -> str | None:
    key = getattr(import_module("mcp.server.runner"), "SERVER_INFO_META_KEY", None)
    return key if isinstance(key, str) else None


def install_middleware(server: Any) -> None:
    """Put the SDK middleware first and drop the library's span middleware.

    Idempotent: a server that already has the SDK middleware keeps one.
    """
    chain = cast("list[Any] | None", getattr(server, "middleware", None))
    if not isinstance(chain, list):
        return
    if any(isinstance(mw, OodleServerMiddleware) for mw in chain):
        return
    otel_cls = _library_otel_middleware()
    if otel_cls is not None:
        # The library's own span middleware is kept, so uninstall can put
        # it back where it was.
        removed = [(i, mw) for i, mw in enumerate(chain) if isinstance(mw, otel_cls)]
        server.__dict__[REMOVED_MIDDLEWARE_ATTR] = removed
        chain[:] = [mw for mw in chain if not isinstance(mw, otel_cls)]
    chain.insert(0, OodleServerMiddleware(server))


def uninstall_middleware(server: Any) -> None:
    """Undo ``install_middleware``: the chain the server was built with."""
    chain = cast("list[Any] | None", getattr(server, "middleware", None))
    if not isinstance(chain, list):
        return
    chain[:] = [mw for mw in chain if not isinstance(mw, OodleServerMiddleware)]
    removed = server.__dict__.pop(REMOVED_MIDDLEWARE_ATTR, [])
    for index, mw in removed:
        chain.insert(min(index, len(chain)), mw)


def _library_otel_middleware() -> type[Any] | None:
    try:
        return cast(
            "type[Any]", import_module("mcp.server._otel").OpenTelemetryMiddleware
        )
    except (ImportError, AttributeError):
        return None


def _make_server_init(original: Any) -> Any:
    def __init__(self: Any, *args: Any, **kwargs: Any) -> None:
        original(self, *args, **kwargs)
        if _hooks is not None and (_hooks.auto or _hooks.is_server_registered(self)):
            install_middleware(self)

    return __init__


# -- client side ----------------------------------------------------------------------


@contextmanager
def _no_span(*_args: Any, **_kwargs: Any) -> Generator[Any, None, None]:
    """Stands in for the library's span helper: the SDK span replaces it."""
    yield trace.INVALID_SPAN


def _make_dispatcher_init(original: Any) -> Any:
    def __init__(self: Any, *args: Any, **kwargs: Any) -> None:
        original(self, *args, **kwargs)
        if _hooks is not None and _hooks.client_core(self) is not None:
            _hooks.client_transport(self)

    return __init__


def _make_send_raw_request(original: Any) -> Any:
    mcp_error: type[Exception] = import_module("mcp.shared.exceptions").MCPError

    async def send_raw_request(
        self: Any, method: Any, params: Any, opts: Any = None, **kwargs: Any
    ) -> Any:
        core = _hooks.client_core(self) if _hooks is not None else None
        if core is None or _hooks is None:
            return await original(self, method, params, opts, **kwargs)
        opts = dict(opts or {})
        allocate = getattr(self, "_allocate_id", None)
        if opts.get("request_id") is None and callable(allocate):
            opts["request_id"] = allocate()
        request_id = opts.get("request_id")
        message: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if request_id is not None:
            message["id"] = request_id
        if params is not None:
            message["params"] = dict(params)
        # An in-process dispatcher has no wire ids, so the message carries
        # none; the core must still treat it as a request.
        outbound = guarded(
            core.send, message, _hooks.client_transport(self), notification=False
        )
        if outbound is FAILED:
            return await original(self, method, params, opts, **kwargs)
        try:
            result = await original(
                self, method, outbound.wire.get("params"), opts, **kwargs
            )
        except mcp_error as exc:
            error = getattr(exc, "error", None)
            guarded(
                outbound.complete,
                common.error_reply(
                    request_id,
                    getattr(error, "code", 0),
                    getattr(error, "message", str(exc)),
                    getattr(error, "data", None),
                ),
            )
            raise
        except BaseException as exc:
            guarded(outbound.fail, exc)
            raise
        guarded(outbound.complete, common.result_reply(request_id, common.dump(result)))
        return result

    return send_raw_request


def _make_client_aexit(original: Any) -> Any:
    async def __aexit__(self: Any, exc_type: Any, exc: Any, tb: Any) -> Any:
        try:
            return await original(self, exc_type, exc, tb)
        finally:
            dispatcher = getattr(self, "_dispatcher", None)
            if _hooks is not None and dispatcher is not None:
                _hooks.end_client_session(dispatcher, exc)

    return __aexit__


# -- fastmcp 4 ------------------------------------------------------------------------


def quiet_fastmcp() -> None:
    """Turn off FastMCP's own MCP spans; the SDK's take their place.

    FastMCP 4 opens a SERVER span per request and a CLIENT span per call
    through its own telemetry module. Two span hierarchies for one request
    would double every count on a dashboard, so the SDK sets the library's
    switch to ``off``. ``propagation_only`` is not enough: in that mode
    FastMCP still parents handler spans under the ``_meta`` context, next to
    the SDK's SERVER span instead of under it.
    """
    try:
        fastmcp = import_module("fastmcp")
    except ImportError:
        return
    settings = getattr(fastmcp, "settings", None)
    if settings is not None and getattr(settings, "telemetry_mode", None) == "native":
        settings.telemetry_mode = "off"
        logger.info("fastmcp telemetry_mode set to off; oodle_sdk records the spans")


# -- install / uninstall ------------------------------------------------------------


def install(hooks: Hooks) -> None:
    global _hooks
    _hooks = hooks
    server_mod = import_module("mcp.server.lowlevel.server")
    dispatcher_mod = import_module("mcp.shared.jsonrpc_dispatcher")
    client_mod = import_module("mcp.client.session")

    def do(owner: Any, name: str, make: Callable[[Any], Any]) -> None:
        common.patch(owner, name, make)
        _patched.append((owner, name))

    def no_span(_original: Any) -> Any:
        return _no_span

    def hinting(original: Any) -> Any:
        return common.hinting_factory("streamable_http", original)

    def hinting_init(original: Any) -> Any:
        return common.hinting_init("streamable_http", original)

    do(server_mod.Server, "__init__", _make_server_init)
    # Every Dispatcher implementation sends requests: the stream-backed one
    # and the in-process pair a test client uses.
    dispatchers: list[Any] = [dispatcher_mod.JSONRPCDispatcher]
    with contextlib.suppress(ImportError, AttributeError):
        dispatchers.append(
            import_module("mcp.shared.direct_dispatcher").DirectDispatcher
        )
    for dispatcher_cls in dispatchers:
        do(dispatcher_cls, "__init__", _make_dispatcher_init)
        do(dispatcher_cls, "send_raw_request", _make_send_raw_request)
    if hasattr(dispatcher_mod, "otel_span"):
        do(dispatcher_mod, "otel_span", no_span)
    do(client_mod.ClientSession, "__aexit__", _make_client_aexit)
    try:
        http_mod = import_module("mcp.client.streamable_http")
    except ImportError:  # pragma: no cover
        http_mod = None
    for name in ("streamable_http_client", "streamablehttp_client"):
        if http_mod is not None and hasattr(http_mod, name):
            do(http_mod, name, hinting)
    if http_mod is not None and hasattr(http_mod, "StreamableHTTPTransport"):
        do(http_mod.StreamableHTTPTransport, "__init__", hinting_init)
    quiet_fastmcp()


def uninstall() -> None:
    global _hooks
    if _hooks is not None:
        for server in _hooks.servers():
            uninstall_middleware(server)
    for owner, name in reversed(_patched):
        common.unpatch(owner, name)
    _patched.clear()
    _hooks = None
