# SPDX-License-Identifier: Apache-2.0
"""One face over the ``mcp`` 1.x and 2.x high-level APIs, for the live tests."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from typing import Any

from opentelemetry.sdk.trace import TracerProvider

from tests.live.conftest import mcp_major


def dump(model: Any) -> dict[str, Any]:
    return dict(model.model_dump(by_alias=True, mode="json", exclude_none=True))


class Connection:
    """A connected client: ``call_tool`` and ``list_tools`` in wire form."""

    def __init__(self, session: Any, caller: Any) -> None:
        self.session = session
        self._caller = caller

    async def call_tool(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        result = await self._caller.call_tool(name, arguments)
        return dump(result)

    async def list_tools(self) -> list[dict[str, Any]]:
        result = await self._caller.list_tools()
        tools = getattr(result, "tools", result)
        return [dump(t) for t in tools]


def make_server(name: str, tracer_provider: TracerProvider) -> Any:
    """A server with the tools the tests call.

    ``add`` must see no ``intent`` argument, or its validation fails.
    ``fail`` raises, so the library answers with an isError result.
    ``nested`` opens a child span and a span on a worker thread (P4).
    ``fetch`` makes one HTTP request with httpx, for the HTTP client span (P4).
    ``wait`` blocks until ``release`` is set, for the concurrency test (P5).
    """
    if mcp_major() == 2:
        from mcp.server.mcpserver import MCPServer

        server: Any = MCPServer(name)
    else:
        from mcp.server.fastmcp import FastMCP

        server = FastMCP(name)
    tracer = tracer_provider.get_tracer("test.handlers")
    release: asyncio.Event = asyncio.Event()
    entered: dict[str, asyncio.Event] = {}
    server.__dict__["_test_release"] = release
    server.__dict__["_test_entered"] = entered

    @server.tool()
    def add(a: int, b: int) -> int:
        return a + b

    @server.tool()
    def fail(message: str) -> str:
        raise ValueError(message)

    @server.tool()
    async def nested() -> str:
        with tracer.start_as_current_span("inner"):

            def work() -> str:
                with tracer.start_as_current_span("threaded"):
                    return "done"

            return await asyncio.to_thread(work)

    @server.tool()
    async def fetch(url: str) -> str:
        import httpx

        async with httpx.AsyncClient() as client:
            response = await client.get(url)
            return response.text

    @server.tool()
    async def wait(tag: str) -> str:
        with tracer.start_as_current_span(f"inner {tag}"):
            entered.setdefault(tag, asyncio.Event()).set()
            await release.wait()
            return tag

    return server


async def wait_until_inside(server: Any, *tags: str, timeout: float = 5.0) -> None:
    """Return once every ``wait`` call with one of ``tags`` is in its handler."""
    entered: dict[str, asyncio.Event] = server.__dict__["_test_entered"]
    for tag in tags:
        await asyncio.wait_for(entered.setdefault(tag, asyncio.Event()).wait(), timeout)


def release(server: Any) -> None:
    server.__dict__["_test_release"].set()


def modes() -> list[str]:
    """The in-process connection modes of the installed library.

    mcp 2.x connects a test client either over JSON-RPC streams with the
    initialize handshake (``legacy``) or through a direct in-process pair
    without framing (``auto``). 1.x has only the stream form.
    """
    return ["auto", "legacy"] if mcp_major() == 2 else ["legacy"]


@asynccontextmanager
async def connect(server: Any, mode: str = "legacy") -> AsyncIterator[Connection]:
    """An in-process client for ``server``, through the library's own transport."""
    if mcp_major() == 2:
        from mcp import Client

        async with Client(server, mode=mode) as client:
            yield Connection(client.session, client)
    else:
        from mcp.shared.memory import create_connected_server_and_client_session

        async with create_connected_server_and_client_session(server) as session:
            yield Connection(session, session)


Factory = Callable[[], Any]
