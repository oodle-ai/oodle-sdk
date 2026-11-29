# SPDX-License-Identifier: Apache-2.0
"""The server registry reads names at call time without a copy per message."""

from __future__ import annotations

from oodle_sdk.mcp.core import ServerRegistry, _Either


def test_a_keys_view_is_used_as_it_is() -> None:
    tools: dict[str, object] = {"add": object()}
    registry = ServerRegistry(tools=tools.keys)
    known = registry.known_tools()
    assert known is not None and "add" in known and "mul" not in known
    # A tool registered after start is known without a new read.
    tools["mul"] = object()
    assert "mul" in known


def test_a_plain_iterable_becomes_a_set() -> None:
    registry = ServerRegistry(tools=["add", "add"], prompts=iter(["greet"]))
    assert registry.known_tools() == {"add"}
    assert registry.known_prompts() == {"greet"}


def test_either_answers_membership_in_one_of_two_containers() -> None:
    either = _Either({"add"}, frozenset({"report_bug"}))
    assert "add" in either
    assert "report_bug" in either
    assert "mul" not in either
