# SPDX-License-Identifier: Apache-2.0
"""Attribute, metric and event names that the MCP module records.

A name comes from the OpenTelemetry semantic conventions when one
exists. A name in the PROPOSED set has no convention yet; the draft
proposal is in ``spec/upstream/semconv-proposal.md``. Every proposed
name lives in this module and nowhere else, so a rename upstream is one
change. The contract is ``spec/mcp/attributes.md``.
"""

from __future__ import annotations

from typing import Final

# --- semconv: general ------------------------------------------------------
ERROR_TYPE: Final = "error.type"
CLIENT_ADDRESS: Final = "client.address"
SERVER_ADDRESS: Final = "server.address"
SERVER_PORT: Final = "server.port"
USER_AGENT_ORIGINAL: Final = "user_agent.original"
SERVICE_INSTANCE_ID: Final = "service.instance.id"
K8S_POD_NAME: Final = "k8s.pod.name"
K8S_CONTAINER_NAME: Final = "k8s.container.name"
NETWORK_TRANSPORT: Final = "network.transport"
NETWORK_PROTOCOL_NAME: Final = "network.protocol.name"
NETWORK_PROTOCOL_VERSION: Final = "network.protocol.version"
RPC_STATUS_CODE: Final = "rpc.status_code"
JSONRPC_REQUEST_ID: Final = "jsonrpc.request.id"

# --- semconv: gen_ai -------------------------------------------------------
GEN_AI_OPERATION_NAME: Final = "gen_ai.operation.name"
GEN_AI_TOOL_NAME: Final = "gen_ai.tool.name"
GEN_AI_PROMPT_NAME: Final = "gen_ai.prompt.name"
GEN_AI_TOOL_CALL_ARGUMENTS: Final = "gen_ai.tool.call.arguments"
GEN_AI_TOOL_CALL_RESULT: Final = "gen_ai.tool.call.result"
GEN_AI_PROMPT_VARIABLES: Final = "gen_ai.prompt.variables"
GEN_AI_TOOL_DEFINITIONS: Final = "gen_ai.tool.definitions"
TOOL_TYPE_FUNCTION: Final = "function"
OPERATION_EXECUTE_TOOL: Final = "execute_tool"

# --- semconv: mcp ----------------------------------------------------------
MCP_METHOD_NAME: Final = "mcp.method.name"
MCP_PROTOCOL_VERSION: Final = "mcp.protocol.version"
MCP_SESSION_ID: Final = "mcp.session.id"
MCP_RESOURCE_URI: Final = "mcp.resource.uri"

METRIC_SERVER_OPERATION_DURATION: Final = "mcp.server.operation.duration"
METRIC_CLIENT_OPERATION_DURATION: Final = "mcp.client.operation.duration"
METRIC_SERVER_SESSION_DURATION: Final = "mcp.server.session.duration"
METRIC_CLIENT_SESSION_DURATION: Final = "mcp.client.session.duration"

# The advisory bucket boundaries of the conventions, in seconds.
DURATION_BUCKETS: Final = (
    0.01,
    0.025,
    0.05,
    0.1,
    0.25,
    0.5,
    1.0,
    2.5,
    5.0,
    10.0,
    30.0,
    60.0,
    120.0,
    300.0,
)

