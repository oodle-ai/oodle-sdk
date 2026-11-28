# SPDX-License-Identifier: Apache-2.0
"""Typed views of untyped JSON values.

A JSON-RPC message is ``Any`` all the way down. These helpers give each
read a type, so the type checkers can check the code that uses the value.
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from typing import Any, cast


def as_object(value: Any) -> dict[str, Any] | None:
    """The value as a JSON object (a copy), or None when it is not one."""
    if value is None:
        return None
    if type(value) is dict:
        # The common case, on every message: a copy without a Python loop.
        # The ABC check below costs more than the copy.
        return dict(cast("dict[str, Any]", value))
    if isinstance(value, Mapping):
        items = cast("Mapping[Any, Any]", value)
        return {str(k): v for k, v in items.items()}
    return None


def is_object(value: Any) -> bool:
    """True for a JSON object. The dict check first: the ABC check is slow."""
    return type(value) is dict or isinstance(value, Mapping)


def as_list(value: Any) -> list[Any] | None:
    """The value as a JSON array, or None when it is not one."""
    if isinstance(value, list):
        return list(cast("list[Any]", value))
    return None


def as_sequence(value: Any) -> list[Any] | None:
    """The value as a list, also from a tuple, or None."""
    if isinstance(value, (list, tuple)):
        return list(cast("Sequence[Any]", value))
    return None


def as_str(value: Any) -> str | None:
    return value if isinstance(value, str) else None
