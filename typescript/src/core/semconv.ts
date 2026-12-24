// SPDX-License-Identifier: Apache-2.0
/**
 * Attribute, metric and event names that the MCP module records.
 *
 * A name comes from the OpenTelemetry semantic conventions when one exists.
 * A name in the PROPOSED set has no convention yet; the draft proposal is in
 * `spec/upstream/semconv-proposal.md`. Every proposed name lives in this
 * module and nowhere else, so a rename upstream is one change. The contract
 * is `spec/mcp/attributes.md`.
 */

// --- semconv: general ------------------------------------------------------
export const ERROR_TYPE = "error.type";
export const CLIENT_ADDRESS = "client.address";
export const SERVER_ADDRESS = "server.address";
export const SERVER_PORT = "server.port";
export const USER_AGENT_ORIGINAL = "user_agent.original";
export const SERVICE_INSTANCE_ID = "service.instance.id";
export const K8S_POD_NAME = "k8s.pod.name";
export const K8S_CONTAINER_NAME = "k8s.container.name";
export const NETWORK_TRANSPORT = "network.transport";
export const NETWORK_PROTOCOL_NAME = "network.protocol.name";
export const NETWORK_PROTOCOL_VERSION = "network.protocol.version";
export const RPC_STATUS_CODE = "rpc.status_code";
export const JSONRPC_REQUEST_ID = "jsonrpc.request.id";

// --- semconv: gen_ai -------------------------------------------------------
export const GEN_AI_OPERATION_NAME = "gen_ai.operation.name";
export const GEN_AI_TOOL_NAME = "gen_ai.tool.name";
export const GEN_AI_PROMPT_NAME = "gen_ai.prompt.name";
export const GEN_AI_TOOL_CALL_ARGUMENTS = "gen_ai.tool.call.arguments";
export const GEN_AI_TOOL_CALL_RESULT = "gen_ai.tool.call.result";
export const GEN_AI_PROMPT_VARIABLES = "gen_ai.prompt.variables";
export const GEN_AI_TOOL_DEFINITIONS = "gen_ai.tool.definitions";
export const TOOL_TYPE_FUNCTION = "function";
export const OPERATION_EXECUTE_TOOL = "execute_tool";

// --- semconv: mcp ----------------------------------------------------------
export const MCP_METHOD_NAME = "mcp.method.name";
export const MCP_PROTOCOL_VERSION = "mcp.protocol.version";
export const MCP_SESSION_ID = "mcp.session.id";
export const MCP_RESOURCE_URI = "mcp.resource.uri";

export const METRIC_SERVER_OPERATION_DURATION = "mcp.server.operation.duration";
export const METRIC_CLIENT_OPERATION_DURATION = "mcp.client.operation.duration";
export const METRIC_SERVER_SESSION_DURATION = "mcp.server.session.duration";
export const METRIC_CLIENT_SESSION_DURATION = "mcp.client.session.duration";

/** The advisory bucket boundaries of the conventions, in seconds. */
export const DURATION_BUCKETS: readonly number[] = [
  0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0,
];

// --- proposed (no convention yet) -----------------------------------------
export const GEN_AI_TOOL_CALL_INTENT = "gen_ai.tool.call.intent";
export const GEN_AI_FEEDBACK_ID = "gen_ai.feedback.id";
export const GEN_AI_FEEDBACK_TYPE = "gen_ai.feedback.type";
export const GEN_AI_FEEDBACK_CATEGORY = "gen_ai.feedback.category";
export const GEN_AI_FEEDBACK_SEVERITY = "gen_ai.feedback.severity";
export const GEN_AI_FEEDBACK_SUMMARY = "gen_ai.feedback.summary";
export const GEN_AI_FEEDBACK_ACTUAL = "gen_ai.feedback.actual";
export const GEN_AI_FEEDBACK_EXPECTED = "gen_ai.feedback.expected";
export const GEN_AI_FEEDBACK_WORKAROUND = "gen_ai.feedback.workaround";
export const GEN_AI_FEEDBACK_PROPOSAL = "gen_ai.feedback.proposal";
export const GEN_AI_FEEDBACK_MODEL = "gen_ai.feedback.model";
export const GEN_AI_FEEDBACK_TOOL_NAME = "gen_ai.feedback.tool.name";
export const GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS = "gen_ai.feedback.tool.call.arguments";
export const EVENT_GEN_AI_FEEDBACK = "gen_ai.feedback";
export const METRIC_GEN_AI_FEEDBACK_REPORTS = "gen_ai.feedback.reports";
export const MCP_RESOURCE_CONTENTS = "mcp.resource.contents";
export const MCP_CLIENT_NAME = "mcp.client.name";
export const MCP_CLIENT_VERSION = "mcp.client.version";
export const MCP_REQUEST_SIZE = "mcp.request.size";
export const MCP_RESPONSE_SIZE = "mcp.response.size";
export const METRIC_SERVER_REQUEST_SIZE = "mcp.server.request.size";
export const METRIC_SERVER_RESPONSE_SIZE = "mcp.server.response.size";
export const METRIC_CLIENT_REQUEST_SIZE = "mcp.client.request.size";
export const METRIC_CLIENT_RESPONSE_SIZE = "mcp.client.response.size";
export const METRIC_SERVER_TOOL_DEFINITION_SIZE = "mcp.server.tool.definition.size";
export const METRIC_SERVER_TOOL_DESCRIPTION_SIZE = "mcp.server.tool.description.size";
export const METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE = "mcp.server.tool.input_schema.size";

