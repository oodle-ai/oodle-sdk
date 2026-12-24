#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the cross-language pairings and check that each gives one trace.

Every pairing runs a client process against a server process, calls the
`add` tool with an intent, and exits. Over stdio the client spawns the
server; over streamable HTTP this script starts the server on a free local
port first. Both processes write their spans as JSON lines; this script
reads both files and checks the contract across the language border: one
trace id, the client span as the parent of the server span, and the
server attributes of the call.

Usage: run.py [--pair ts-py,py-php,...] [--transport stdio,http]
              [--python PATH] [--node PATH] [--java PATH] [--mvn PATH]
              [--php PATH] [--composer PATH]

The Python side runs in `.venv` next to this file (built with `uv` on the
first run: the package in `../../python`, `mcp` 1.x, the OpenTelemetry SDK).
The Node side needs `npm ci` in this directory and `npm run build` in
`../../typescript` first. The Java side is the Maven project in `java/`,
built on the first run of a Java pairing (the package in `../../java` is
installed in the local Maven repository first); it needs a JDK 17 or later.
The PHP side is the Composer project in `php/`, installed on the first run
of a PHP pairing (it links the package in `../../php`); over HTTP it runs
under the PHP built-in web server, one PHP process per request.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
LANGUAGES = ["py", "ts", "java", "php"]
PAIRS = [f"{client}-{server}" for client in LANGUAGES for server in LANGUAGES]
TRANSPORTS = ["stdio", "http"]
TIMEOUT_S = 120
SERVER_START_S = 30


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


def java_classpath(mvn: str) -> str:
    """The class path of the Java side; builds it when it is missing."""
    classpath = HERE / "java" / "target" / "classpath.txt"
    jar = HERE / "java" / "target" / "cross-language-java-0.0.0.jar"
    if not classpath.exists() or not jar.exists():
        subprocess.run(
            [mvn, "-q", "-B", "install", "-DskipTests"], cwd=ROOT / "java", check=True
        )
        subprocess.run(
            [
                mvn,
                "-q",
                "-B",
                "package",
                "dependency:build-classpath",
                f"-Dmdep.outputFile={classpath}",
            ],
            cwd=HERE / "java",
            check=True,
        )
    return f"{jar}{os.pathsep}{classpath.read_text(encoding='utf-8').strip()}"


def php_ready(php: str, composer: str) -> None:
    """Install the PHP side when it is missing."""
    if not (HERE / "php" / "vendor" / "autoload.php").exists():
        subprocess.run(
            [composer, "install", "-q", "--no-interaction"],
            cwd=HERE / "php",
            check=True,
        )


def commands(
    python: str, node: str, java: str, classpath: str | None, php: str
) -> dict[str, dict[str, list[str]]]:
    java_cmd = [java, "-cp", classpath or ""]
    return {
        "py": {
            "client": [python, str(HERE / "client.py")],
            "server": [python, str(HERE / "server.py")],
        },
        "ts": {
            "client": [node, str(HERE / "client.mjs")],
            "server": [node, str(HERE / "server.mjs")],
        },
        "java": {
            "client": [*java_cmd, "e2e.Client"],
            "server": [*java_cmd, "e2e.Server"],
        },
        "php": {
            "client": [php, str(HERE / "php" / "client.php")],
            "server": [php, str(HERE / "php" / "server.php")],
            # PHP serves HTTP through the built-in web server, which runs the
            # script once for each request.
            "http_server": [php, "-S", "127.0.0.1:{port}", str(HERE / "php" / "server.php")],
        },
    }


def java_binary() -> str:
    home = os.environ.get("JAVA_HOME")
    if home and (Path(home) / "bin" / "java").exists():
        return str(Path(home) / "bin" / "java")
    return shutil.which("java") or "java"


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


def check(
    client: list[dict], server: list[dict], result: dict, transport: str
) -> list[str]:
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
        "network.transport": "tcp" if transport == "http" else "pipe",
    }
    for key, value in expected.items():
        if attrs.get(key) != value:
            raise FailureError(
                f"server span {key}={attrs.get(key)!r}, expected {value!r}"
            )
    if transport == "http":
        check_http_facts(attrs, call["attributes"])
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


