# SPDX-License-Identifier: Apache-2.0
"""The pure core: one JSON-RPC message in, spans, metrics and rewrites out.

The core never touches an MCP library. A library hook gives it the message
and the transport facts, dispatches the request the core hands back, and
gives the core the reply. The golden fixtures in ``spec/fixtures`` drive
the core the same way, so they hold for every library version.

Server side::

    inbound = core.receive(message, transport)
    with inbound:
        reply = handler(inbound.dispatch) if inbound.dispatch else None
        wire_reply = inbound.complete(reply)

Client side::

    outbound = core.send(message, transport)
    with outbound:
        reply = transport.post(outbound.wire)
        outbound.complete(reply)
"""

from __future__ import annotations

import time
from collections.abc import (
    Callable,
    Container,
    Generator,
    Iterable,
    Mapping,
)
from collections.abc import Set as AbstractSet
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from types import TracebackType
from typing import Any

from opentelemetry import context as otel_context
from opentelemetry import propagate, trace
from opentelemetry.context import Context
from opentelemetry.metrics import MeterProvider
from opentelemetry.trace import Link, Span, SpanKind, Status, StatusCode, TracerProvider

from oodle_sdk import __version__
from oodle_sdk._core import semconv
from oodle_sdk._core.content import (
    STATUS_DESCRIPTION_CHARS,
    Redactor,
    byte_size,
    content_attribute,
    first_text,
)
from oodle_sdk._core.jsonvalue import as_list, as_object, as_str, is_object
from oodle_sdk.mcp.catalog import ToolCatalog, tool_definitions
from oodle_sdk.mcp.config import McpConfig, Settings, resolve
from oodle_sdk.mcp.domain import DomainAttributes
from oodle_sdk.mcp.feedback import Feedback, FeedbackReport, Refusal
from oodle_sdk.mcp.intent import Intent
from oodle_sdk.mcp.message import (
    ProviderRequest,
    SessionState,
    TransportInfo,
    is_notification,
    meta_of,
    params_of,
    request_id,
)
from oodle_sdk.mcp.metrics import ClientNames, Instruments, guard, metric_attributes

TRACER_NAME = "oodle_sdk.mcp"

Names = Callable[[], Iterable[str]] | Iterable[str]


def _names(source: Names | None) -> AbstractSet[str] | None:
    if source is None:
        return None
    names = source() if callable(source) else source
    if isinstance(names, AbstractSet):
        # The guard answers ``in`` on a set or a dict keys view as it is.
        return names
    return set(names)


def _read_once(source: Names | None) -> Names | None:
    """A plain iterable is read once: an iterator would be empty the second time."""
    if source is None or callable(source) or isinstance(source, AbstractSet):
        return source
    return frozenset(source)


class _Either:
    """Membership in one of two containers, without a union built per message."""

    __slots__ = ("_first", "_second")

    def __init__(self, first: Container[str], second: Container[str]) -> None:
        self._first = first
        self._second = second

    def __contains__(self, item: object) -> bool:
        if not isinstance(item, str):
            return False
        return item in self._first or item in self._second


class ServerRegistry:
    """What the server has registered. It feeds the cardinality guard.

    ``tools`` and ``prompts`` can be callables, so a server that registers
    tools after start is read at call time. When they are ``None`` (a server
    whose list cannot be read synchronously), the registry learns the names
    from the server's own listings, as the client side does: before the
    first listing every name passes the guard.
    """

    def __init__(
        self,
        tools: Names | None = None,
        prompts: Names | None = None,
        instructions: str | None = None,
    ) -> None:
        self._tools = _read_once(tools)
        self._prompts = _read_once(prompts)
        self.instructions = instructions
        self._learned_tools: set[str] | None = None
        self._learned_prompts: set[str] | None = None

    def known_tools(self) -> AbstractSet[str] | None:
        if self._tools is None:
            return self._learned_tools
        return _names(self._tools)

    def known_prompts(self) -> AbstractSet[str] | None:
        if self._prompts is None:
            return self._learned_prompts
        return _names(self._prompts)

    def learn_tools(self, names: Iterable[str]) -> None:
        self._learned_tools = set(names)

    def learn_prompts(self, names: Iterable[str]) -> None:
        self._learned_prompts = set(names)


@dataclass
class _MessageFacts:
    """What the core learned about one message before the span started."""

    method: str
    params: dict[str, Any]
    meta: dict[str, Any]
    tool_name: str | None
    prompt_name: str | None
    intent: str | None
    client_name: str | None
    client_version: str | None
    domain: dict[str, Any]
    attributes: dict[str, Any] = field(default_factory=dict[str, Any])


_current_inbound: ContextVar[InboundMessage | None] = ContextVar(
    "oodle_sdk_mcp_inbound", default=None
)


