# SPDX-License-Identifier: Apache-2.0
"""P3 on a live stateful streamable HTTP server (rule P3 of propagation.md).

The session task of a stateful server is started once, in whatever context
the process had at that moment. Every request on the session must still
take its own HTTP context as the parent, never that stale one. A raw HTTP
client drives the library's ASGI app in-process, so each request can carry
its own ``traceparent`` header and nothing injects ``_meta``.
"""

from __future__ import annotations

import json
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from contextvars import ContextVar
from typing import Any

import pytest

from oodle_sdk.mcp import instrument, instrument_client
from tests.live import lib
from tests.live.conftest import Telemetry, mcp_major

pytestmark = pytest.mark.skipif(mcp_major() is None, reason="mcp is not installed")

TRACE_A = "7d1c3e0a9b4f4d2e8a6c5b7e9f0a1b2c"
TRACE_B = "8e2d4f1b0c5a4e3f9b7d6c8f0a1b2c3d"
SPAN_A = "1a2b3c4d5e6f7081"
SPAN_B = "2b3c4d5e6f708192"
BASE_URL = "http://127.0.0.1:8000"
# The newest revision that every supported library release accepts.
PROTOCOL = "2025-06-18"


def _httpx() -> Any:
    """mcp 2.x depends on httpx2, 1.x on httpx; the test uses what is there."""
    try:
        import httpx2 as httpx
    except ImportError:
        import httpx
    return httpx


def _asgi_app(server: Any, *, stateless: bool = False) -> Any:
    """The library's streamable HTTP app, with JSON replies so a buffered
    ASGI transport sees whole responses."""
    if mcp_major() == 2:
        return server.streamable_http_app(json_response=True, stateless_http=stateless)
    server.settings.json_response = True
    server.settings.stateless_http = stateless
    return server.streamable_http_app()


class RawClient:
    """The few JSON-RPC posts a session needs, each with its own headers."""

    def __init__(self, http: Any) -> None:
        self._http = http
        self.session_id: str | None = None
        self._next_id = 1

    async def post(
        self, method: str, params: dict[str, Any] | None = None, **headers: str
    ) -> dict[str, Any] | None:
        body: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        notification = method.startswith("notifications/")
        if not notification:
            body["id"] = self._next_id
            self._next_id += 1
        if params is not None:
            body["params"] = params
        sent = {
            "accept": "application/json, text/event-stream",
            "content-type": "application/json",
            "mcp-protocol-version": PROTOCOL,
            **headers,
        }
        if self.session_id:
            sent["mcp-session-id"] = self.session_id
        response = await self._http.post("/mcp", json=body, headers=sent)
        if response.status_code >= 400:
            raise AssertionError(
                f"{method}: HTTP {response.status_code} {response.text}"
            )
        if self.session_id is None:
            self.session_id = response.headers.get("mcp-session-id")
        if notification:
            return None
        return json.loads(response.text)

    async def initialize(self) -> None:
        await self.post(
            "initialize",
            {
                "protocolVersion": PROTOCOL,
                "capabilities": {},
                "clientInfo": {"name": "raw-test", "version": "0"},
            },
        )
        await self.post("notifications/initialized")


@asynccontextmanager
async def _session(
    telemetry: Telemetry,
    wrap_app: Any = None,
    *,
    stateless: bool = False,
    **config: Any,
) -> AsyncIterator[tuple[RawClient, Any]]:
    httpx = _httpx()
    server = lib.make_server("http-live", telemetry.tracer_provider)
    instrument(
        server,
        tracer_provider=telemetry.tracer_provider,
        meter_provider=telemetry.meter_provider,
        **config,
    )
    app = _asgi_app(server, stateless=stateless)
    if wrap_app is not None:
        app = wrap_app(app)
    tracer = telemetry.tracer_provider.get_tracer("test.startup")
    # The session manager starts inside this span, so a server that took the
    # ambient context would parent every request under "startup".
    with tracer.start_as_current_span("startup"):
        async with (
            server.session_manager.run(),
            httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url=BASE_URL
            ) as http,
        ):
            client = RawClient(http)
            await client.initialize()
            yield client, server


