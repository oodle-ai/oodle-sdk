# SPDX-License-Identifier: Apache-2.0
"""Transport facts, session state and the view a provider gets of a message.

The library hooks build these from the MCP library they wrap; the core
reads them and never touches the library. That split keeps the core pure,
so the golden fixtures can drive it without a live library.
"""

from __future__ import annotations

import re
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
    # Server side: the address of the connection peer, when the transport
    # gives it. It is the client only when no proxy sits in between.
    peer_address: str | None = None

    def header(self, name: str) -> str | None:
        name = name.lower()
        for key, value in self.headers.items():
            if key.lower() == name:
                return value
        return None

    def client_address(self) -> str | None:
        """The client behind any proxy: XFF, then Forwarded, then the peer."""
        forwarded_for = self.header("x-forwarded-for")
        if forwarded_for:
            first = forwarded_for.split(",", 1)[0].strip()
            if first:
                return first
        forwarded = self.header("forwarded")
        if forwarded:
            address = _forwarded_for(forwarded)
            if address:
                return address
        return self.peer_address or None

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
    # True when the server handles every message of the session in one task
    # that the first request started (a stateful streamable HTTP session, an
    # SSE session). The ambient context of that task belongs to the first
    # request, so the core must not read it. The adapter knows this when it
    # builds the session; the core cannot see it from a message alone.
    session_task: bool = False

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


_FORWARDED_FOR = re.compile(r"(?:^|[;,]\s*)for=(\"?)([^;,\"]+)\1", re.IGNORECASE)


def _forwarded_for(value: str) -> str | None:
    """The first `for=` node of a Forwarded header, without its port."""
    match = _FORWARDED_FOR.search(value)
    if match is None:
        return None
    node = match.group(2).strip()
    if node.startswith("["):
        # An IPv6 node is bracketed; the port follows the closing bracket.
        end = node.find("]")
        return node[1:end] if end > 0 else None
    host, _, _port = node.rpartition(":")
    return host or node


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
