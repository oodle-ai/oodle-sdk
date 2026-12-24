# SPDX-License-Identifier: Apache-2.0
"""The tools a server lists, their sizes and their definitions.

A client puts the listing in the context of its model in each session, so
the size of each tool is a cost in tokens also when no agent calls the tool.
The catalog keeps the sizes for the gauges of ``spec/mcp/attributes.md``
section 5; ``tool_definitions`` gives the value of ``gen_ai.tool.definitions``.
"""

from __future__ import annotations

import threading
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any, Final

from oodle_sdk._core import semconv
from oodle_sdk._core.content import byte_size, dumps
from oodle_sdk._core.jsonvalue import as_object, as_str

# How many tools a process keeps in its catalog. The names come from the
# server's own listing, so they are a known set; the limit stops a server
# that makes a new tool for each caller from making a series for each.
MAX_CATALOG_TOOLS: Final = 1000


@dataclass(frozen=True)
class ToolSizes:
    """The sizes of one tool in the listing, in bytes."""

    definition: int
    description: int
    input_schema: int


def tool_sizes(tool: Mapping[str, Any]) -> ToolSizes:
    """Measure one tool object of a ``tools/list`` result."""
    description = as_str(tool.get("description"))
    schema = tool.get("inputSchema")
    return ToolSizes(
        definition=byte_size(tool if isinstance(tool, dict) else dict(tool)),
        description=len(description.encode("utf-8")) if description else 0,
        input_schema=byte_size(schema) if schema is not None else 0,
    )


def tool_definition(tool: Mapping[str, Any]) -> dict[str, Any]:
    """One MCP tool in the form of ``gen_ai.tool.definitions``.

    The conventions name the schema ``parameters`` and give each tool a
    ``type``; every other member of the MCP tool stays as it is.
    """
    out: dict[str, Any] = {"type": semconv.TOOL_TYPE_FUNCTION}
    for key, value in tool.items():
        if key == "inputSchema":
            out["parameters"] = value
        elif key != "type":
            out[key] = value
    return out


def tool_definitions(tools: Iterable[Any]) -> str:
    """The value of ``gen_ai.tool.definitions``: a JSON array of the tools."""
    items: list[dict[str, Any]] = []
    for tool in tools:
        obj = as_object(tool)
        if obj is not None:
            items.append(tool_definition(obj))
    return dumps(items)


class ToolCatalog:
    """The tools of the server's listings in this process, with their sizes.

    Each listing updates the tools it names. A tool that a later listing
    leaves out stays: a server can list other tools to other callers, and
    every tool that one caller sees is part of the server.
    """

    __slots__ = ("__weakref__", "_limit", "_lock", "_tools")

    def __init__(self, limit: int = MAX_CATALOG_TOOLS) -> None:
        self._limit = limit
        self._lock = threading.Lock()
        self._tools: dict[str, ToolSizes] = {}

    def update(self, tools: Iterable[Any]) -> None:
        measured: list[tuple[str, ToolSizes]] = []
        for tool in tools:
            obj = as_object(tool)
            name = as_str(obj.get("name")) if obj is not None else None
            if obj is not None and name is not None:
                measured.append((name, tool_sizes(obj)))
        with self._lock:
            for name, sizes in measured:
                if name in self._tools or len(self._tools) < self._limit:
                    self._tools[name] = sizes

    def snapshot(self) -> dict[str, ToolSizes]:
        with self._lock:
            return dict(self._tools)
