#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# ///
# SPDX-License-Identifier: Apache-2.0
"""Refuse text that belongs to the company's internal systems.

This repository is public. A reference to an internal service, a local
tool, or a vendor attribute name that the SDK does not record must not
reach it. The script scans every tracked text file and, with ``--commits``,
the messages of a commit range. CI runs both on each pull request.

The patterns are built from parts so that this file does not match itself.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# (name, pattern). Each pattern is assembled from parts.
PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("internal host name", re.compile("gr" + "oot", re.IGNORECASE)),
    ("local tool link", re.compile(r"127\.0\.0\.1:" + "3850")),
    ("local tool link", re.compile(r"\bsession/" + r"os-[0-9a-f]")),
    ("local tool session id", re.compile(r"\bbks-" + r"[0-9a-f]{8}-")),
    ("local tool name", re.compile("open" + "session", re.IGNORECASE)),
    ("local tool name", re.compile("mah" + "ega", re.IGNORECASE)),
    # A vendor attribute name: the company prefix followed by a name. The
    # domain `oodle.ai`, the package names (`oodle_sdk`, `oodle-sdk`) and the
    # Java packages under `ai.oodle` do not match.
    ("vendor attribute name", re.compile(r"(?<!\bai\.)\boodle\.(?!ai\b)[a-z_]", re.IGNORECASE)),
    ("internal host file", re.compile("mcp_" + "fastmcp\\.py")),
    ("internal host symbol", re.compile("_pop_" + "nested_intent")),
    ("internal host symbol", re.compile("Oodle" + "ContextMiddleware")),
    ("internal host symbol", re.compile("Report" + "BugTool")),
    ("internal repository path", re.compile(r"\bsrc/" + r"py/")),
    ("internal region", re.compile(r"\b(us|ap|eu)" + r"1\b")),
    ("internal automation", re.compile(r"\bbug-report " + "swe" + "ep", re.IGNORECASE)),
]

COMMIT_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    *PATTERNS,
    ("session trailer", re.compile(r"^Sess" + "ion:", re.MULTILINE)),
]

# Files that hold binary data, or lock files that only name packages.
SKIP_SUFFIXES = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".lock", ".whl"}


def tracked_files() -> list[Path]:
    out = subprocess.run(
        ["git", "ls-files", "-z"], cwd=ROOT, check=True, capture_output=True
    ).stdout
    return [ROOT / p for p in out.decode().split("\0") if p]


def scan_files() -> list[str]:
    problems: list[str] = []
    for path in tracked_files():
        if path.suffix in SKIP_SUFFIXES or not path.is_file():
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        for number, line in enumerate(text.splitlines(), 1):
            for name, pattern in PATTERNS:
                if pattern.search(line):
                    rel = path.relative_to(ROOT)
                    problems.append(f"{rel}:{number}: {name}: {line.strip()[:120]}")
    return problems


def scan_commits(revision_range: str) -> list[str]:
    log = subprocess.run(
        ["git", "log", "--format=%H%x00%B%x01", revision_range],
        cwd=ROOT,
        check=True,
        capture_output=True,
    ).stdout.decode()
    problems: list[str] = []
    for entry in log.split("\x01"):
        if "\x00" not in entry:
            continue
        sha, body = entry.strip().split("\x00", 1)
        for name, pattern in COMMIT_PATTERNS:
            if pattern.search(body):
                problems.append(f"commit {sha[:9]}: {name}")
    return problems


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--commits", metavar="RANGE", help="also check the messages of this range"
    )
    args = parser.parse_args()
    problems = scan_files()
    if args.commits:
        problems.extend(scan_commits(args.commits))
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        print(f"{len(problems)} problem(s)", file=sys.stderr)
        sys.exit(1)
    print("ok: no internal reference in the tracked files" + (" or the commits" if args.commits else ""))


if __name__ == "__main__":
    main()
