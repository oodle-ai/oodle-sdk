#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the cross-language pairings over stdio and check that each gives one trace.

Every pairing starts a client process that spawns the server process, calls
the `add` tool with an intent, and exits. Both processes write their spans as
JSON lines; this script reads both files and checks the contract across the
language border: one trace id, the client span as the parent of the server
span, and the server attributes of the call.

Usage: run.py [--pair ts-py,py-ts,...] [--python PATH] [--node PATH]

The Python side runs in `.venv` next to this file (built with `uv` on the
first run: the package in `../../python`, `mcp` 1.x, the OpenTelemetry SDK).
The Node side needs `npm ci` in this directory and `npm run build` in
`../../typescript` first.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
PAIRS = ["ts-py", "py-ts", "py-py", "ts-ts"]
TIMEOUT_S = 120


class FailureError(Exception):
    pass


def python_interpreter(explicit: str | None) -> str:
    if explicit:
        return explicit
    venv = HERE / ".venv"
    python = venv / "bin" / "python"
    if not python.exists():
        uv = shutil.which("uv")
        if uv is None:
            raise FailureError(
                "uv is not on PATH; pass --python with a prepared interpreter"
            )
        subprocess.run([uv, "venv", "-q", str(venv)], check=True)
        subprocess.run(
            [
                uv,
                "pip",
                "install",
                "-q",
                "--python",
                str(python),
                "-e",
                str(ROOT / "python"),
                "mcp>=1.21.1,<2",
                "opentelemetry-sdk>=1.26",
            ],
            check=True,
        )
    return str(python)


def commands(python: str, node: str) -> dict[str, dict[str, list[str]]]:
    return {
        "py": {
            "client": [python, str(HERE / "client.py")],
            "server": [python, str(HERE / "server.py")],
        },
        "ts": {
            "client": [node, str(HERE / "client.mjs")],
            "server": [node, str(HERE / "server.mjs")],
        },
    }


def read_spans(path: Path) -> list[dict]:
    if not path.exists():
        raise FailureError(f"{path.name}: no spans written")
    return [
        json.loads(line)
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]


def one(spans: list[dict], name: str, kind: str) -> dict:
    found = [s for s in spans if s["name"] == name and s["kind"] == kind]
    if len(found) != 1:
        names = sorted(f"{s['kind']} {s['name']}" for s in spans)
        raise FailureError(
            f"expected one {kind} span {name!r}, found {len(found)}; spans: {names}"
        )
    return found[0]


def check(client: list[dict], server: list[dict], result: dict) -> list[str]:
    facts: list[str] = []
    if result.get("text") != "5" or result.get("isError"):
        raise FailureError(f"the tool answered {result!r}, expected text '5'")
    root = one(client, "e2e client", "INTERNAL")
    call = one(client, "tools/call add", "CLIENT")
    served = one(server, "tools/call add", "SERVER")
    if call["parent_span_id"] != root["span_id"]:
        raise FailureError("the CLIENT span is not under the caller's span")
    if served["trace_id"] != call["trace_id"]:
        raise FailureError(
            f"two trace ids: client {call['trace_id']} server {served['trace_id']}"
        )
    if served["parent_span_id"] != call["span_id"]:
        raise FailureError("the SERVER span's parent is not the CLIENT span")
    facts.append(f"trace {served['trace_id']}")
    attrs = served["attributes"]
    expected = {
        "mcp.method.name": "tools/call",
        "gen_ai.tool.name": "add",
        "gen_ai.tool.call.intent": "add two numbers",
        "network.transport": "pipe",
    }
    for key, value in expected.items():
        if attrs.get(key) != value:
            raise FailureError(
                f"server span {key}={attrs.get(key)!r}, expected {value!r}"
            )
    if "gen_ai.tool.call.intent" in call["attributes"]:
        raise FailureError(
            "the CLIENT span carries the intent; only the server records it"
        )
    if served["status"] == "ERROR" or call["status"] == "ERROR":
        raise FailureError("a span of the call has status ERROR")
    # Every request the client sent has one SERVER span under its CLIENT span.
    for span in server:
        if span["kind"] != "SERVER":
            continue
        parents = [c for c in client if c["span_id"] == span["parent_span_id"]]
        if (
            len(parents) != 1
            or parents[0]["kind"] != "CLIENT"
            or parents[0]["name"] != span["name"]
        ):
            raise FailureError(
                f"server span {span['name']!r} has no matching CLIENT parent"
            )
    facts.append(f"{sum(1 for s in server if s['kind'] == 'SERVER')} requests paired")
    return facts


def run_pair(pair: str, cmds: dict) -> list[str]:
    client_lang, server_lang = pair.split("-")
    with tempfile.TemporaryDirectory(prefix="oodle-e2e-") as tmp:
        client_spans = Path(tmp) / "client.jsonl"
        server_spans = Path(tmp) / "server.jsonl"
        env = {
            **os.environ,
            "E2E_SPANS": str(client_spans),
            "E2E_SERVER_SPANS": str(server_spans),
        }
        argv = cmds[client_lang]["client"] + cmds[server_lang]["server"]
        proc = subprocess.run(
            argv,
            check=False,
            env=env,
            capture_output=True,
            text=True,
            timeout=TIMEOUT_S,
        )
        if proc.returncode != 0:
            raise FailureError(
                f"client exited {proc.returncode}\n{proc.stderr[-2000:]}"
            )
        lines = [line for line in proc.stdout.splitlines() if line.strip()]
        if not lines:
            raise FailureError(f"the client printed no result\n{proc.stderr[-2000:]}")
        result = json.loads(lines[-1])
        return check(read_spans(client_spans), read_spans(server_spans), result)


def main() -> int:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument(
        "--pair",
        default=",".join(PAIRS),
        help="comma-separated pairings, client-server",
    )
    parser.add_argument(
        "--python",
        help="a Python interpreter with mcp, oodle-sdk and opentelemetry-sdk",
    )
    parser.add_argument("--node", default=shutil.which("node") or "node")
    args = parser.parse_args()
    pairs = [p.strip() for p in args.pair.split(",") if p.strip()]
    for pair in pairs:
        if pair not in PAIRS:
            parser.error(f"unknown pairing {pair!r}; choose from {PAIRS}")
    cmds = commands(python_interpreter(args.python), args.node)
    failed = 0
    for pair in pairs:
        try:
            facts = run_pair(pair, cmds)
            print(f"ok   {pair}: {'; '.join(facts)}")
        except (FailureError, subprocess.TimeoutExpired, json.JSONDecodeError) as error:
            failed += 1
            print(f"FAIL {pair}: {error}")
    print(f"{len(pairs) - failed} of {len(pairs)} pairings give one trace")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
