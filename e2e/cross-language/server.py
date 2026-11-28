# SPDX-License-Identifier: Apache-2.0
"""A Python MCP server over stdio, instrumented with oodle_sdk.mcp."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from mcp.server.fastmcp import FastMCP
from spans_sink import setup_telemetry

from oodle_sdk.mcp import instrument

provider = setup_telemetry()
server = FastMCP("cross-language")


@server.tool()
def add(a: int, b: int) -> int:
    """Add two numbers."""
    return a + b


instrument(server, tracer_provider=provider)
try:
    server.run("stdio")
finally:
    provider.shutdown()