class _Operation:
    """The span, timing and context handling shared by both sides."""

    def __init__(
        self,
        core: _CoreBase,
        facts: _MessageFacts,
        span: Span,
        token: object | None,
        transport: TransportInfo,
        started: float | None = None,
    ) -> None:
        self._core = core
        self.facts = facts
        self.span = span
        self._token = token
        self.transport = transport
        # The duration runs from the moment the SDK saw the message, before
        # the provider ran and the span started.
        self._start = time.perf_counter() if started is None else started
        self._done = False
        # Subclasses set this; an untraced message has no span to end and
        # no duration to record.
        self.traced = True
        self.error_type: str | None = None
        # The sizes of the request and of the reply in bytes, as they are on
        # the wire. None until measured; a notification has no reply.
        self.request_size: int | None = None
        self.response_size: int | None = None
        # The five caller-error codes are not failures of a server, but a
        # client did send a request that failed, so the client counts them.
        self._caller_codes_are_errors = isinstance(core, ClientCore)

    def __enter__(self) -> Any:
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        tb: TracebackType | None,
    ) -> None:
        if self._done:
            return
        if exc is not None:
            self.fail(exc)
        else:
            self._finish()

    def fail(self, exc: BaseException) -> None:
        """An exception reached the SDK: name its class and end the span."""
        if self._done:
            return
        self._set_error(type(exc).__name__, str(exc))
        self._finish()

    def _set_error(self, error_type: str, description: str) -> None:
        self.error_type = error_type
        self.facts.attributes[semconv.ERROR_TYPE] = error_type
        self.span.set_attribute(semconv.ERROR_TYPE, error_type)
        self.span.set_status(Status(StatusCode.ERROR, description))

    def set_request_size(self, message: Mapping[str, Any]) -> None:
        """Measure the request as it is on the wire and put the size on the span."""
        if not self.traced:
            return
        size = byte_size(message if isinstance(message, dict) else dict(message))
        self.request_size = size
        self.span.set_attribute(semconv.MCP_REQUEST_SIZE, size)

    def _record_response_size(self, reply: Mapping[str, Any] | None) -> None:
        """Measure the reply as the client sees it. A notification has none."""
        if reply is None:
            return
        size = byte_size(reply if isinstance(reply, dict) else dict(reply))
        self.response_size = size
        self.span.set_attribute(semconv.MCP_RESPONSE_SIZE, size)

    def _record_reply(self, reply: Mapping[str, Any] | None) -> None:
        """Put the error of a JSON-RPC reply on the span, if it holds one."""
        if reply is None:
            return
        error = as_object(reply.get("error"))
        code = error.get("code") if error is not None else None
        if error is not None and isinstance(code, int):
            self.facts.attributes[semconv.RPC_STATUS_CODE] = str(code)
            self.span.set_attribute(semconv.RPC_STATUS_CODE, str(code))
            if (
                code not in semconv.NOT_SERVER_ERROR_CODES
                or self._caller_codes_are_errors
            ):
                self._set_error(str(code), as_str(error.get("message")) or "")
            return
        result = as_object(reply.get("result"))
        if result is not None and result.get("isError") is True:
            text = first_text(result.get("content"))
            self._set_error(semconv.TOOL_ERROR, text[:STATUS_DESCRIPTION_CHARS])

    def _record_result_content(self, reply: Mapping[str, Any] | None) -> None:
        if reply is None or not self._core.settings.capture_content:
            return
        result = as_object(reply.get("result"))
        if result is None:
            return
        method = self.facts.method
        if method == semconv.METHOD_TOOLS_CALL:
            self.span.set_attribute(
                semconv.GEN_AI_TOOL_CALL_RESULT, self._core.content(result)
            )
        elif method == semconv.METHOD_RESOURCES_READ and "contents" in result:
            self.span.set_attribute(
                semconv.MCP_RESOURCE_CONTENTS, self._core.content(result["contents"])
            )

    def _finish(self) -> None:
        self._done = True
        if not self.traced:
            # No span was opened and no attributes were built: a duration
            # point here would carry empty attributes.
            return
        duration = time.perf_counter() - self._start
        self._core.record_metrics(self, duration)
        self.span.end()
        if self._token is not None:
            otel_context.detach(self._token)  # type: ignore[arg-type]


class InboundMessage(_Operation):
    """One message the server received.

    ``dispatch`` is the request the handler must see, or ``None`` when the
    core answered it itself (a feedback tool) and ``answer`` holds the reply.
    """

    def __init__(
        self,
        core: ServerCore,
        facts: _MessageFacts,
        span: Span,
        token: object | None,
        transport: TransportInfo,
        dispatch: dict[str, Any] | None,
        answer: dict[str, Any] | None,
        traced: bool,
        started: float | None = None,
    ) -> None:
        super().__init__(core, facts, span, token, transport, started)
        self._server = core
        self.dispatch = dispatch
        self.answer = answer
        self.traced = traced
        self._inbound_token: Any = None
        if traced:
            self._inbound_token = _current_inbound.set(self)

    @staticmethod
    def current() -> InboundMessage | None:
        """The message whose handler runs in the current context, if any."""
        return _current_inbound.get()

    def complete(self, reply: Mapping[str, Any] | None) -> dict[str, Any] | None:
        """Record the reply and give the reply the client must see."""
        if not self.traced:
            return dict(reply) if reply is not None else None
        if self._done:
            return dict(reply) if reply is not None else None
        if reply is None and self.answer is not None:
            reply = self.answer
        self._record_reply(reply)
        self._record_result_content(reply)
        out = self._server.rewrite_reply(self, reply)
        self._record_response_size(out)
        self._finish()
        return out

    def _finish(self) -> None:
        if self._inbound_token is not None:
            try:
                _current_inbound.reset(self._inbound_token)
            except ValueError:
                # The reply came in another context than the request; the
                # token is not valid there, so clear the variable instead.
                _current_inbound.set(None)
            self._inbound_token = None
        super()._finish()


