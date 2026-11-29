# SPDX-License-Identifier: Apache-2.0
"""Adapter for the ``mcp`` 1.x library (low-level ``Server``, ``FastMCP``).

Hook points:

* ``Server._handle_request`` sees each typed request after the session
  validated it. The adapter dumps the model back to its JSON-RPC dict, gives
  it to the core, and wraps ``responder.respond`` so the reply the client
  sees is the core's rewrite. ``Server._handle_message`` sees notifications
  together with their session, so a notification span gets the transport
  facts of the session's last request.
* Every SDK step runs through ``common.guarded``: the hooks sit in the
  library's message loop, where an exception ends the session or loses the
  reply. A fault skips the span and the message goes through unchanged.
* ``ServerSession._received_request`` answers ``initialize`` itself, before
  the server sees it, so the initialize span is hooked there.
* ``Server.run`` builds the ``ServerSession``; the adapter links the two
  through a context variable, since the session has no reference to the
  server.
* ``ClientSession.send_request`` builds the wire message from the typed
  request; the adapter gives it the core's wire form, so ``_meta`` carries
  the trace context. When ``_meta`` is the only change, it is set on the
  caller's own request model: a host that keeps a model and sends it again
  sees the trace context of each send on it, the keys the propagator owns
  overwritten each time.

Standalone ``fastmcp`` 2.x subclasses these classes, so the same patches
cover it.
"""

from __future__ import annotations

import contextlib
import inspect
from collections.abc import (
    AsyncGenerator,
    Callable,
    Collection,
    Iterable,
    KeysView,
    Mapping,
)
from contextlib import asynccontextmanager
from contextvars import ContextVar
from importlib import import_module
from typing import Any, cast

from oodle_sdk._core.jsonvalue import as_object
from oodle_sdk.mcp._hooks import common
from oodle_sdk.mcp._hooks.common import FAILED, Hooks, ServerSessionClock, guarded
from oodle_sdk.mcp.core import InboundMessage, ServerCore, ServerRegistry
from oodle_sdk.mcp.message import TransportInfo, params_of

_hooks: Hooks | None = None
# The server that is running the session under construction.
_serving: ContextVar[Any] = ContextVar("oodle_mcp_v1_serving", default=None)
# The session id of the streamable HTTP transport that runs the session
# under construction. The server mints the id and sends it in the reply to
# initialize, so the initialize request carries no header with it; the
# transport is the only place that knows it at that moment.
_serving_session_id: ContextVar[str | None] = ContextVar(
    "oodle_mcp_v1_serving_session_id", default=None
)
_patched: list[tuple[Any, str]] = []


def _modules() -> tuple[Any, Any, Any, Any]:
    server_mod = import_module("mcp.server.lowlevel.server")
    session_mod = import_module("mcp.server.session")
    client_mod = import_module("mcp.client.session")
    types = import_module("mcp.types")
    return server_mod, session_mod, client_mod, types


def lowlevel_server(server: Any) -> Any:
    """The low-level ``Server`` behind a ``FastMCP`` (or the server itself)."""
    inner = getattr(server, "_mcp_server", None)
    return inner if inner is not None else server


def registry_for(server: Any) -> ServerRegistry:
    """Tool and prompt names for the cardinality guard, read at call time."""
    tools: Any = getattr(server, "_tool_manager", None)
    prompts: Any = getattr(server, "_prompt_manager", None)
    list_tools: Any = getattr(tools, "list_tools", None)
    list_prompts: Any = getattr(prompts, "list_prompts", None)
    if not callable(list_tools) or inspect.iscoroutinefunction(list_tools):
        # A low-level server registers handlers, not tools, and standalone
        # fastmcp lists its tools asynchronously. Without a list that can
        # be read at call time, every tool name passes the guard.
        return ServerRegistry(tools=None, prompts=None)

    # The managers keep their items in a dict by name. Its keys view is a live
    # view, so a tool registered after start is known without a list built
    # on every message. A manager that stores items another way is listed.
    tool_keys = _keys_view(getattr(tools, "_tools", None))
    prompt_keys = _keys_view(getattr(prompts, "_prompts", None))

    def tool_names() -> Collection[str]:
        if tool_keys is not None:
            return tool_keys
        items = cast("Iterable[Any]", list_tools())
        return {str(t.name) for t in items}

    def prompt_names() -> Collection[str]:
        if not callable(list_prompts) or inspect.iscoroutinefunction(list_prompts):
            return set()
        if prompt_keys is not None:
            return prompt_keys
        items = cast("Iterable[Any]", list_prompts())
        return {str(p.name) for p in items}

    return ServerRegistry(
        tools=tool_names,
        prompts=prompt_names,
        instructions=getattr(server, "instructions", None),
    )


