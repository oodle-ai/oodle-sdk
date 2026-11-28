# SPDX-License-Identifier: Apache-2.0
"""The intent argument: into the tool schemas, out of the call arguments.

The contract is ``spec/mcp/intent.md``.
"""

from __future__ import annotations

import json
from collections.abc import Iterable
from typing import Any

from oodle_sdk._core.content import dumps
from oodle_sdk._core.jsonvalue import as_object, as_str
from oodle_sdk.mcp.config import IntentConfig


class Intent:
    def __init__(self, config: IntentConfig, always_excluded: Iterable[str]) -> None:
        self._config = config
        self._excluded = frozenset(config.exclude_tools) | frozenset(always_excluded)

    @property
    def enabled(self) -> bool:
        return self._config.enabled

    def applies_to(self, tool_name: str | None) -> bool:
        return (
            self._config.enabled
            and tool_name is not None
            and tool_name not in self._excluded
        )

    def add_to_listing(self, tools: list[Any]) -> list[Any]:
        """Add the optional property to each tool schema in a tools/list result."""
        if not self._config.enabled:
            return tools
        out: list[Any] = []
        for tool in tools:
            obj = as_object(tool)
            if obj is None or not self.applies_to(as_str(obj.get("name"))):
                out.append(tool)
                continue
            schema = as_object(obj.get("inputSchema")) or {"type": "object"}
            properties = as_object(schema.get("properties")) or {}
            if self._config.property in properties:
                out.append(tool)
                continue
            # Last, so the model reads the tool's own arguments first.
            properties[self._config.property] = {
                "type": "string",
                "description": self._config.description,
            }
            schema["properties"] = properties
            out.append({**obj, "inputSchema": schema})
        return out

    def take(self, tool_name: str | None, arguments: dict[str, Any]) -> str | None:
        """Remove the intent from the arguments, in place, and give it."""
        if not self.applies_to(tool_name):
            return None
        prop = self._config.property
        if prop in arguments:
            value = arguments.pop(prop)
            # A non-string intent must not fail the call; keep what the
            # agent sent, as text.
            return as_str(value) if isinstance(value, str) else dumps(value)
        return self._from_json_arguments(arguments)

    def _from_json_arguments(self, arguments: dict[str, Any]) -> str | None:
        prop = self._config.property
        marker = f'"{prop}"'
        for name in self._config.recover_from_json_args:
            value = as_str(arguments.get(name))
            if value is None or marker not in value:
                continue
            try:
                parsed = as_object(json.loads(value))
            except ValueError:
                continue
            if parsed is None:
                continue
            intent = as_str(parsed.get(prop))
            if intent is not None:
                del parsed[prop]
                arguments[name] = dumps(parsed)
                return intent
        return None