/**
 * Advisory bucket boundaries of the size histograms, in bytes. A tool reply
 * runs from a few hundred bytes to a megabyte; the duration buckets would
 * put every reply in the last bucket.
 */
export const SIZE_BUCKETS: readonly number[] = [
  100, 250, 500, 1_000, 2_500, 5_000, 10_000, 25_000, 50_000, 100_000, 250_000, 500_000,
  1_000_000,
];

export const FEEDBACK_TYPE_BUG = "bug";
export const FEEDBACK_TYPE_FEATURE_REQUEST = "feature_request";

export const PROPOSED: ReadonlySet<string> = new Set([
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
]);

/** The proposed names that are signals, not span attributes. */
export const PROPOSED_SIGNALS: ReadonlySet<string> = new Set([
  EVENT_GEN_AI_FEEDBACK,
  METRIC_GEN_AI_FEEDBACK_REPORTS,
  METRIC_SERVER_REQUEST_SIZE,
  METRIC_SERVER_RESPONSE_SIZE,
  METRIC_CLIENT_REQUEST_SIZE,
  METRIC_CLIENT_RESPONSE_SIZE,
  METRIC_SERVER_TOOL_DEFINITION_SIZE,
  METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
  METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
]);

// Every span attribute the SDK itself sets. A domain attribute with one of
// these keys is ignored, because a host value there would break the
// queries that read the convention name.
export const SDK_SPAN_ATTRIBUTES: ReadonlySet<string> = new Set([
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
  ...[...PROPOSED].filter((name) => !PROPOSED_SIGNALS.has(name)),
]);

// --- values ----------------------------------------------------------------

// The fallback the conventions define for error.type. The SDK uses the same
// token for every guarded metric attribute, so one query finds them all.
export const OTHER = "_OTHER";
// The error.type of a tools/call reply with isError true. The conventions
// give no type of their own for it and ask for _OTHER.
export const TOOL_ERROR = OTHER;

// JSON-RPC codes that say the caller sent a request the server could not
// serve. They are not server failures and keep the span status UNSET.
export const NOT_SERVER_ERROR_CODES: ReadonlySet<number> = new Set([
  -32700, -32600, -32601, -32602, -32002,
]);

// The well-known values of mcp.method.name. Any other method is _OTHER in
// metrics, because a client can send any text there.
export const METHOD_INITIALIZE = "initialize";
export const METHOD_TOOLS_LIST = "tools/list";
export const METHOD_TOOLS_CALL = "tools/call";
export const METHOD_PROMPTS_LIST = "prompts/list";
export const METHOD_PROMPTS_GET = "prompts/get";
export const METHOD_RESOURCES_READ = "resources/read";
export const METHOD_CANCELLED = "notifications/cancelled";
export const KNOWN_METHODS: ReadonlySet<string> = new Set([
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
]);
export const RESOURCE_URI_METHODS: ReadonlySet<string> = new Set([
  "resources/read",
  "resources/subscribe",
  "resources/unsubscribe",
  "notifications/resources/updated",
]);

// Keys that the 2026-07-28 MCP revision puts in params._meta of every
// request. Older clients send this information once, in initialize.
export const META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
export const META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

export const TRANSPORT_TCP = "tcp";
export const TRANSPORT_PIPE = "pipe";
export const PROTOCOL_HTTP = "http";