class OutboundMessage(_Operation):
    """One message the client sends. ``wire`` is the message to put on the wire."""

    def __init__(
        self,
        core: ClientCore,
        facts: _MessageFacts,
        span: Span,
        token: object | None,
        transport: TransportInfo,
        wire: dict[str, Any],
        traced: bool,
        started: float | None = None,
    ) -> None:
        super().__init__(core, facts, span, token, transport, started)
        self._client = core
        self.wire = wire
        self.traced = traced

    def complete(self, reply: Mapping[str, Any] | None) -> dict[str, Any] | None:
        if not self.traced or self._done:
            return dict(reply) if reply is not None else None
        self._client.learn_from_reply(self, reply)
        self._record_reply(reply)
        self._record_result_content(reply)
        self._record_response_size(reply)
        self._finish()
        return dict(reply) if reply is not None else None

    def fail_http(self, status: int, reason: str = "") -> None:
        """The HTTP response ended the request without a JSON-RPC message."""
        if not self.traced or self._done:
            return
        self._set_error(str(status), reason or f"HTTP {status}")
        self._finish()


class ToolRun:
    """The ``execute_tool`` helper span and a way to record its result."""

    def __init__(self, span: Span, core: _CoreBase) -> None:
        self.span = span
        self._core = core

    def set_result(self, value: Any) -> None:
        if self._core.settings.capture_content:
            self.span.set_attribute(
                semconv.GEN_AI_TOOL_CALL_RESULT, self._core.content(value)
            )

    def set_error(self, error_type: str, description: str = "") -> None:
        """Mark the run as failed without an exception.

        For a wrapper that catches the tool's exception and returns an error
        payload: the span still needs ``error.type`` and the error status.
        """
        self.span.set_attribute(semconv.ERROR_TYPE, error_type)
        self.span.set_status(Status(StatusCode.ERROR, description))