def _keys_view(items: Any) -> KeysView[str] | None:
    """The live keys view of a dict of items by name, or None."""
    if isinstance(items, dict):
        return cast("dict[str, Any]", items).keys()
    return None


# -- transport facts ------------------------------------------------------------------


def _transport(message_metadata: Any, clock: ServerSessionClock) -> TransportInfo:
    request = getattr(message_metadata, "request_context", None)
    http = common.http_info_from_request(request) if request is not None else None
    if http is None:
        last = clock.last_transport
        if last is not None and last.http is None:
            # A pipe carries no facts per message; one object serves them all.
            return last
        transport = TransportInfo(kind="stdio", session=clock.state)
    else:
        if clock.state.session_id is None:
            clock.state.session_id = http.header("mcp-session-id")
        # Every HTTP session that is not stateless (streamable HTTP with a
        # session id, legacy SSE) runs in the task its first request started.
        transport = TransportInfo(
            kind="streamable_http",
            http=http,
            session=clock.state,
            session_task=not clock.stateless,
        )
    clock.last_transport = transport
    return transport


def _raw_request(request_id: Any, model: Any) -> dict[str, Any]:
    message: dict[str, Any] = {"jsonrpc": "2.0"}
    if request_id is not None:
        message["id"] = request_id
    message.update(common.dump(model))
    return message


def _reply_of(
    request_id: Any, response: Any, types: Any
) -> tuple[dict[str, Any], dict[str, Any] | None]:
    """The JSON-RPC reply of a library response, and the dumped result."""
    if isinstance(response, types.ErrorData):
        reply = common.error_reply(
            request_id, response.code, response.message, response.data
        )
        return reply, None
    dumped = common.dump(response)
    return common.result_reply(request_id, dumped), dumped


def _rebuild(
    response: Any, reply: dict[str, Any] | None, dumped: dict[str, Any] | None
) -> Any:
    """The library response that carries the core's rewritten result.

    ``dumped`` is the result as the core saw it; the one dump serves both the
    reply and this comparison.
    """
    if reply is None or dumped is None:
        return response
    raw = reply.get("result")
    if raw is dumped:
        # The core gave the reply back as it was: nothing to rebuild.
        return response
    result = as_object(raw) or {}
    if result == dumped:
        return response
    return _revalidated(response, result)


def _revalidated(model: Any, body: dict[str, Any]) -> Any:
    """The same model type, built again from ``body`` (through a RootModel if any)."""
    root = getattr(model, "root", None)
    model_cls = cast(Any, type(model))
    if root is None:
        return model_cls.model_validate(body)
    return model_cls(cast(Any, type(root)).model_validate(body))


def _retyped(
    model: Any, dispatch: dict[str, Any], before: Mapping[str, Any], types: Any
) -> Any:
    """The typed request with the params the core wants the library to see.

    The core's rewrites touch one field of the params: the server removes the
    intent from ``arguments``, the client adds the trace context to
    ``_meta``. Those are set on the params model in place, which costs a
    fraction of a validation of the whole request. Any other difference
    rebuilds the request through the library's own validation.
    """
    after = as_object(dispatch.get("params"))
    params = getattr(getattr(model, "root", model), "params", None)
    if (
        after is not None
        and params is not None
        and _assign_params(params, before, after, types)
    ):
        return model
    body = {k: v for k, v in dispatch.items() if k in ("method", "params")}
    return _revalidated(model, body)