# --- proposed (no convention yet) -----------------------------------------
GEN_AI_TOOL_CALL_INTENT: Final = "gen_ai.tool.call.intent"
GEN_AI_FEEDBACK_ID: Final = "gen_ai.feedback.id"
GEN_AI_FEEDBACK_TYPE: Final = "gen_ai.feedback.type"
GEN_AI_FEEDBACK_CATEGORY: Final = "gen_ai.feedback.category"
GEN_AI_FEEDBACK_SEVERITY: Final = "gen_ai.feedback.severity"
GEN_AI_FEEDBACK_SUMMARY: Final = "gen_ai.feedback.summary"
GEN_AI_FEEDBACK_ACTUAL: Final = "gen_ai.feedback.actual"
GEN_AI_FEEDBACK_EXPECTED: Final = "gen_ai.feedback.expected"
GEN_AI_FEEDBACK_WORKAROUND: Final = "gen_ai.feedback.workaround"
GEN_AI_FEEDBACK_PROPOSAL: Final = "gen_ai.feedback.proposal"
GEN_AI_FEEDBACK_MODEL: Final = "gen_ai.feedback.model"
GEN_AI_FEEDBACK_TOOL_NAME: Final = "gen_ai.feedback.tool.name"
GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS: Final = "gen_ai.feedback.tool.call.arguments"
EVENT_GEN_AI_FEEDBACK: Final = "gen_ai.feedback"
METRIC_GEN_AI_FEEDBACK_REPORTS: Final = "gen_ai.feedback.reports"
MCP_RESOURCE_CONTENTS: Final = "mcp.resource.contents"
MCP_CLIENT_NAME: Final = "mcp.client.name"
MCP_CLIENT_VERSION: Final = "mcp.client.version"
MCP_REQUEST_SIZE: Final = "mcp.request.size"
MCP_RESPONSE_SIZE: Final = "mcp.response.size"
METRIC_SERVER_REQUEST_SIZE: Final = "mcp.server.request.size"
METRIC_SERVER_RESPONSE_SIZE: Final = "mcp.server.response.size"
METRIC_CLIENT_REQUEST_SIZE: Final = "mcp.client.request.size"
METRIC_CLIENT_RESPONSE_SIZE: Final = "mcp.client.response.size"
METRIC_SERVER_TOOL_DEFINITION_SIZE: Final = "mcp.server.tool.definition.size"
METRIC_SERVER_TOOL_DESCRIPTION_SIZE: Final = "mcp.server.tool.description.size"
METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE: Final = "mcp.server.tool.input_schema.size"

# Advisory bucket boundaries of the size histograms, in bytes. A tool reply
# runs from a few hundred bytes to a megabyte; the duration buckets would
# put every reply in the last bucket.
SIZE_BUCKETS: Final = (
    100,
    250,
    500,
    1_000,
    2_500,
    5_000,
    10_000,
    25_000,
    50_000,
    100_000,
    250_000,
    500_000,
    1_000_000,
)

FEEDBACK_TYPE_BUG: Final = "bug"
FEEDBACK_TYPE_FEATURE_REQUEST: Final = "feature_request"

PROPOSED: Final = frozenset(
    {
        GEN_AI_TOOL_CALL_INTENT,
        GEN_AI_FEEDBACK_ID,
        GEN_AI_FEEDBACK_TYPE,
        GEN_AI_FEEDBACK_CATEGORY,
        GEN_AI_FEEDBACK_SEVERITY,
        GEN_AI_FEEDBACK_SUMMARY,
        GEN_AI_FEEDBACK_ACTUAL,
        GEN_AI_FEEDBACK_EXPECTED,
        GEN_AI_FEEDBACK_WORKAROUND,
        GEN_AI_FEEDBACK_PROPOSAL,
        GEN_AI_FEEDBACK_MODEL,
        GEN_AI_FEEDBACK_TOOL_NAME,
        GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS,
        EVENT_GEN_AI_FEEDBACK,
        METRIC_GEN_AI_FEEDBACK_REPORTS,
        MCP_RESOURCE_CONTENTS,
        MCP_CLIENT_NAME,
        MCP_CLIENT_VERSION,
        MCP_REQUEST_SIZE,
        MCP_RESPONSE_SIZE,
        METRIC_SERVER_REQUEST_SIZE,
        METRIC_SERVER_RESPONSE_SIZE,
        METRIC_CLIENT_REQUEST_SIZE,
        METRIC_CLIENT_RESPONSE_SIZE,
        METRIC_SERVER_TOOL_DEFINITION_SIZE,
        METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
        METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
    }
)
# The proposed names that are signals, not span attributes.
PROPOSED_SIGNALS: Final = frozenset(
    {
        EVENT_GEN_AI_FEEDBACK,
        METRIC_GEN_AI_FEEDBACK_REPORTS,
        METRIC_SERVER_REQUEST_SIZE,
        METRIC_SERVER_RESPONSE_SIZE,
        METRIC_CLIENT_REQUEST_SIZE,
        METRIC_CLIENT_RESPONSE_SIZE,
        METRIC_SERVER_TOOL_DEFINITION_SIZE,
        METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
        METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
    }
)

