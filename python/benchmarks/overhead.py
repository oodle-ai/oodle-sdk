# SPDX-License-Identifier: Apache-2.0
"""The latency the SDK adds to one tool call.

A FastMCP server and a client session connected in memory call `add` many
times, once without the SDK and once with `instrument()` and
`instrument_client()` on a tracer provider that drops every span. The
report gives the latency per call of both runs and the difference of the
medians: the cost of two spans, the `_meta` rewrite and the listing
rewrite, without the cost of an exporter.

Run: `uv run --with "mcp<2" python benchmarks/overhead.py [--calls N]`
"""

from __future__ import annotations

import argparse
import asyncio
import statistics
import time
from typing import Any

from mcp.server.fastmcp import FastMCP
from mcp.shared.memory import create_connected_server_and_client_session
from opentelemetry.sdk.trace import TracerProvider

from oodle_sdk.mcp import McpConfig, instrument, instrument_client, uninstrument


def make_server() -> FastMCP:
    server = FastMCP("bench", log_level="WARNING")

    @server.tool()
    def add(a: int, b: int) -> int:
        return a + b

    return server


async def timings(
    server: Any, calls: int, instrumented: bool, capture: bool
) -> list[float]:
    provider = TracerProvider()  # no processor: spans end and are dropped
    config = McpConfig(capture_content=capture)
    if instrumented:
        instrument(server, config, tracer_provider=provider)
    out: list[float] = []
    # The low-level server behind a FastMCP; a benchmark may take the handle.
    low_level = server._mcp_server
    async with create_connected_server_and_client_session(low_level) as session:
        if instrumented:
            instrument_client(session, config, tracer_provider=provider)
        for _ in range(calls // 10):  # warm-up
            await session.call_tool("add", {"a": 1, "b": 2})
        for _ in range(calls):
            start = time.perf_counter()
            await session.call_tool("add", {"a": 1, "b": 2, "intent": "sum"})
            out.append(time.perf_counter() - start)
    if instrumented:
        uninstrument()
    return out


def report(label: str, plain: list[float], traced: list[float]) -> None:
    def q(values: list[float], p: float) -> float:
        return statistics.quantiles(values, n=100)[int(p) - 1] * 1000

    p50 = statistics.median(plain) * 1000
    t50 = statistics.median(traced) * 1000
    print(f"{label}")
    print(f"  without the SDK: p50 {p50:.3f} ms  p95 {q(plain, 95):.3f} ms")
    print(f"  with the SDK:    p50 {t50:.3f} ms  p95 {q(traced, 95):.3f} ms")
    print(f"  added per call:  p50 {t50 - p50:.3f} ms")


async def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--calls", type=int, default=2000)
    args = parser.parse_args()
    plain = await timings(make_server(), args.calls, instrumented=False, capture=False)
    for capture in (False, True):
        traced = await timings(
            make_server(), args.calls, instrumented=True, capture=capture
        )
        report(
            f"content capture {'on' if capture else 'off'} ({args.calls} calls)",
            plain,
            traced,
        )


if __name__ == "__main__":
    asyncio.run(main())
