# SPDX-License-Identifier: Apache-2.0
"""Redaction, serialization and limits for captured content.

Content capture is on by default, so every captured value passes here
before it reaches a span. The rules are in ``spec/mcp/attributes.md``,
section 6. Both languages serialize the same way, so one fixture value
has one length in both.
"""

from __future__ import annotations

import json
import re
from collections.abc import Iterable
from typing import Any, Final

from oodle_sdk._core.jsonvalue import as_list, as_object, as_str

DEFAULT_MAX_CONTENT_CHARS: Final = 4000
STATUS_DESCRIPTION_CHARS: Final = 500
REDACTED: Final = "[REDACTED]"

# Normalized key suffixes that name a credential. A key matches when its
# normalized form equals or ends with one of them.
CREDENTIAL_KEY_SUFFIXES: Final = (
    "password",
    "passwd",
    "pwd",
    "secret",
    "token",
    "apikey",
    "accesskey",
    "secretkey",
    "privatekey",
    "authorization",
    "cookie",
    "credential",
    "credentials",
    "bearer",
)
_CREDENTIAL_VALUE = re.compile(r"^(Bearer|Basic) \S+")
_KEY_NOISE = re.compile(r"[-_ ]")
_BINARY_ITEM_TYPES: Final = frozenset({"image", "audio"})


def normalize_key(key: str) -> str:
    """Lowercase a key and remove the separators, so `api_key` and `apiKey` meet."""
    return _KEY_NOISE.sub("", key.lower())


class Redactor:
    """Redacts credential-like keys and values and binary content."""

    def __init__(
        self, extra_keys: Iterable[str] = (), keep_keys: Iterable[str] = ()
    ) -> None:
        self._suffixes: tuple[str, ...] = CREDENTIAL_KEY_SUFFIXES + tuple(
            normalize_key(k) for k in extra_keys
        )
        # The ends-with rule on "token" also hits pagination keys that a
        # person needs to debug a call. A kept key wins over the list.
        self._keep = frozenset(normalize_key(k) for k in keep_keys)

    def is_credential_key(self, key: str) -> bool:
        norm = normalize_key(key)
        if norm in self._keep:
            return False
        return any(norm == s or norm.endswith(s) for s in self._suffixes)

    def redact(self, value: Any) -> Any:
        """Give a copy of the value with secrets and binary data replaced."""
        obj = as_object(value)
        if obj is not None:
            out: dict[str, Any] = {}
            for key, item in obj.items():
                out[key] = (
                    REDACTED if self.is_credential_key(key) else self.redact(item)
                )
            self._omit_binary(obj, out)
            return out
        items = as_list(value)
        if items is not None:
            return [self.redact(item) for item in items]
        if isinstance(value, str) and _CREDENTIAL_VALUE.match(value):
            return REDACTED
        return value

    @staticmethod
    def _omit_binary(original: dict[str, Any], out: dict[str, Any]) -> None:
        # Encoded binary data is large and tells a reader nothing. The type
        # and the MIME type stay, so the trace still shows what was sent.
        data = as_str(original.get("data"))
        if original.get("type") in _BINARY_ITEM_TYPES and data is not None:
            out["data"] = f"[{len(data)} chars omitted]"
        blob = as_str(original.get("blob"))
        if blob is not None:
            out["blob"] = f"[{len(blob)} chars omitted]"


def dumps(value: Any) -> str:
    """Serialize compactly, the way both languages do."""
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False, default=str)


def byte_size(message: Any) -> int:
    """The size of a message in bytes: compact JSON, encoded as UTF-8.

    Measured on the whole message before any redaction or cut, so the
    value is the same in both languages and does not depend on the
    content limit.
    """
    text = dumps(message)
    # Most messages are ASCII; then the byte count is the length, and the
    # encode step is one more copy of the message for nothing.
    return len(text) if text.isascii() else len(text.encode("utf-8"))


def cut(text: str, limit: int) -> str:
    """Cut a string to the limit and mark the cut with the original length."""
    if len(text) <= limit:
        return text
    return text[:limit] + f"... [cut from {len(text)} chars]"


def content_attribute(value: Any, redactor: Redactor, limit: int) -> str:
    """Redact, serialize and cut one content value for a span attribute."""
    return cut(dumps(redactor.redact(value)), limit)


def first_text(content: Any) -> str:
    """The text of the first text item in a tools/call content list, or empty."""
    items = as_list(content)
    if items is None:
        return ""
    for item in items:
        obj = as_object(item)
        if obj is not None and obj.get("type") == "text":
            return as_str(obj.get("text")) or ""
    return ""
