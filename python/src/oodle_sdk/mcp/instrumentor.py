# SPDX-License-Identifier: Apache-2.0
"""Attach the MCP module to a library: by hand or through ``opentelemetry-instrument``.

Two ways in:

* ``instrument(server, ...)`` and ``instrument_client(session, ...)`` for one
  server or one client session. Other servers in the process stay as they
  are.
* ``McpInstrumentor().instrument(...)``, or the ``oodle_mcp`` entry point
  that ``opentelemetry-instrument`` loads, for every server and client the
  process creates from then on.

Both ways patch the same library seams once; a second call is a no-op.
"""

from __future__ import annotations

import importlib.metadata
import logging
from collections.abc import Collection
from typing import Any

from opentelemetry.instrumentation.instrumentor import (  # type: ignore[attr-defined]
    BaseInstrumentor,
)
from opentelemetry.metrics import MeterProvider
from opentelemetry.trace import TracerProvider

from oodle_sdk.mcp._hooks.common import Hooks, TransportHint, transport_from_hint
from oodle_sdk.mcp.config import McpConfig
from oodle_sdk.mcp.core import ClientCore, ServerCore, ServerRegistry

logger = logging.getLogger("oodle_sdk.mcp")

# The lowest 1.x release that imports on the pydantic releases of today;
# older releases fail on an import pydantic removed. The matrix in CI runs
# this release, the last 1.x and the current 2.x.
LOWEST_MCP: str = "1.21.1"

_hooks: Hooks | None = None
_adapter: Any = None


def _mcp_major() -> int | None:
    try:
        version = importlib.metadata.version("mcp")
    except importlib.metadata.PackageNotFoundError:
        return None
    return int(version.split(".", 1)[0])


def _load_adapter() -> Any:
    """The adapter for the installed library generation.

    Imported here, not at module load: the adapters import the library, and
    this module must import without it.
    """
    major = _mcp_major()
    if major is None:
        raise RuntimeError("oodle_sdk.mcp: the mcp package is not installed")
    name = "mcp_v2" if major >= 2 else "mcp_v1"
    return importlib.import_module(f"oodle_sdk.mcp._hooks.{name}")


def _warn_about_other_instrumentations() -> None:
    """Another MCP instrumentation would give two spans per request."""
    try:
        importlib.metadata.version("opentelemetry-instrumentation-mcp")
    except importlib.metadata.PackageNotFoundError:
        return
    logger.warning(
        "opentelemetry-instrumentation-mcp is installed next to oodle_sdk.mcp; "
        "each request will get two spans. Remove one of them."
    )


def _ensure_hooks(
    *,
    tracer_provider: TracerProvider | None,
    meter_provider: MeterProvider | None,
    config: McpConfig | None,
    auto: bool,
) -> Hooks:
    """Install the library patches once and return the shared registry."""
    global _hooks, _adapter  # noqa: PLW0603
    if _hooks is None:
        _hooks = Hooks(
            tracer_provider=tracer_provider,
            meter_provider=meter_provider,
            config=config,
            auto=auto,
        )
        _adapter = _load_adapter()
        _adapter.install(_hooks)
        _warn_about_other_instrumentations()
    elif auto and not _hooks.auto:
        _hooks.auto = True
        if config is not None:
            _hooks.config = config
    return _hooks


def _teardown() -> None:
    global _hooks, _adapter  # noqa: PLW0603
    if _adapter is not None:
        _adapter.uninstall()
    _hooks = None
    _adapter = None


def instrument(
    server: Any,
    config: McpConfig | None = None,
    *,
    tracer_provider: TracerProvider | None = None,
    meter_provider: MeterProvider | None = None,
    **options: Any,
) -> ServerCore:
    """Trace one server: ``mcp`` ``Server``, ``FastMCP``, ``MCPServer`` or ``fastmcp``.

    ``options`` are the fields of ``McpConfig`` (``intent=False``,
    ``feedback=FeedbackConfig(team=...)``, ``attributes_provider=...``).
    Returns the core, whose ``tool_span`` is the ``execute_tool`` helper.
    """
    if options:
        config = McpConfig(**{**(config.__dict__ if config else {}), **options})
    hooks = _ensure_hooks(
        tracer_provider=tracer_provider,
        meter_provider=meter_provider,
        config=config,
        auto=False,
    )
    adapter = _adapter
    target = adapter.lowlevel_server(server)
    existing = hooks.server_core(target) if hooks.is_server_registered(target) else None
    if existing is not None:
        return existing
    core = hooks.register_server(
        target,
        config,
        adapter.registry_for(server),
        tracer_provider=tracer_provider,
        meter_provider=meter_provider,
    )
    if hasattr(adapter, "install_middleware"):
        adapter.install_middleware(target)
    if hasattr(adapter, "quiet_fastmcp"):
        adapter.quiet_fastmcp()
    return core


def instrument_client(
    session: Any,
    config: McpConfig | None = None,
    *,
    server_url: str | None = None,
    tracer_provider: TracerProvider | None = None,
    meter_provider: MeterProvider | None = None,
    **options: Any,
) -> ClientCore:
    """Trace one ``ClientSession``.

    ``server_url`` names the server for ``server.address`` and ``server.port``
    when the session was built without the SDK seeing the transport.
    """
    if options:
        config = McpConfig(**{**(config.__dict__ if config else {}), **options})
    hooks = _ensure_hooks(
        tracer_provider=tracer_provider,
        meter_provider=meter_provider,
        config=config,
        auto=False,
    )
    # mcp 2.x sends through a dispatcher object; 1.x through the session.
    key = getattr(session, "_dispatcher", None) or session
    core = hooks.register_client(
        key, config, tracer_provider=tracer_provider, meter_provider=meter_provider
    )
    if server_url is not None:
        hooks.set_client_transport(
            key, transport_from_hint(TransportHint("streamable_http", server_url))
        )
    else:
        hooks.client_transport(key)
    return core


def uninstrument() -> None:
    """Remove every patch. Servers keep working without spans."""
    instrumentor = McpInstrumentor()
    if instrumentor.is_instrumented_by_opentelemetry:
        # The base class keeps its own flag; go through it so that a later
        # instrument() is not refused as a repeat.
        instrumentor.uninstrument()
    else:
        _teardown()


class McpInstrumentor(BaseInstrumentor):  # type: ignore[misc]
    """The ``BaseInstrumentor`` that ``opentelemetry-instrument`` loads.

    Keyword arguments of ``instrument()``: ``tracer_provider``,
    ``meter_provider`` and ``config`` (an ``McpConfig``).
    """

    def instrumentation_dependencies(self) -> Collection[str]:
        return (f"mcp >= {LOWEST_MCP}",)

    def _instrument(self, **kwargs: Any) -> None:
        _ensure_hooks(
            tracer_provider=kwargs.get("tracer_provider"),
            meter_provider=kwargs.get("meter_provider"),
            config=kwargs.get("config"),
            auto=True,
        )

    def _uninstrument(self, **kwargs: Any) -> None:
        _teardown()


__all__ = [
    "LOWEST_MCP",
    "McpInstrumentor",
    "ServerRegistry",
    "instrument",
    "instrument_client",
    "uninstrument",
]
