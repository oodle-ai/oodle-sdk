# SPDX-License-Identifier: Apache-2.0
"""Transport facts, session state and the view a provider gets of a message.

The library hooks build these from the MCP library they wrap; the core
reads them and never touches the library. That split keeps the core pure,
so the golden fixtures can drive it without a live library.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlsplit

from oodle_sdk._core import semconv
from oodle_sdk._core.jsonvalue import as_object


@dataclass
class SessionState:
    """What one MCP session remembers between messages.

    A client on a protocol revision before 2026-07-28 names itself only in
    ``initialize``. The session keeps that name, so every later span on
    stdio and on a stateful HTTP session still names the client.
    """

    session_id: str | None = None
    protocol_version: str | None = None
    client_name: str | None = None
    client_version: str | None = None
    # The client side remembers the listings, so the cardinality guard knows
    # which tool and prompt names the server has.
    known_tools: set[str] | None = None
    known_prompts: set[str] | None = None


@dataclass(frozen=True)
class HttpInfo:
    """The HTTP request (server side) or the server URL (client side)."""

    headers: Mapping[str, str] = field(default_factory=dict[str, str])
    http_version: str | None = None
    url: str | None = None

    def header(self, name: str) -> str | None:
        name = name.lower()
        for key, value in self.headers.items():
            if key.lower() == name:
                return value
        return None

    def server_address(self) -> tuple[str | None, int | None]:
        if not self.url:
            return None, None
        parts = urlsplit(self.url)
        port = parts.port
        if port is None and parts.scheme in ("http", "https"):
            port = 443 if parts.scheme == "https" else 80
        return parts.hostname, port


@dataclass(frozen=True)
class TransportInfo:
    """The transport one message arrived on, or goes out on."""

    kind: str  # "stdio" or "streamable_http"
    http: HttpInfo | None = None
    session: SessionState = field(default_factory=SessionState)

    @property
    def is_http(self) -> bool:
        return self.kind != "stdio"

    @property
    def network_transport(self) -> str:
        return semconv.TRANSPORT_TCP if self.is_http else semconv.TRANSPORT_PIPE


@dataclass(frozen=True)
class ProviderRequest:
    """What ``attributes_provider`` sees for one message.

    ``params`` has the intent value already removed. ``headers`` is empty
    on stdio and on the client side.
    """

    method: str
    params: Mapping[str, Any]
    meta: Mapping[str, Any]
    tool_name: str | None = None
    prompt_name: str | None = None
    client_name: str | None = None
    client_version: str | None = None
    session_id: str | None = None
    headers: Mapping[str, str] = field(default_factory=dict[str, str])


def params_of(message: Mapping[str, Any]) -> dict[str, Any]:
    return as_object(message.get("params")) or {}


def meta_of(params: Mapping[str, Any]) -> dict[str, Any]:
    return as_object(params.get("_meta")) or {}


def is_notification(message: Mapping[str, Any]) -> bool:
    # JSON-RPC: a request without an id member is a notification. An id of
    # null is a request; the conventions only ask not to record that id.
    return "id" not in message


def request_id(message: Mapping[str, Any]) -> str | None:
    value = message.get("id")
    return None if value is None else str(value)