def _assign_params(
    params: Any, before: Mapping[str, Any], after: Mapping[str, Any], types: Any
) -> bool:
    """Set the changed params fields on the model.

    False, and the model untouched, when a changed field is not one the
    adapter knows: every field is checked before the first one is set, so a
    fallback to the library's validation starts from the model as it was.
    """
    model_cls = cast(Any, type(params))
    fields: Mapping[str, Any] = getattr(model_cls, "model_fields", {})
    if not fields:
        return False
    keys: set[str] = set(before) | set(after)
    assignments: list[tuple[str, Any]] = []
    for key in keys:
        if before.get(key) == after.get(key):
            continue
        if key == "arguments" and "arguments" in fields:
            value = after.get("arguments")
            if value is not None and not isinstance(value, dict):
                return False
            assignments.append(("arguments", cast(Any, value)))
        elif key == "_meta" and "meta" in fields:
            raw_meta = after.get("_meta")
            meta = as_object(raw_meta)
            if meta is None and raw_meta is not None:
                return False
            value = (
                None if meta is None else types.RequestParams.Meta.model_validate(meta)
            )
            assignments.append(("meta", value))
        else:
            return False
    for name, value in assignments:
        setattr(params, name, value)
    return True


# -- server side ----------------------------------------------------------------------


class _Responder:
    """Wraps ``responder.respond`` so the core sees and rewrites the reply."""

    def __init__(
        self, responder: Any, inbound: InboundMessage, types: Any, request_id: Any
    ) -> None:
        self._respond = responder.respond
        self._inbound = inbound
        self._types = types
        self._request_id = request_id
        self.done = False
        responder.respond = self

    async def __call__(self, response: Any) -> None:
        self.done = True
        body = response
        try:
            rebuilt = guarded(self._rebuilt, response)
            if rebuilt is not FAILED:
                body = rebuilt
        finally:
            # The client must get its reply whatever the SDK did.
            await self._respond(body)

    def _rebuilt(self, response: Any) -> Any:
        reply, dumped = _reply_of(self._request_id, response, self._types)
        return _rebuild(response, self._inbound.complete(reply), dumped)

    def finish(self, error: BaseException | None) -> None:
        """End the span when the handler left without a reply."""
        if self.done:
            return
        self.done = True
        if error is not None:
            guarded(self._inbound.fail, error)
        else:
            guarded(self._inbound.complete, None)


def _make_transport_connect(original: Any) -> Any:
    @asynccontextmanager
    async def connect(
        self: Any, *args: Any, **kwargs: Any
    ) -> AsyncGenerator[Any, None]:
        session_id = getattr(self, "mcp_session_id", None)
        token = _serving_session_id.set(
            session_id if isinstance(session_id, str) else None
        )
        try:
            async with original(self, *args, **kwargs) as streams:
                yield streams
        finally:
            _serving_session_id.reset(token)

    return connect


def _make_run(original: Any) -> Any:
    async def run(self: Any, *args: Any, **kwargs: Any) -> Any:
        token = _serving.set(self)
        try:
            return await original(self, *args, **kwargs)
        finally:
            _serving.reset(token)

    return run


def _make_session_init(original: Any) -> Any:
    def __init__(self: Any, *args: Any, **kwargs: Any) -> None:
        original(self, *args, **kwargs)
        server = _serving.get()
        if _hooks is None or server is None:
            return
        if _hooks.server_core(server, lambda: registry_for(server)) is None:
            return
        clock = _hooks.session_clock(self)
        clock.state.session_id = _serving_session_id.get()
        stateless = kwargs.get("stateless", args[3] if len(args) > 3 else False)
        # A stateless session has no end worth a duration metric, and its
        # messages do not share one task.
        clock.stateless = bool(stateless)
        self.__dict__["_oodle_server"] = server

    return __init__


def _make_session_aexit(original: Any) -> Any:
    async def __aexit__(self: Any, exc_type: Any, exc: Any, tb: Any) -> Any:
        try:
            return await original(self, exc_type, exc, tb)
        finally:
            server = self.__dict__.get("_oodle_server")
            if _hooks is not None and server is not None:
                core = _hooks.server_core(server)
                clock = _hooks.session_clock(self)
                if core is not None and not clock.stateless:
                    transport = clock.last_transport or TransportInfo(
                        kind="streamable_http" if clock.state.session_id else "stdio",
                        session=clock.state,
                    )
                    guarded(clock.end, core, transport, exc)

    return __aexit__


def _core_for_session(session: Any) -> ServerCore | None:
    server = session.__dict__.get("_oodle_server")
    if _hooks is None or server is None:
        return None
    return _hooks.server_core(server)