class _CoreBase:
    def __init__(
        self,
        config: McpConfig | Settings | None,
        tracer_provider: TracerProvider | None,
        meter_provider: MeterProvider | None,
    ) -> None:
        self.settings = config if isinstance(config, Settings) else resolve(config)
        self.tracer = trace.get_tracer(TRACER_NAME, __version__, tracer_provider)
        self.instruments = Instruments(meter_provider)
        self.redactor = Redactor(self.settings.redact_keys, self.settings.keep_keys)
        self.domain = DomainAttributes(self.settings)
        self.feedback = Feedback(self.settings.feedback, self.redactor)
        self.intent = Intent(self.settings.intent, self.feedback.tool_names())

    def content(self, value: Any) -> str:
        return content_attribute(value, self.redactor, self.settings.max_content_chars)

    def record_metrics(self, op: _Operation, seconds: float) -> None:
        """Record the duration and the sizes of one finished message."""
        raise NotImplementedError

    # -- shared attribute building -------------------------------------------

    def _target_attributes(
        self, facts: _MessageFacts, transport: TransportInfo
    ) -> dict[str, Any]:
        attrs: dict[str, Any] = {semconv.MCP_METHOD_NAME: facts.method}
        if facts.tool_name is not None:
            attrs[semconv.GEN_AI_TOOL_NAME] = facts.tool_name
            attrs[semconv.GEN_AI_OPERATION_NAME] = semconv.OPERATION_EXECUTE_TOOL
        if facts.prompt_name is not None:
            attrs[semconv.GEN_AI_PROMPT_NAME] = facts.prompt_name
        if facts.method in semconv.RESOURCE_URI_METHODS and isinstance(
            facts.params.get("uri"), str
        ):
            attrs[semconv.MCP_RESOURCE_URI] = facts.params["uri"]
        if facts.intent is not None:
            attrs[semconv.GEN_AI_TOOL_CALL_INTENT] = facts.intent[
                : self.settings.max_content_chars
            ]
        if self.settings.capture_content:
            arguments = facts.params.get("arguments")
            if facts.method == semconv.METHOD_TOOLS_CALL and arguments is not None:
                attrs[semconv.GEN_AI_TOOL_CALL_ARGUMENTS] = self.content(arguments)
            if facts.method == semconv.METHOD_PROMPTS_GET and arguments is not None:
                attrs[semconv.GEN_AI_PROMPT_VARIABLES] = self.content(arguments)
        attrs[semconv.NETWORK_TRANSPORT] = transport.network_transport
        if transport.is_http:
            attrs[semconv.NETWORK_PROTOCOL_NAME] = semconv.PROTOCOL_HTTP
            if transport.http and transport.http.http_version:
                attrs[semconv.NETWORK_PROTOCOL_VERSION] = transport.http.http_version
        if transport.session.session_id:
            attrs[semconv.MCP_SESSION_ID] = transport.session.session_id
        if facts.client_name:
            attrs[semconv.MCP_CLIENT_NAME] = facts.client_name
        if facts.client_version:
            attrs[semconv.MCP_CLIENT_VERSION] = facts.client_version
        return attrs

    @staticmethod
    def _span_name(facts: _MessageFacts) -> str:
        target = facts.tool_name or facts.prompt_name
        return f"{facts.method} {target}" if target else facts.method

    @staticmethod
    def _request_id_attr(message: Mapping[str, Any], attrs: dict[str, Any]) -> None:
        rid = request_id(message)
        if rid is not None:
            attrs[semconv.JSONRPC_REQUEST_ID] = rid

    # -- the execute_tool helper ----------------------------------------------

    @contextmanager
    def tool_span(
        self, tool_name: str, arguments: Mapping[str, Any] | None = None
    ) -> Generator[ToolRun, None, None]:
        """Open an ``execute_tool {tool}`` span under the current context.

        A host that runs tools behind a wrapper tool uses this for each real
        tool run. The span copies the intent, the client identity and the
        domain attributes of the enclosing request, so a query on the tool
        span finds them.
        """
        attrs: dict[str, Any] = {}
        inbound = _current_inbound.get()
        if inbound is not None:
            attrs.update(inbound.facts.domain)
            for key in (
                semconv.GEN_AI_TOOL_CALL_INTENT,
                semconv.MCP_CLIENT_NAME,
                semconv.MCP_CLIENT_VERSION,
            ):
                if key in inbound.facts.attributes:
                    attrs[key] = inbound.facts.attributes[key]
        attrs[semconv.GEN_AI_OPERATION_NAME] = semconv.OPERATION_EXECUTE_TOOL
        attrs[semconv.GEN_AI_TOOL_NAME] = tool_name
        if arguments is not None and self.settings.capture_content:
            attrs[semconv.GEN_AI_TOOL_CALL_ARGUMENTS] = self.content(arguments)
        span = self.tracer.start_span(
            f"{semconv.OPERATION_EXECUTE_TOOL} {tool_name}",
            kind=SpanKind.INTERNAL,
            attributes=attrs,
        )
        with trace.use_span(span, end_on_exit=False):
            try:
                yield ToolRun(span, self)
            except BaseException as exc:
                span.set_attribute(semconv.ERROR_TYPE, type(exc).__name__)
                span.set_status(Status(StatusCode.ERROR, str(exc)))
                raise
            finally:
                span.end()