def _text(reply: dict[str, Any] | None) -> str:
    assert reply is not None
    return str(reply["result"]["content"][0]["text"])


async def test_each_request_takes_its_own_http_parent(telemetry: Telemetry) -> None:
    async with _session(telemetry) as (client, _server):
        first = await client.post(
            "tools/call",
            {"name": "add", "arguments": {"a": 1, "b": 2}},
            traceparent=f"00-{TRACE_A}-{SPAN_A}-01",
        )
        second = await client.post(
            "tools/call",
            {"name": "add", "arguments": {"a": 3, "b": 4}},
            traceparent=f"00-{TRACE_B}-{SPAN_B}-01",
        )
        third = await client.post(
            "tools/call", {"name": "add", "arguments": {"a": 5, "b": 6}}
        )
    assert (_text(first), _text(second), _text(third)) == ("3", "7", "11")

    startup = telemetry.spans_named("startup")[0]
    spans = telemetry.spans_named("tools/call add")
    assert [s.kind.name for s in spans] == ["SERVER"] * 3
    by_args = {
        json.loads(str(dict(s.attributes or {})["gen_ai.tool.call.arguments"]))["a"]: s
        for s in spans
    }
    for a, trace_id, span_id in ((1, TRACE_A, SPAN_A), (3, TRACE_B, SPAN_B)):
        span = by_args[a]
        assert f"{span.context.trace_id:032x}" == trace_id
        assert span.parent is not None
        assert f"{span.parent.span_id:016x}" == span_id
        assert not span.links
        # The header won over the context the session task was started in.
        assert span.context.trace_id != startup.context.trace_id
    # With neither a header nor _meta, the request is a new root: the
    # context the session task was started in is stale on every request.
    plain = by_args[5]
    assert plain.parent is None, plain.parent
    assert plain.context.trace_id != startup.context.trace_id


async def test_http_facts_reach_the_span(telemetry: Telemetry) -> None:
    async with _session(telemetry) as (client, _server):
        await client.post(
            "tools/call",
            {"name": "add", "arguments": {"a": 1, "b": 1}},
            **{"user-agent": "raw-test/1", "x-forwarded-for": "203.0.113.7, 10.0.0.1"},
        )
        session_id = client.session_id
    assert session_id
    span = telemetry.spans_named("tools/call add")[0]
    attrs = dict(span.attributes or {})
    assert attrs["mcp.session.id"] == session_id
    assert attrs["network.transport"] == "tcp"
    assert attrs["network.protocol.name"] == "http"
    assert attrs["client.address"] == "203.0.113.7"
    assert attrs["user_agent.original"] == "raw-test/1"
    assert attrs["mcp.client.name"] == "raw-test"
    assert attrs["mcp.protocol.version"] == PROTOCOL
    init = telemetry.spans_named("initialize")[0]
    assert dict(init.attributes or {})["mcp.session.id"] == session_id
    points = telemetry.metric_points("mcp.server.operation.duration")
    tool_points = [p for p in points if p[0].get("gen_ai.tool.name") == "add"]
    assert len(tool_points) == 1
    assert tool_points[0][0]["network.protocol.name"] == "http"


# What a host's per-request ASGI middleware would set.
_tenant_var: ContextVar[str | None] = ContextVar("test_tenant", default=None)


def _tenant_middleware(app: Any) -> Any:
    async def wrapped(scope: Any, receive: Any, send: Any) -> None:
        headers = {k.decode().lower(): v.decode() for k, v in scope.get("headers", [])}
        token = _tenant_var.set(headers.get("x-tenant"))
        try:
            await app(scope, receive, send)
        finally:
            _tenant_var.reset(token)

    return wrapped