def _make_received_request(original: Any, types: Any) -> Any:
    async def _received_request(self: Any, responder: Any) -> Any:
        root = getattr(responder.request, "root", None)
        core = _core_for_session(self)
        if (
            core is None
            or _hooks is None
            or not isinstance(root, types.InitializeRequest)
        ):
            return await original(self, responder)
        clock = _hooks.session_clock(self)
        raw = _raw_request(responder.request_id, root)
        inbound = guarded(_receive, core, raw, responder.message_metadata, clock)
        if inbound is FAILED:
            return await original(self, responder)
        wrapped = _Responder(responder, inbound, types, responder.request_id)
        try:
            result = await original(self, responder)
        except BaseException as exc:
            wrapped.finish(exc)
            raise
        wrapped.finish(None)
        return result

    return _received_request


def _make_handle_request(original: Any, types: Any) -> Any:
    async def _handle_request(
        self: Any,
        message: Any,
        req: Any,
        session: Any,
        lifespan_context: Any,
        raise_exceptions: Any,
    ) -> Any:
        core = _hooks.server_core(self, lambda: registry_for(self)) if _hooks else None
        if core is None or _hooks is None:
            return await original(
                self, message, req, session, lifespan_context, raise_exceptions
            )
        clock = _hooks.session_clock(session)
        raw = _raw_request(message.request_id, req)
        inbound = guarded(_receive, core, raw, message.message_metadata, clock)
        if inbound is FAILED:
            return await original(
                self, message, req, session, lifespan_context, raise_exceptions
            )
        wrapped = _Responder(message, inbound, types, message.request_id)
        if inbound.dispatch is None:
            # The core answered a feedback tool; no handler runs.
            await wrapped(
                types.ServerResult(
                    types.CallToolResult.model_validate(
                        common.result_of(inbound.answer)
                    )
                )
            )
            return None
        if inbound.dispatch.get("params") != raw.get("params"):
            retyped = guarded(_retyped, req, inbound.dispatch, params_of(raw), types)
            if retyped is not FAILED:
                req = retyped
        try:
            result = await original(
                self, message, req, session, lifespan_context, raise_exceptions
            )
        except BaseException as exc:
            wrapped.finish(exc)
            raise
        wrapped.finish(None)
        return result

    return _handle_request


def _receive(
    core: ServerCore, raw: dict[str, Any], metadata: Any, clock: ServerSessionClock
) -> InboundMessage:
    """Every SDK step before the handler runs, in one guarded call."""
    return core.receive(raw, _transport(metadata, clock))


def _make_handle_message(original: Any, types: Any) -> Any:
    async def _handle_message(
        self: Any, message: Any, session: Any, *args: Any, **kwargs: Any
    ) -> Any:
        core = _hooks.server_core(self, lambda: registry_for(self)) if _hooks else None
        if (
            core is None
            or _hooks is None
            or not core.settings.trace_notifications
            or not isinstance(message, types.ClientNotification)
        ):
            return await original(self, message, session, *args, **kwargs)
        # A notification carries no request context of its own; the transport
        # of the session's last request is the transport it came on.
        clock = _hooks.session_clock(session)
        transport = clock.last_transport or TransportInfo(
            kind="stdio", session=clock.state
        )
        inbound = guarded(core.receive, _raw_request(None, message.root), transport)
        if inbound is FAILED:
            return await original(self, message, session, *args, **kwargs)
        try:
            result = await original(self, message, session, *args, **kwargs)
        except BaseException as exc:
            guarded(inbound.fail, exc)
            raise
        guarded(inbound.complete, None)
        return result

    return _handle_message


# -- client side ----------------------------------------------------------------------


def _make_client_init(original: Any) -> Any:
    def __init__(self: Any, *args: Any, **kwargs: Any) -> None:
        original(self, *args, **kwargs)
        if _hooks is not None and _hooks.client_core(self) is not None:
            _hooks.client_transport(self)

    return __init__


def _make_client_aexit(original: Any) -> Any:
    async def __aexit__(self: Any, exc_type: Any, exc: Any, tb: Any) -> Any:
        try:
            return await original(self, exc_type, exc, tb)
        finally:
            if _hooks is not None:
                _hooks.end_client_session(self, exc)

    return __aexit__