# Every span attribute the SDK itself sets. A domain attribute with one of
# these keys is ignored, because a host value there would break the
# queries that read the convention name.
SDK_SPAN_ATTRIBUTES: Final = frozenset(
    {
        ERROR_TYPE,
        CLIENT_ADDRESS,
        SERVER_ADDRESS,
        SERVER_PORT,
        USER_AGENT_ORIGINAL,
        NETWORK_TRANSPORT,
        NETWORK_PROTOCOL_NAME,
        NETWORK_PROTOCOL_VERSION,
        RPC_STATUS_CODE,
        JSONRPC_REQUEST_ID,
        GEN_AI_OPERATION_NAME,
        GEN_AI_TOOL_NAME,
        GEN_AI_PROMPT_NAME,
        GEN_AI_TOOL_CALL_ARGUMENTS,
        GEN_AI_TOOL_CALL_RESULT,
        GEN_AI_PROMPT_VARIABLES,
        GEN_AI_TOOL_DEFINITIONS,
        MCP_METHOD_NAME,
        MCP_PROTOCOL_VERSION,
        MCP_SESSION_ID,
        MCP_RESOURCE_URI,
    }
    | (PROPOSED - PROPOSED_SIGNALS)
)

# --- values ----------------------------------------------------------------

# The fallback the conventions define for error.type. The SDK uses the same
# token for every guarded metric attribute, so one query finds them all.
OTHER: Final = "_OTHER"
# The error.type of a tools/call reply with isError true. The conventions
# give no type of their own for it and ask for _OTHER.
TOOL_ERROR: Final = OTHER

# JSON-RPC codes that say the caller sent a request the server could not
# serve. They are not server failures and keep the span status UNSET.
NOT_SERVER_ERROR_CODES: Final = frozenset({-32700, -32600, -32601, -32602, -32002})

# The well-known values of mcp.method.name. Any other method is _OTHER in
# metrics, because a client can send any text there.
METHOD_INITIALIZE: Final = "initialize"
METHOD_TOOLS_LIST: Final = "tools/list"
METHOD_TOOLS_CALL: Final = "tools/call"
METHOD_PROMPTS_LIST: Final = "prompts/list"
METHOD_PROMPTS_GET: Final = "prompts/get"
METHOD_RESOURCES_READ: Final = "resources/read"
METHOD_CANCELLED: Final = "notifications/cancelled"
KNOWN_METHODS: Final = frozenset(
    {
        "completion/complete",
        "elicitation/create",
        "initialize",
        "logging/setLevel",
        "notifications/cancelled",
        "notifications/initialized",
        "notifications/message",
        "notifications/progress",
        "notifications/prompts/list_changed",
        "notifications/resources/list_changed",
        "notifications/resources/updated",
        "notifications/roots/list_changed",
        "notifications/tools/list_changed",
        "ping",
        "prompts/get",
        "prompts/list",
        "resources/list",
        "resources/read",
        "resources/subscribe",
        "resources/templates/list",
        "resources/unsubscribe",
        "roots/list",
        "sampling/createMessage",
        "tools/call",
        "tools/list",
    }
)
RESOURCE_URI_METHODS: Final = frozenset(
    {
        "resources/read",
        "resources/subscribe",
        "resources/unsubscribe",
        "notifications/resources/updated",
    }
)

# Keys that the 2026-07-28 MCP revision puts in params._meta of every
# request. Older clients send this information once, in initialize.
META_PROTOCOL_VERSION: Final = "io.modelcontextprotocol/protocolVersion"
META_CLIENT_INFO: Final = "io.modelcontextprotocol/clientInfo"

TRANSPORT_TCP: Final = "tcp"
TRANSPORT_PIPE: Final = "pipe"
PROTOCOL_HTTP: Final = "http"