async def test_provider_reads_each_request_from_its_headers(
    telemetry: Telemetry,
) -> None:
    """On a stateful session the task that runs the provider differs between
    library generations, so a context variable that per-request middleware
    set is not reliable there; the request's own headers are. The test
    documents the supported path and records what each generation does."""
    seen_vars: list[str | None] = []

    def provider(request: Any) -> dict[str, Any]:
        if request.method != "tools/call":
            return {}
        seen_vars.append(_tenant_var.get())
        tenant = request.headers.get("x-tenant") if request.headers else None
        return {"example.tenant": tenant or "none"}

    async with _session(
        telemetry, wrap_app=_tenant_middleware, attributes_provider=provider
    ) as (client, _server):
        for tenant in ("acme", "globex"):
            await client.post(
                "tools/call",
                {"name": "add", "arguments": {"a": 1, "b": 1}},
                **{"x-tenant": tenant},
            )
    spans = telemetry.spans_named("tools/call add")
    tenants = sorted(str(dict(s.attributes or {})["example.tenant"]) for s in spans)
    assert tenants == ["acme", "globex"], tenants
    if mcp_major() == 1:
        # The session task was started by the initialize request, which
        # carried no tenant: the tool call's own variable is not seen.
        assert seen_vars == [None, None], seen_vars
    else:
        # mcp 2.x runs each message in the task of its own request.
        assert seen_vars == ["acme", "globex"], seen_vars


async def test_provider_reads_a_context_variable_on_a_stateless_server(
    telemetry: Telemetry,
) -> None:
    """On a stateless server each message runs in the task of its own HTTP
    request, so a context variable that per-request middleware set reaches
    the provider: the path the contract allows there."""

    def provider(request: Any) -> dict[str, Any]:
        if request.method != "tools/call":
            return {}
        return {"example.tenant": _tenant_var.get() or "none"}

    async with _session(
        telemetry,
        wrap_app=_tenant_middleware,
        stateless=True,
        attributes_provider=provider,
    ) as (client, _server):
        for tenant in ("acme", "globex"):
            await client.post(
                "tools/call",
                {"name": "add", "arguments": {"a": 1, "b": 1}},
                **{"x-tenant": tenant},
            )
    spans = telemetry.spans_named("tools/call add")
    tenants = sorted(str(dict(s.attributes or {})["example.tenant"]) for s in spans)
    assert tenants == ["acme", "globex"], tenants


async def test_session_duration_is_recorded_when_the_session_ends(
    telemetry: Telemetry,
) -> None:
    async with _session(telemetry) as (client, _server):
        await client.post("tools/call", {"name": "add", "arguments": {"a": 1, "b": 1}})
        await client._http.delete(
            "/mcp", headers={"mcp-session-id": client.session_id or ""}
        )
    points = telemetry.metric_points("mcp.server.session.duration")
    assert len(points) == 1, points
    assert points[0][0]["network.protocol.name"] == "http"
    assert points[0][0]["network.transport"] == "tcp"


@pytest.mark.skipif(mcp_major() != 1, reason="the stream-pair ClientSession is 1.x")
async def test_a_client_names_the_server_from_the_transport_object(
    telemetry: Telemetry,
) -> None:
    """The URL reaches the session also when the factory's name was bound early.

    A host that wrote ``from mcp.client.streamable_http import
    streamablehttp_client`` before the SDK was installed holds the original
    factory; the transport object the factory builds is what the SDK sees.
    The first session installs the SDK; a transport object that no session
    read gives way to the next one; a session built without a transport must
    not inherit the URL of the one before it.
    """
    import anyio
    from mcp import ClientSession
    from mcp.client.streamable_http import StreamableHTTPTransport

    async def one_session(url: str | None) -> None:
        if url is not None:
            # A transport whose connect failed: no session read its hint.
            StreamableHTTPTransport("http://127.0.0.1:2/mcp")
            # What the (unpatched) factory builds right before the session.
            StreamableHTTPTransport(url)
        _to_client, read = anyio.create_memory_object_stream[Any](0)
        write, _from_client = anyio.create_memory_object_stream[Any](0)
        async with ClientSession(read, write) as session:
            instrument_client(
                session,
                tracer_provider=telemetry.tracer_provider,
                meter_provider=telemetry.meter_provider,
            )

    await one_session(None)
    await one_session("http://127.0.0.1:1/mcp")
    await one_session(None)
    points = telemetry.metric_points("mcp.client.session.duration")
    # The first session was entered before the SDK was installed, so its exit
    # hook is the library's own and it records no point; the second names
    # the server; the third, without a transport, must not inherit the URL.
    addresses = [attrs.get("server.address") for attrs, _ in points]
    assert addresses == ["127.0.0.1", None], points
    assert points[0][0]["server.port"] == 1