class ServerCore(_CoreBase):
    """The server side of the MCP module."""

    def __init__(
        self,
        config: McpConfig | Settings | None = None,
        registry: ServerRegistry | None = None,
        *,
        tracer_provider: TracerProvider | None = None,
        meter_provider: MeterProvider | None = None,
    ) -> None:
        super().__init__(config, tracer_provider, meter_provider)
        self.registry = registry or ServerRegistry()
        self.client_names = ClientNames()
        self.tool_catalog = ToolCatalog()
        self._catalog_observed = False

    # -- receive ---------------------------------------------------------------

    def receive(
        self, message: Mapping[str, Any], transport: TransportInfo
    ) -> InboundMessage:
        """Start the handling of one message. See the module docstring."""
        started = time.perf_counter()
        method = message.get("method")
        if not isinstance(method, str):
            method = ""
        notification = is_notification(message)
        if notification and not self.settings.trace_notifications:
            return InboundMessage(
                self,
                _MessageFacts(method, {}, {}, None, None, None, None, None, {}),
                trace.INVALID_SPAN,
                None,
                transport,
                dict(message),
                None,
                traced=False,
            )

        params = params_of(message)
        meta = meta_of(params)
        session = transport.session
        self._learn_from_request(method, params, session)

        tool_name = params.get("name") if method == semconv.METHOD_TOOLS_CALL else None
        tool_name = tool_name if isinstance(tool_name, str) else None
        prompt_name = (
            params.get("name") if method == semconv.METHOD_PROMPTS_GET else None
        )
        prompt_name = prompt_name if isinstance(prompt_name, str) else None

        intent: str | None = None
        if tool_name is not None and is_object(params.get("arguments")):
            arguments = dict(params["arguments"])
            intent = self.intent.take(tool_name, arguments)
            params["arguments"] = arguments

        client_name, client_version = self._client_identity(
            method, params, meta, transport
        )
        parent, links = self._parent(meta, transport)

        facts = _MessageFacts(
            method=method,
            params=params,
            meta=meta,
            tool_name=tool_name,
            prompt_name=prompt_name,
            intent=intent,
            client_name=client_name,
            client_version=client_version,
            domain={},
        )
        request: ProviderRequest | None = None
        if self.domain.wants_request:
            request = ProviderRequest(
                method=method,
                params=params,
                meta=meta,
                tool_name=tool_name,
                prompt_name=prompt_name,
                client_name=client_name,
                client_version=client_version,
                session_id=session.session_id,
                headers=dict(transport.http.headers) if transport.http else {},
            )
        facts.domain = self.domain.for_message(request, parent)

        attrs = self._target_attributes(facts, transport)
        if facts.domain:
            # A domain key never overrides an attribute the SDK set.
            attrs = {**facts.domain, **attrs}
        self._request_id_attr(message, attrs)
        version = self._protocol_version(params, meta, transport)
        if version:
            attrs[semconv.MCP_PROTOCOL_VERSION] = version
        if transport.http:
            address = transport.http.client_address()
            if address:
                attrs[semconv.CLIENT_ADDRESS] = address
            user_agent = transport.http.header("user-agent")
            if user_agent:
                attrs[semconv.USER_AGENT_ORIGINAL] = user_agent
        facts.attributes = attrs

        span = self.tracer.start_span(
            self._span_name(facts),
            context=parent,
            kind=SpanKind.SERVER,
            attributes=attrs,
            links=links,
        )
        token = otel_context.attach(trace.set_span_in_context(span, parent))

        dispatch: dict[str, Any] | None = {**message, "params": params}
        if not params and "params" not in message:
            dispatch = dict(message)
        answer: dict[str, Any] | None = None
        inbound = InboundMessage(
            self,
            facts,
            span,
            token,
            transport,
            dispatch,
            answer,
            traced=True,
            started=started,
        )
        # The message as received: with the intent and the _meta, which the
        # handler does not see.
        inbound.set_request_size(message)
        if tool_name is not None and self.feedback.is_feedback_tool(tool_name):
            inbound.dispatch = None
            inbound.answer = self._answer_feedback(inbound, message, tool_name, params)
        return inbound

    # -- learning and identity -------------------------------------------------

    @staticmethod
    def _learn_from_request(
        method: str, params: Mapping[str, Any], session: SessionState
    ) -> None:
        if method != semconv.METHOD_INITIALIZE:
            return
        version = as_str(params.get("protocolVersion"))
        if version is not None:
            session.protocol_version = version
        client = as_object(params.get("clientInfo"))
        name = as_str(client.get("name")) if client is not None else None
        if client is not None and name is not None:
            session.client_name = name
            session.client_version = as_str(client.get("version"))

    @staticmethod
    def _client_identity(
        method: str,
        params: Mapping[str, Any],
        meta: Mapping[str, Any],
        transport: TransportInfo,
    ) -> tuple[str | None, str | None]:
        candidates: list[Any] = [meta.get(semconv.META_CLIENT_INFO)]
        if method == semconv.METHOD_INITIALIZE:
            candidates.append(params.get("clientInfo"))
        for candidate in candidates:
            client = as_object(candidate)
            name = as_str(client.get("name")) if client is not None else None
            if client is not None and name is not None:
                return name, as_str(client.get("version"))
        session = transport.session
        if session.client_name:
            return session.client_name, session.client_version
        user_agent = transport.http.header("user-agent") if transport.http else None
        if user_agent:
            # The first product token names the client on every request, also
            # on a protocol revision that sends clientInfo only once.
            product = user_agent.split(" ", 1)[0]
            name, _, version = product.partition("/")
            if name:
                return name, version or None
        return None, None

    @staticmethod
    def _protocol_version(
        params: Mapping[str, Any], meta: Mapping[str, Any], transport: TransportInfo
    ) -> str | None:
        value = meta.get(semconv.META_PROTOCOL_VERSION)
        if isinstance(value, str):
            return value
        header = (
            transport.http.header("mcp-protocol-version") if transport.http else None
        )
        if header:
            return header
        value = params.get("protocolVersion")
        if isinstance(value, str):
            return value
        return transport.session.protocol_version

    @staticmethod
    def _parent(
        meta: Mapping[str, Any], transport: TransportInfo
    ) -> tuple[Context, list[Link]]:
        """Choose the parent: _meta, then the HTTP headers, then the ambient context.

        When _meta is the parent, the span links the transport context: the
        MCP trace and the HTTP trace are different traces, and the link is
        the way back.

        When the session runs in a task that a request started, the ambient
        context is not used at all: it is the span of that first request,
        and every later message would hang under it.

        The configured propagator reads ``_meta``, whatever its keys: a
        deployment with another propagation format must still join the
        client's trace.
        """
        ambient = Context() if transport.session_task else otel_context.get_current()
        http_ctx: Context | None = None
        if transport.http and transport.http.headers:
            candidate = propagate.extract(dict(transport.http.headers))
            if trace.get_current_span(candidate).get_span_context().is_valid:
                http_ctx = candidate
        meta_ctx: Context | None = None
        carrier = {k: v for k, v in meta.items() if isinstance(v, str)}
        if carrier:
            candidate = propagate.extract(carrier)
            if trace.get_current_span(candidate).get_span_context().is_valid:
                meta_ctx = candidate
        if meta_ctx is not None:
            links: list[Link] = []
            for ctx in (http_ctx, ambient):
                if ctx is None:
                    continue
                span_context = trace.get_current_span(ctx).get_span_context()
                if span_context.is_valid:
                    links.append(Link(span_context))
                    break
            return meta_ctx, links
        if http_ctx is not None:
            return http_ctx, []
        return ambient, []

    # -- feedback ------------------------------------------------------------------

    def _answer_feedback(
        self,
        inbound: InboundMessage,
        message: Mapping[str, Any],
        tool_name: str,
        params: Mapping[str, Any],
    ) -> dict[str, Any]:
        arguments = as_object(params.get("arguments")) or {}
        # The inbound message is current here: receive() set it before.
        result = self.record_feedback(tool_name, arguments)
        reply: dict[str, Any] = {"jsonrpc": "2.0", "result": result}
        if "id" in message:
            reply["id"] = message["id"]
        return reply

    def record_feedback(
        self,
        tool_name: str,
        arguments: Mapping[str, Any],
        *,
        client: str | None = None,
    ) -> dict[str, Any]:
        """Record a feedback report and give the ``tools/call`` result for it.

        For a host that receives a feedback call through its own code: a
        wrapper tool that dispatches to the real tools, a code runner, or an
        agent path outside MCP. ``tool_name`` is the configured name of the
        feedback tool (``report_bug`` or ``request_feature``). An explicit
        ``client`` wins; otherwise the report names the client of the current
        request. Inside a request the report joins its trace and takes its
        domain attributes; outside one the trace id is empty and the domain
        comes from the provider, the baggage and the static attributes. The
        result is the reply the SDK gives to a direct call: the report id and
        a message, or a refusal with ``isError`` when a required argument is
        missing.
        """
        if not self.feedback.is_feedback_tool(tool_name):
            raise ValueError(f"{tool_name!r} is not a feedback tool of this server")
        inbound = _current_inbound.get()
        span = inbound.span if inbound is not None else trace.get_current_span()
        span_context = span.get_span_context()
        trace_id = (
            format(span_context.trace_id, "032x")
            if span_context.is_valid and span_context.trace_flags.sampled
            else ""
        )
        if inbound is not None:
            client = client or inbound.facts.client_name
            domain = inbound.facts.domain
        else:
            # No request is current: the provider sees the feedback call
            # itself, so a host that derives its attributes from context
            # variables gets them on a report filed outside MCP too.
            request: ProviderRequest | None = None
            if self.domain.wants_request:
                request = ProviderRequest(
                    method=semconv.METHOD_TOOLS_CALL,
                    params={"name": tool_name, "arguments": dict(arguments)},
                    meta={},
                    tool_name=tool_name,
                    client_name=client,
                )
            domain = self.domain.for_message(request, otel_context.get_current())
        report = self.feedback.build(
            tool_name,
            arguments,
            client=client,
            trace_id=trace_id,
            domain=domain,
            known_tools=self.registry.known_tools(),
        )
        if isinstance(report, Refusal):
            return {
                "content": [{"type": "text", "text": report.text}],
                "isError": True,
            }
        return self._record_feedback(tool_name, arguments, report)

    def set_intent(self, intent: str) -> bool:
        """Record the intent of the current request after the fact.

        A wrapper tool that finds the intent inside its nested arguments
        (through ``core.intent.take``) calls this, so the request span and
        every ``execute_tool`` span opened after it carry the value. False
        when no request is current.
        """
        inbound = _current_inbound.get()
        if inbound is None:
            return False
        value = intent[: self.settings.max_content_chars]
        inbound.facts.intent = value
        inbound.facts.attributes[semconv.GEN_AI_TOOL_CALL_INTENT] = value
        inbound.span.set_attribute(semconv.GEN_AI_TOOL_CALL_INTENT, value)
        return True

    def _record_feedback(
        self, tool_name: str, arguments: Mapping[str, Any], report: FeedbackReport
    ) -> dict[str, Any]:
        attrs = report.span_attributes()
        result = self.feedback.reply(report)
        with self.tool_span(tool_name, arguments) as run:
            run.span.set_attributes(attrs)
            run.span.add_event(semconv.EVENT_GEN_AI_FEEDBACK, attributes=attrs)
            run.set_result(result)
        counter_attrs: dict[str, Any] = {
            semconv.GEN_AI_FEEDBACK_TYPE: report.type,
            semconv.GEN_AI_FEEDBACK_CATEGORY: report.category,
            semconv.GEN_AI_FEEDBACK_SEVERITY: report.severity,
        }
        if report.tool_name:
            known: Container[str] | None = self.registry.known_tools()
            if known is not None:
                known = _Either(known, self.feedback.tool_names())
            counter_attrs[semconv.GEN_AI_FEEDBACK_TOOL_NAME] = guard(
                report.tool_name, known
            )
        counter_attrs.update(self.domain.for_metrics(report.attributes))
        self.instruments.feedback_reports.add(1, counter_attrs)
        self.feedback.publish(report)
        return result

    # -- replies -------------------------------------------------------------------

    def rewrite_reply(
        self, inbound: InboundMessage, reply: Mapping[str, Any] | None
    ) -> dict[str, Any] | None:
        """Give the reply the client must see: listing, instructions, hint.

        A reply the core leaves as it is comes back as the same object, so an
        adapter can see by identity that the library's response can go out
        untouched.
        """
        if reply is None:
            return None
        result = as_object(reply.get("result"))
        if result is None:
            return reply if isinstance(reply, dict) else dict(reply)
        method = inbound.facts.method
        new_result: dict[str, Any] | None = None
        listed = as_list(result.get("tools"))
        if method == semconv.METHOD_TOOLS_LIST and listed is not None:
            tools = self.intent.add_to_listing(listed)
            present: set[str] = set()
            for tool in tools:
                obj = as_object(tool)
                name = as_str(obj.get("name")) if obj is not None else None
                if name is not None:
                    present.add(name)
            tools.extend(t for t in self.feedback.listing() if t["name"] not in present)
            new_result = {**result, "tools": tools}
            self.registry.learn_tools(self._names_in(tools))
            self._record_listing(inbound, tools)
        elif method == semconv.METHOD_PROMPTS_LIST:
            prompts = as_list(result.get("prompts"))
            if prompts is not None:
                self.registry.learn_prompts(self._names_in(prompts))
        elif method == semconv.METHOD_INITIALIZE and self.settings.augment_instructions:
            extra = self.feedback.instructions_text(self.intent.enabled)
            if extra:
                own = as_str(result.get("instructions"))
                text = f"{own}\n\n{extra}" if own else extra
                new_result = {**result, "instructions": text}
        elif (
            method == semconv.METHOD_TOOLS_CALL
            and inbound.dispatch is not None
            and self.feedback.wants_hint(result)
        ):
            hint = self.feedback.bug_hint()
            content = as_list(result.get("content"))
            if hint and content is not None and not self._has_text(content, hint):
                new_result = {
                    **result,
                    "content": [*content, {"type": "text", "text": hint}],
                }
        if new_result is None:
            return reply if isinstance(reply, dict) else dict(reply)
        return {**reply, "result": new_result}

    def _record_listing(self, inbound: InboundMessage, tools: list[Any]) -> None:
        """Measure the tools the client sees and put them on the span."""
        self.tool_catalog.update(tools)
        if not self._catalog_observed:
            self.instruments.observe_catalog(self.tool_catalog)
            self._catalog_observed = True
        if self.settings.capture_tool_definitions:
            inbound.span.set_attribute(
                semconv.GEN_AI_TOOL_DEFINITIONS, tool_definitions(tools)
            )

    @staticmethod
    def _names_in(items: list[Any]) -> set[str]:
        names: set[str] = set()
        for item in items:
            obj = as_object(item)
            name = as_str(obj.get("name")) if obj is not None else None
            if name is not None:
                names.add(name)
        return names

    @staticmethod
    def _has_text(content: list[Any], text: str) -> bool:
        for item in content:
            obj = as_object(item)
            if obj is not None and obj.get("text") == text:
                return True
        return False

    def record_metrics(self, op: _Operation, seconds: float) -> None:
        known_tools: Container[str] | None = self.registry.known_tools()
        if known_tools is not None:
            known_tools = _Either(known_tools, self.feedback.tool_names())
        attrs = metric_attributes(
            op.facts.attributes,
            known_tools=known_tools,
            known_prompts=self.registry.known_prompts(),
            domain=self.domain.for_metrics(op.facts.domain),
        )
        attrs.pop(semconv.SERVER_ADDRESS, None)
        attrs.pop(semconv.SERVER_PORT, None)
        client = op.facts.attributes.get(semconv.MCP_CLIENT_NAME)
        if isinstance(client, str) and client:
            attrs[semconv.MCP_CLIENT_NAME] = self.client_names.admit(client)
        self.instruments.server_duration.record(seconds, attrs)
        if op.request_size is not None:
            self.instruments.server_request_size.record(op.request_size, attrs)
        if op.response_size is not None:
            self.instruments.server_response_size.record(op.response_size, attrs)