def check_http_facts(server_attrs: dict, client_attrs: dict) -> None:
    """The HTTP facts: the session on the server, the address on the client."""
    if not server_attrs.get("mcp.session.id"):
        raise FailureError("server span has no mcp.session.id on a stateful session")
    if server_attrs.get("client.address") != "127.0.0.1":
        raise FailureError(
            f"server span client.address={server_attrs.get('client.address')!r}"
        )
    if client_attrs.get("server.address") != "127.0.0.1":
        raise FailureError(
            f"client span server.address={client_attrs.get('server.address')!r}"
        )
    if not isinstance(client_attrs.get("server.port"), int):
        raise FailureError("client span has no server.port")


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_for_port(port: int, server: subprocess.Popen) -> None:
    deadline = time.monotonic() + SERVER_START_S
    while time.monotonic() < deadline:
        if server.poll() is not None:
            _, err = server.communicate(timeout=5)
            raise FailureError(
                f"server exited {server.returncode} before it listened\n{err[-2000:]}"
            )
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                return
        except OSError:
            time.sleep(0.05)
    raise FailureError(f"server did not listen on {port} within {SERVER_START_S} s")


def run_client(argv: list[str], env: dict[str, str]) -> dict:
    proc = subprocess.run(
        argv, check=False, env=env, capture_output=True, text=True, timeout=TIMEOUT_S
    )
    if proc.returncode != 0:
        raise FailureError(f"client exited {proc.returncode}\n{proc.stderr[-2000:]}")
    lines = [line for line in proc.stdout.splitlines() if line.strip()]
    if not lines:
        raise FailureError(f"the client printed no result\n{proc.stderr[-2000:]}")
    return json.loads(lines[-1])


def run_pair(pair: str, transport: str, cmds: dict) -> list[str]:
    client_lang, server_lang = pair.split("-")
    with tempfile.TemporaryDirectory(prefix="oodle-e2e-") as tmp:
        client_spans = Path(tmp) / "client.jsonl"
        server_spans = Path(tmp) / "server.jsonl"
        env = {
            **os.environ,
            "E2E_SPANS": str(client_spans),
            "E2E_SERVER_SPANS": str(server_spans),
        }
        if transport == "stdio":
            argv = cmds[client_lang]["client"] + cmds[server_lang]["server"]
            result = run_client(argv, env)
        else:
            port = free_port()
            http_server = cmds[server_lang].get("http_server")
            server_argv = (
                [arg.replace("{port}", str(port)) for arg in http_server]
                if http_server
                else cmds[server_lang]["server"] + ["--http", str(port)]
            )
            server = subprocess.Popen(
                server_argv,
                env={
                    **env,
                    "E2E_SPANS": str(server_spans),
                    "E2E_SESSION_KEY": Path(tmp).name,
                },
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
            )
            try:
                wait_for_port(port, server)
                url = f"http://127.0.0.1:{port}/mcp"
                result = run_client(cmds[client_lang]["client"] + ["--url", url], env)
            finally:
                server.terminate()
                try:
                    server.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    server.kill()
                    server.wait()
        return check(
            read_spans(client_spans), read_spans(server_spans), result, transport
        )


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
    parser.add_argument(
        "--transport",
        default=",".join(TRANSPORTS),
        help="comma-separated transports: stdio, http (streamable HTTP)",
    )
    parser.add_argument("--node", default=shutil.which("node") or "node")
    parser.add_argument("--java", default=java_binary())
    parser.add_argument("--mvn", default=shutil.which("mvn") or "mvn")
    parser.add_argument("--php", default=shutil.which("php") or "php")
    parser.add_argument("--composer", default=shutil.which("composer") or "composer")
    args = parser.parse_args()
    pairs = [p.strip() for p in args.pair.split(",") if p.strip()]
    for pair in pairs:
        if pair not in PAIRS:
            parser.error(f"unknown pairing {pair!r}; choose from {PAIRS}")
    transports = [t.strip() for t in args.transport.split(",") if t.strip()]
    for transport in transports:
        if transport not in TRANSPORTS:
            parser.error(f"unknown transport {transport!r}; choose from {TRANSPORTS}")
    langs = {lang for pair in pairs for lang in pair.split("-")}
    python = python_interpreter(args.python) if "py" in langs else ""
    classpath = java_classpath(args.mvn) if "java" in langs else None
    if "php" in langs:
        php_ready(args.php, args.composer)
    cmds = commands(python, args.node, args.java, classpath, args.php)
    runs = [(pair, transport) for transport in transports for pair in pairs]
    failed = 0
    for pair, transport in runs:
        label = f"{pair} over {transport}"
        try:
            facts = run_pair(pair, transport, cmds)
            print(f"ok   {label}: {'; '.join(facts)}")
        except (FailureError, subprocess.TimeoutExpired, json.JSONDecodeError) as error:
            failed += 1
            print(f"FAIL {label}: {error}")
    print(f"{len(runs) - failed} of {len(runs)} runs give one trace")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
