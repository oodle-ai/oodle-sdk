# SPDX-License-Identifier: Apache-2.0
"""The ``oodle_mcp`` entry point under ``opentelemetry-instrument``.

A child process runs a server and a client with no SDK call in its code.
The auto-instrumentation loads ``McpInstrumentor`` through the entry point,
and the console exporter prints the spans the SDK recorded.
"""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

import pytest

from tests.live.conftest import mcp_major

pytestmark = pytest.mark.skipif(mcp_major() is None, reason="mcp is not installed")

PYTHON_ROOT = Path(__file__).resolve().parents[2]
INSTRUMENT = Path(sys.executable).with_name("opentelemetry-instrument")

SCRIPT = """
import asyncio
from opentelemetry import trace
from tests.live import lib

async def main() -> None:
    server = lib.make_server("auto", trace.get_tracer_provider())
    async with lib.connect(server) as conn:
        result = await conn.call_tool("add", {"a": 2, "b": 3, "intent": "sum"})
    print("RESULT", result["content"][0]["text"])

asyncio.run(main())
"""


def _distro_present() -> bool:
    try:
        import opentelemetry.distro  # noqa: F401
    except ImportError:
        return False
    return INSTRUMENT.exists()


def _run(tmp_path: Path, **env: str) -> str:
    script = tmp_path / "server_and_client.py"
    script.write_text(SCRIPT, encoding="utf-8")
    full_env = {
        **os.environ,
        "OTEL_TRACES_EXPORTER": "console",
        "OTEL_METRICS_EXPORTER": "none",
        "OTEL_LOGS_EXPORTER": "none",
        "OTEL_SERVICE_NAME": "auto-test",
        "PYTHONPATH": str(PYTHON_ROOT),
        **env,
    }
    done = subprocess.run(
        [str(INSTRUMENT), sys.executable, str(script)],
        cwd=PYTHON_ROOT,
        env=full_env,
        capture_output=True,
        text=True,
        timeout=120,
        check=False,
    )
    assert done.returncode == 0, done.stderr[-4000:]
    assert "RESULT 5" in done.stdout, done.stdout[-2000:]
    return done.stdout


@pytest.mark.skipif(
    not _distro_present(), reason="opentelemetry-distro is not installed"
)
def test_entry_point_records_spans_without_a_code_change(tmp_path: Path) -> None:
    out = _run(tmp_path)
    assert out.count('"name": "tools/call add"') == 2, out[-3000:]
    assert '"gen_ai.tool.call.intent": "sum"' in out
    assert '"kind": "SpanKind.SERVER"' in out
    assert '"kind": "SpanKind.CLIENT"' in out


@pytest.mark.skipif(
    not _distro_present(), reason="opentelemetry-distro is not installed"
)
def test_the_standard_switch_turns_the_entry_point_off(tmp_path: Path) -> None:
    out = _run(tmp_path, OTEL_PYTHON_DISABLED_INSTRUMENTATIONS="oodle_mcp")
    # A library with spans of its own still prints them; what must be gone
    # is what only the SDK records.
    assert "gen_ai.tool.call.intent" not in out, out[-3000:]
    assert "gen_ai.tool.call.arguments" not in out, out[-3000:]