class ClientCore(_CoreBase):
    """The client side of the MCP module."""

    def __init__(
        self,
        config: McpConfig | Settings | None = None,
        *,
        tracer_provider: TracerProvider | None = None,
        meter_provider: MeterProvider | None = None,
    ) -> None:
        super().__init__(config, tracer_provider, meter_provider)

    def send(
        self,
        message: Mapping[str, Any],
        transport: TransportInfo,
        *,
        notification: bool | None = None,
    ) -> OutboundMessage:
        """Start one outgoing message. ``wire`` of the result goes on the wire.

        A message without an ``id`` is a notification, unless ``notification``
        says otherwise: an in-process transport has no wire ids, and its
        requests still get a span.
        """
        started = time.perf_counter()
        method = message.get("method")
        method = method if isinstance(method, str) else ""
        params = params_of(message)
        meta = meta_of(params)
        if notification is None:
            notification = is_notification(message)
        traced = not notification or self.settings.trace_notifications

        tool_name = params.get("name") if method == semconv.METHOD_TOOLS_CALL else None
        tool_name = tool_name if isinstance(tool_name, str) else None
        prompt_name = (
            params.get("name") if method == semconv.METHOD_PROMPTS_GET else None
        )
        prompt_name = prompt_name if isinstance(prompt_name, str) else None
        session = transport.session

        facts = _MessageFacts(
            method=method,
            params=params,
            meta=meta,
            tool_name=tool_name,
            prompt_name=prompt_name,
            intent=None,
            client_name=None,
            client_version=None,
            domain={},
        )
        ambient = otel_context.get_current()
        span: Span = trace.INVALID_SPAN
        token: object | None = None
        ctx = ambient
        if traced:
            request: ProviderRequest | None = None
            if self.domain.wants_request:
                request = ProviderRequest(
                    method=method,
                    params=params,
                    meta=meta,
                    tool_name=tool_name,
                    prompt_name=prompt_name,
                    session_id=session.session_id,
                )
            facts.domain = self.domain.for_message(request, ambient)
            attrs = self._target_attributes(facts, transport)
            if facts.domain:
                # A domain key never overrides an attribute the SDK set.
                attrs = {**facts.domain, **attrs}
            self._request_id_attr(message, attrs)
            version = (
                params.get("protocolVersion")
                if method == semconv.METHOD_INITIALIZE
                else session.protocol_version
            )
            if isinstance(version, str):
                attrs[semconv.MCP_PROTOCOL_VERSION] = version
            if transport.http:
                address, port = transport.http.server_address()
                if address:
                    attrs[semconv.SERVER_ADDRESS] = address
                    if port is not None:
                        attrs[semconv.SERVER_PORT] = port
            facts.attributes = attrs
            span = self.tracer.start_span(
                self._span_name(facts), kind=SpanKind.CLIENT, attributes=attrs
            )
            ctx = trace.set_span_in_context(span, ambient)
            token = otel_context.attach(ctx)

        # The configured global propagator writes the keys, so a deployment
        # that uses another format gets that format here too. The keys the
        # propagator owns are overwritten: a stale traceparent the caller
        # copied from another message would break the trace in silence.
        # Every other key the caller set stays.
        carrier: dict[str, str] = {}
        propagate.inject(carrier, context=ctx)
        if meta:
            owned = propagate.get_global_textmap().fields
            new_meta = {k: v for k, v in meta.items() if k not in owned}
            new_meta.update(carrier)
        else:
            new_meta = carrier
        wire = dict(message)
        if new_meta:
            wire["params"] = {**params, "_meta": new_meta}
        outbound = OutboundMessage(
            self, facts, span, token, transport, wire, traced, started=started
        )
        outbound.set_request_size(wire)
        return outbound

    def learn_from_reply(
        self, op: OutboundMessage, reply: Mapping[str, Any] | None
    ) -> None:
        if reply is None:
            return
        result = as_object(reply.get("result"))
        if result is None:
            return
        session = op.transport.session
        method = op.facts.method
        version = as_str(result.get("protocolVersion"))
        if method == semconv.METHOD_INITIALIZE and version is not None:
            session.protocol_version = version
        elif method == semconv.METHOD_TOOLS_LIST:
            tools = as_list(result.get("tools"))
            if tools is not None:
                session.known_tools = self._names_of(tools)
        elif method == semconv.METHOD_PROMPTS_LIST:
            prompts = as_list(result.get("prompts"))
            if prompts is not None:
                session.known_prompts = self._names_of(prompts)

    @staticmethod
    def _names_of(items: list[Any]) -> set[str]:
        names: set[str] = set()
        for item in items:
            obj = as_object(item)
            name = as_str(obj.get("name")) if obj is not None else None
            if name is not None:
                names.add(name)
        return names

    def record_metrics(self, op: _Operation, seconds: float) -> None:
        session = op.transport.session
        attrs = metric_attributes(
            op.facts.attributes,
            known_tools=session.known_tools,
            known_prompts=session.known_prompts,
            domain=self.domain.for_metrics(op.facts.domain),
        )
        self.instruments.client_duration.record(seconds, attrs)
        if op.request_size is not None:
            self.instruments.client_request_size.record(op.request_size, attrs)
        if op.response_size is not None:
            self.instruments.client_response_size.record(op.response_size, attrs)
