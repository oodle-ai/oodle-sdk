# SPDX-License-Identifier: Apache-2.0
"""A Python MCP server, instrumented with oodle_sdk.mcp.

Over stdio by default; `--http PORT` serves streamable HTTP on
127.0.0.1:PORT at `/mcp`.
"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from mcp.server.fastmcp import FastMCP
from spans_sink import setup_telemetry

from oodle_sdk.mcp import instrument

provider = setup_telemetry()
port = int(sys.argv[sys.argv.index("--http") + 1]) if "--http" in sys.argv else None
server = FastMCP(
    "cross-language", host="127.0.0.1", port=port or 0, log_level="WARNING"
)


@server.tool()
def add(a: int, b: int) -> int:
    """Add two numbers."""
    return a + b


instrument(server, tracer_provider=provider)
try:
    server.run("streamable-http" if port is not None else "stdio")
finally:
    provider.shutdown()
