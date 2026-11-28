# SPDX-License-Identifier: Apache-2.0
"""MCP observability: traces, metrics, agent intent and agent feedback.

``instrument(server)`` traces one server, ``instrument_client(session)`` one
client, and ``McpInstrumentor`` every server and client of the process. The
pure core (``ServerCore``, ``ClientCore``) is what the library hooks feed.
"""

from oodle_sdk.mcp.config import FeedbackConfig, IntentConfig, McpConfig
from oodle_sdk.mcp.core import (
    ClientCore,
    InboundMessage,
    OutboundMessage,
    ServerCore,
    ServerRegistry,
    ToolRun,
)
from oodle_sdk.mcp.feedback import FeedbackReport
from oodle_sdk.mcp.instrumentor import (
    McpInstrumentor,
    instrument,
    instrument_client,
    uninstrument,
)
from oodle_sdk.mcp.message import HttpInfo, ProviderRequest, SessionState, TransportInfo

__all__ = [
    "ClientCore",
    "FeedbackConfig",
    "FeedbackReport",
    "HttpInfo",
    "InboundMessage",
    "IntentConfig",
    "McpConfig",
    "McpInstrumentor",
    "OutboundMessage",
    "ProviderRequest",
    "ServerCore",
    "ServerRegistry",
    "SessionState",
    "ToolRun",
    "TransportInfo",
    "instrument",
    "instrument_client",
    "uninstrument",
]