def _make_send_request(original: Any, mcp_error: type[Exception], types: Any) -> Any:
    async def send_request(
        self: Any, request: Any, result_type: Any, *args: Any, **kwargs: Any
    ) -> Any:
        core = _hooks.client_core(self) if _hooks is not None else None
        if core is None or _hooks is None:
            return await original(self, request, result_type, *args, **kwargs)
        request_id = getattr(self, "_request_id", None)
        raw = _raw_request(request_id, request)
        outbound = guarded(core.send, raw, _hooks.client_transport(self))
        if outbound is FAILED:
            return await original(self, request, result_type, *args, **kwargs)
        if outbound.wire.get("params") != raw.get("params"):
            retyped = guarded(_retyped, request, outbound.wire, params_of(raw), types)
            if retyped is not FAILED:
                request = retyped
        try:
            result = await original(self, request, result_type, *args, **kwargs)
        except mcp_error as exc:
            error = getattr(exc, "error", None)
            if error is not None:
                guarded(
                    outbound.complete,
                    common.error_reply(
                        request_id, error.code, error.message, error.data
                    ),
                )
            else:
                guarded(outbound.fail, exc)
            raise
        except BaseException as exc:
            guarded(outbound.fail, exc)
            raise
        guarded(outbound.complete, common.result_reply(request_id, common.dump(result)))
        return result

    return send_request


def _make_send_notification(original: Any) -> Any:
    async def send_notification(
        self: Any, notification: Any, *a: Any, **kw: Any
    ) -> Any:
        core = _hooks.client_core(self) if _hooks is not None else None
        if core is None or _hooks is None or not core.settings.trace_notifications:
            return await original(self, notification, *a, **kw)
        raw = _raw_request(None, notification)
        outbound = guarded(core.send, raw, _hooks.client_transport(self))
        if outbound is FAILED:
            return await original(self, notification, *a, **kw)
        try:
            result = await original(self, notification, *a, **kw)
        except BaseException as exc:
            guarded(outbound.fail, exc)
            raise
        guarded(outbound.complete, None)
        return result

    return send_notification


# -- install / uninstall ------------------------------------------------------------


def install(hooks: Hooks) -> None:
    global _hooks
    _hooks = hooks
    server_mod, session_mod, client_mod, types = _modules()
    mcp_error = import_module("mcp.shared.exceptions").McpError
    server_cls = server_mod.Server
    session_cls = session_mod.ServerSession
    client_cls = client_mod.ClientSession

    def do(owner: Any, name: str, make: Callable[[Any], Any]) -> None:
        common.patch(owner, name, make)
        _patched.append((owner, name))

    def handle_request(original: Any) -> Any:
        return _make_handle_request(original, types)

    def received_request(original: Any) -> Any:
        return _make_received_request(original, types)

    def send_request(original: Any) -> Any:
        return _make_send_request(original, mcp_error, types)

    def handle_message(original: Any) -> Any:
        return _make_handle_message(original, types)

    def hinting(original: Any) -> Any:
        return common.hinting_factory("streamable_http", original)

    def hinting_init(original: Any) -> Any:
        return common.hinting_init("streamable_http", original)

    do(server_cls, "run", _make_run)
    with contextlib.suppress(ImportError, AttributeError):
        transport_cls = import_module(
            "mcp.server.streamable_http"
        ).StreamableHTTPServerTransport
        do(transport_cls, "connect", _make_transport_connect)
    do(server_cls, "_handle_message", handle_message)
    do(server_cls, "_handle_request", handle_request)
    do(session_cls, "__init__", _make_session_init)
    do(session_cls, "__aexit__", _make_session_aexit)
    do(session_cls, "_received_request", received_request)
    do(client_cls, "__init__", _make_client_init)
    do(client_cls, "__aexit__", _make_client_aexit)
    do(client_cls, "send_request", send_request)
    do(client_cls, "send_notification", _make_send_notification)
    try:
        http_mod = import_module("mcp.client.streamable_http")
    except ImportError:  # pragma: no cover
        http_mod = None
    for name in ("streamable_http_client", "streamablehttp_client"):
        if http_mod is not None and hasattr(http_mod, name):
            do(http_mod, name, hinting)
    if http_mod is not None and hasattr(http_mod, "StreamableHTTPTransport"):
        do(http_mod.StreamableHTTPTransport, "__init__", hinting_init)


def uninstall() -> None:
    global _hooks
    for owner, name in reversed(_patched):
        common.unpatch(owner, name)
    _patched.clear()
    _hooks = None
