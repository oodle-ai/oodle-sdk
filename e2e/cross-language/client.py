# SPDX-License-Identifier: Apache-2.0
"""A Python MCP client, instrumented with oodle_sdk.mcp.

Usage: `client.py <server command...>` spawns the server over stdio; the
server process writes its spans to the file named by `E2E_SERVER_SPANS`.
`client.py --url URL` connects over streamable HTTP to a server that runs
already. The last line on stdout is the JSON of the tool's text result.
"""

from __future__ import annotations

import asyncio
import json
import os
import sys
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).parent))

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import get_default_environment, stdio_client
from mcp.client.streamable_http import streamablehttp_client
from spans_sink import setup_telemetry

from oodle_sdk.mcp import instrument_client


@asynccontextmanager
async def streams(command: list[str]) -> AsyncIterator[tuple[Any, Any]]:
    """The read and write streams of the transport the arguments name."""
    if command[:1] == ["--url"]:
        async with streamablehttp_client(command[1]) as (read, write, _session_id):
            yield read, write
        return
    params = StdioServerParameters(
        command=command[0],
        args=command[1:],
        env={**get_default_environment(), "E2E_SPANS": os.environ["E2E_SERVER_SPANS"]},
    )
    async with stdio_client(params) as (read, write):
        yield read, write


async def main(command: list[str]) -> None:
    provider = setup_telemetry()
    tracer = provider.get_tracer("e2e")
    # The transport is built before this process instruments its first
    # session, so the SDK did not see it: `server_url` names the server.
    server_url = command[1] if command[:1] == ["--url"] else None
    async with (
        streams(command) as (read, write),
        ClientSession(read, write) as session,
    ):
        instrument_client(session, tracer_provider=provider, server_url=server_url)
        await session.initialize()
        with tracer.start_as_current_span("e2e client"):
            result = await session.call_tool(
                "add", {"a": 2, "b": 3, "intent": "add two numbers"}
            )
    provider.shutdown()
    text = getattr(result.content[0], "text", None)
    print(json.dumps({"text": text, "isError": bool(result.isError)}))


asyncio.run(main(sys.argv[1:]))