# Every name above: ``oodle_sdk.semconv`` re-exports this list, and a test
# checks that no name is missing from it.
__all__ = [
    "CLIENT_ADDRESS",
    "DURATION_BUCKETS",
    "ERROR_TYPE",
    "EVENT_GEN_AI_FEEDBACK",
    "FEEDBACK_TYPE_BUG",
    "FEEDBACK_TYPE_FEATURE_REQUEST",
    "GEN_AI_FEEDBACK_ACTUAL",
    "GEN_AI_FEEDBACK_CATEGORY",
    "GEN_AI_FEEDBACK_EXPECTED",
    "GEN_AI_FEEDBACK_ID",
    "GEN_AI_FEEDBACK_MODEL",
    "GEN_AI_FEEDBACK_PROPOSAL",
    "GEN_AI_FEEDBACK_SEVERITY",
    "GEN_AI_FEEDBACK_SUMMARY",
    "GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS",
    "GEN_AI_FEEDBACK_TOOL_NAME",
    "GEN_AI_FEEDBACK_TYPE",
    "GEN_AI_FEEDBACK_WORKAROUND",
    "GEN_AI_OPERATION_NAME",
    "GEN_AI_PROMPT_NAME",
    "GEN_AI_PROMPT_VARIABLES",
    "GEN_AI_TOOL_CALL_ARGUMENTS",
    "GEN_AI_TOOL_CALL_INTENT",
    "GEN_AI_TOOL_CALL_RESULT",
    "GEN_AI_TOOL_DEFINITIONS",
    "GEN_AI_TOOL_NAME",
    "JSONRPC_REQUEST_ID",
    "K8S_CONTAINER_NAME",
    "K8S_POD_NAME",
    "KNOWN_METHODS",
    "MCP_CLIENT_NAME",
    "MCP_CLIENT_VERSION",
    "MCP_METHOD_NAME",
    "MCP_PROTOCOL_VERSION",
    "MCP_REQUEST_SIZE",
    "MCP_RESOURCE_CONTENTS",
    "MCP_RESOURCE_URI",
    "MCP_RESPONSE_SIZE",
    "MCP_SESSION_ID",
    "META_CLIENT_INFO",
    "META_PROTOCOL_VERSION",
    "METHOD_CANCELLED",
    "METHOD_INITIALIZE",
    "METHOD_PROMPTS_GET",
    "METHOD_PROMPTS_LIST",
    "METHOD_RESOURCES_READ",
    "METHOD_TOOLS_CALL",
    "METHOD_TOOLS_LIST",
    "METRIC_CLIENT_OPERATION_DURATION",
    "METRIC_CLIENT_REQUEST_SIZE",
    "METRIC_CLIENT_RESPONSE_SIZE",
    "METRIC_CLIENT_SESSION_DURATION",
    "METRIC_GEN_AI_FEEDBACK_REPORTS",
    "METRIC_SERVER_OPERATION_DURATION",
    "METRIC_SERVER_REQUEST_SIZE",
    "METRIC_SERVER_RESPONSE_SIZE",
    "METRIC_SERVER_SESSION_DURATION",
    "METRIC_SERVER_TOOL_DEFINITION_SIZE",
    "METRIC_SERVER_TOOL_DESCRIPTION_SIZE",
    "METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE",
    "NETWORK_PROTOCOL_NAME",
    "NETWORK_PROTOCOL_VERSION",
    "NETWORK_TRANSPORT",
    "NOT_SERVER_ERROR_CODES",
    "OPERATION_EXECUTE_TOOL",
    "OTHER",
    "PROPOSED",
    "PROPOSED_SIGNALS",
    "PROTOCOL_HTTP",
    "RESOURCE_URI_METHODS",
    "RPC_STATUS_CODE",
    "SDK_SPAN_ATTRIBUTES",
    "SERVER_ADDRESS",
    "SERVER_PORT",
    "SERVICE_INSTANCE_ID",
    "SIZE_BUCKETS",
    "TOOL_ERROR",
    "TOOL_TYPE_FUNCTION",
    "TRANSPORT_PIPE",
    "TRANSPORT_TCP",
    "USER_AGENT_ORIGINAL",
]
