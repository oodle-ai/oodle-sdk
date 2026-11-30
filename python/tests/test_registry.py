# SPDX-License-Identifier: Apache-2.0
"""The server registry reads names at call time without a copy per message."""

from __future__ import annotations

from types import SimpleNamespace
from typing import Any

from oodle_sdk.mcp._hooks.mcp_v1 import registry_for
from oodle_sdk.mcp.core import ServerRegistry, _Either


def test_a_keys_view_is_used_as_it_is() -> None:
    tools: dict[str, object] = {"add": object()}
    registry = ServerRegistry(tools=tools.keys)
    known = registry.known_tools()
    assert known is not None and "add" in known and "mul" not in known
    # A tool registered after start is known without a new read.
    tools["mul"] = object()
    assert "mul" in known


def test_a_plain_iterable_is_read_once() -> None:
    registry = ServerRegistry(tools=["add", "add"], prompts=iter(["greet"]))
    assert registry.known_tools() == {"add"}
    assert registry.known_prompts() == {"greet"}
    # An iterator is spent after one read; the registry keeps what it read.
    assert registry.known_prompts() == {"greet"}


def test_either_answers_membership_in_one_of_two_containers() -> None:
    either = _Either({"add"}, frozenset({"report_bug"}))
    assert "add" in either
    assert "report_bug" in either
    assert "mul" not in either


class _DictManager:
    """A manager that keeps its items in a dict by name, as the library does."""

    def __init__(self, names: list[str]) -> None:
        self._tools: dict[str, Any] = {n: SimpleNamespace(name=n) for n in names}

    def list_tools(self) -> list[Any]:
        return list(self._tools.values())


class _ListManager:
    """A manager that only lists its items."""

    def __init__(self, names: list[str]) -> None:
        self._items = [SimpleNamespace(name=n) for n in names]

    def list_tools(self) -> list[Any]:
        return list(self._items)


def test_registry_for_reads_the_manager_dict_as_a_live_view() -> None:
    manager = _DictManager(["add"])
    server = SimpleNamespace(_tool_manager=manager, _prompt_manager=None)
    known = registry_for(server).known_tools()
    assert known is not None and "add" in known
    manager._tools["mul"] = SimpleNamespace(name="mul")
    assert "mul" in known


def test_registry_for_lists_a_manager_without_the_dict() -> None:
    server = SimpleNamespace(_tool_manager=_ListManager(["add"]), _prompt_manager=None)
    registry = registry_for(server)
    assert registry.known_tools() == {"add"}
    # No prompt manager: no prompt is known, and none passes the guard.
    assert registry.known_prompts() == set()
