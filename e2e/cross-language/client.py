# SPDX-License-Identifier: Apache-2.0
"""A Python MCP client over stdio, instrumented with oodle_sdk.mcp.

Usage: client.py <server command...>. The server process writes its spans
to the file named by `E2E_SERVER_SPANS`. The last line on stdout is the
JSON of the tool's text result.
"""

from __future__ import annotations

import asyncio
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import get_default_environment, stdio_client
from spans_sink import setup_telemetry

from oodle_sdk.mcp import instrument_client


async def main(command: list[str]) -> None:
    provider = setup_telemetry()
    tracer = provider.get_tracer("e2e")
    params = StdioServerParameters(
        command=command[0],
        args=command[1:],
        env={**get_default_environment(), "E2E_SPANS": os.environ["E2E_SERVER_SPANS"]},
    )
    async with (
        stdio_client(params) as (read, write),
        ClientSession(read, write) as session,
    ):
        instrument_client(session, tracer_provider=provider)
        await session.initialize()
        with tracer.start_as_current_span("e2e client"):
            result = await session.call_tool(
                "add", {"a": 2, "b": 3, "intent": "add two numbers"}
            )
    provider.shutdown()
    text = getattr(result.content[0], "text", None)
    print(json.dumps({"text": text, "isError": bool(result.isError)}))


asyncio.run(main(sys.argv[1:]))
