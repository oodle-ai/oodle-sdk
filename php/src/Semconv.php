<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk;

/**
 * Attribute, metric and event names that the SDK records.
 *
 * A name comes from the OpenTelemetry semantic conventions when one exists. A
 * name in {@see self::PROPOSED} has no convention yet; the draft proposal is in
 * `spec/upstream/semconv-proposal.md`. Every proposed name lives in this class
 * and nowhere else, so a rename upstream is one change. The contract is
 * `spec/mcp/attributes.md`. A host reads the names it queries from here.
 */
final class Semconv
{
    // --- semconv: general ----------------------------------------------------

    public const ERROR_TYPE = 'error.type';
    public const CLIENT_ADDRESS = 'client.address';
    public const SERVER_ADDRESS = 'server.address';
    public const SERVER_PORT = 'server.port';
    public const USER_AGENT_ORIGINAL = 'user_agent.original';
    public const SERVICE_INSTANCE_ID = 'service.instance.id';
    public const K8S_POD_NAME = 'k8s.pod.name';
    public const K8S_CONTAINER_NAME = 'k8s.container.name';
    public const NETWORK_TRANSPORT = 'network.transport';
    public const NETWORK_PROTOCOL_NAME = 'network.protocol.name';
    public const NETWORK_PROTOCOL_VERSION = 'network.protocol.version';
    public const RPC_STATUS_CODE = 'rpc.status_code';
    public const JSONRPC_REQUEST_ID = 'jsonrpc.request.id';

    // --- semconv: gen_ai -----------------------------------------------------

    public const GEN_AI_OPERATION_NAME = 'gen_ai.operation.name';
    public const GEN_AI_TOOL_NAME = 'gen_ai.tool.name';
    public const GEN_AI_PROMPT_NAME = 'gen_ai.prompt.name';
    public const GEN_AI_TOOL_CALL_ARGUMENTS = 'gen_ai.tool.call.arguments';
    public const GEN_AI_TOOL_CALL_RESULT = 'gen_ai.tool.call.result';
    public const GEN_AI_PROMPT_VARIABLES = 'gen_ai.prompt.variables';
    public const GEN_AI_TOOL_DEFINITIONS = 'gen_ai.tool.definitions';
    public const TOOL_TYPE_FUNCTION = 'function';
    public const OPERATION_EXECUTE_TOOL = 'execute_tool';

    // --- semconv: mcp --------------------------------------------------------

    public const MCP_METHOD_NAME = 'mcp.method.name';
    public const MCP_PROTOCOL_VERSION = 'mcp.protocol.version';
    public const MCP_SESSION_ID = 'mcp.session.id';
    public const MCP_RESOURCE_URI = 'mcp.resource.uri';
    public const METRIC_SERVER_OPERATION_DURATION = 'mcp.server.operation.duration';
    public const METRIC_CLIENT_OPERATION_DURATION = 'mcp.client.operation.duration';
    public const METRIC_SERVER_SESSION_DURATION = 'mcp.server.session.duration';
    public const METRIC_CLIENT_SESSION_DURATION = 'mcp.client.session.duration';

    /** The advisory bucket boundaries of the conventions, in seconds. */
    public const DURATION_BUCKETS = [0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0];

    // --- proposed (no convention yet) ---------------------------------------

    public const GEN_AI_TOOL_CALL_INTENT = 'gen_ai.tool.call.intent';
    public const GEN_AI_FEEDBACK_ID = 'gen_ai.feedback.id';
    public const GEN_AI_FEEDBACK_TYPE = 'gen_ai.feedback.type';
    public const GEN_AI_FEEDBACK_CATEGORY = 'gen_ai.feedback.category';
    public const GEN_AI_FEEDBACK_SEVERITY = 'gen_ai.feedback.severity';
    public const GEN_AI_FEEDBACK_SUMMARY = 'gen_ai.feedback.summary';
    public const GEN_AI_FEEDBACK_ACTUAL = 'gen_ai.feedback.actual';
    public const GEN_AI_FEEDBACK_EXPECTED = 'gen_ai.feedback.expected';
    public const GEN_AI_FEEDBACK_WORKAROUND = 'gen_ai.feedback.workaround';
    public const GEN_AI_FEEDBACK_PROPOSAL = 'gen_ai.feedback.proposal';
    public const GEN_AI_FEEDBACK_MODEL = 'gen_ai.feedback.model';
    public const GEN_AI_FEEDBACK_TOOL_NAME = 'gen_ai.feedback.tool.name';
    public const GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS = 'gen_ai.feedback.tool.call.arguments';
    public const EVENT_GEN_AI_FEEDBACK = 'gen_ai.feedback';
    public const METRIC_GEN_AI_FEEDBACK_REPORTS = 'gen_ai.feedback.reports';
    public const MCP_RESOURCE_CONTENTS = 'mcp.resource.contents';
    public const MCP_CLIENT_NAME = 'mcp.client.name';
    public const MCP_CLIENT_VERSION = 'mcp.client.version';
    public const MCP_REQUEST_SIZE = 'mcp.request.size';
    public const MCP_RESPONSE_SIZE = 'mcp.response.size';
    public const METRIC_SERVER_REQUEST_SIZE = 'mcp.server.request.size';
    public const METRIC_SERVER_RESPONSE_SIZE = 'mcp.server.response.size';
    public const METRIC_CLIENT_REQUEST_SIZE = 'mcp.client.request.size';
    public const METRIC_CLIENT_RESPONSE_SIZE = 'mcp.client.response.size';
    public const METRIC_SERVER_TOOL_DEFINITION_SIZE = 'mcp.server.tool.definition.size';
    public const METRIC_SERVER_TOOL_DESCRIPTION_SIZE = 'mcp.server.tool.description.size';
    public const METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE = 'mcp.server.tool.input_schema.size';

    /**
     * Advisory bucket boundaries of the size histograms, in bytes. A tool reply
     * runs from a few hundred bytes to a megabyte; the duration buckets would
     * put every reply in the last bucket.
     */
    public const SIZE_BUCKETS = [100, 250, 500, 1_000, 2_500, 5_000, 10_000, 25_000, 50_000, 100_000, 250_000, 500_000, 1_000_000];

    public const FEEDBACK_TYPE_BUG = 'bug';
    public const FEEDBACK_TYPE_FEATURE_REQUEST = 'feature_request';

    /** Every name that has no convention yet. */
    public const PROPOSED = [
        self::GEN_AI_TOOL_CALL_INTENT,
        self::GEN_AI_FEEDBACK_ID,
        self::GEN_AI_FEEDBACK_TYPE,
        self::GEN_AI_FEEDBACK_CATEGORY,
        self::GEN_AI_FEEDBACK_SEVERITY,
        self::GEN_AI_FEEDBACK_SUMMARY,
        self::GEN_AI_FEEDBACK_ACTUAL,
        self::GEN_AI_FEEDBACK_EXPECTED,
        self::GEN_AI_FEEDBACK_WORKAROUND,
        self::GEN_AI_FEEDBACK_PROPOSAL,
        self::GEN_AI_FEEDBACK_MODEL,
        self::GEN_AI_FEEDBACK_TOOL_NAME,
        self::GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS,
        self::EVENT_GEN_AI_FEEDBACK,
        self::METRIC_GEN_AI_FEEDBACK_REPORTS,
        self::MCP_RESOURCE_CONTENTS,
        self::MCP_CLIENT_NAME,
        self::MCP_CLIENT_VERSION,
        self::MCP_REQUEST_SIZE,
        self::MCP_RESPONSE_SIZE,
        self::METRIC_SERVER_REQUEST_SIZE,
        self::METRIC_SERVER_RESPONSE_SIZE,
        self::METRIC_CLIENT_REQUEST_SIZE,
        self::METRIC_CLIENT_RESPONSE_SIZE,
        self::METRIC_SERVER_TOOL_DEFINITION_SIZE,
        self::METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
        self::METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
    ];

    /** The proposed names that are signals, not span attributes. */
    public const PROPOSED_SIGNALS = [
        self::EVENT_GEN_AI_FEEDBACK,
        self::METRIC_GEN_AI_FEEDBACK_REPORTS,
        self::METRIC_SERVER_REQUEST_SIZE,
        self::METRIC_SERVER_RESPONSE_SIZE,
        self::METRIC_CLIENT_REQUEST_SIZE,
        self::METRIC_CLIENT_RESPONSE_SIZE,
        self::METRIC_SERVER_TOOL_DEFINITION_SIZE,
        self::METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
        self::METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
    ];

    /**
     * Every span attribute the SDK itself sets. A domain attribute with one of
     * these keys is ignored, because a host value there would break the queries
     * that read the convention name.
     */
    public const SDK_SPAN_ATTRIBUTES = [
        self::ERROR_TYPE,
        self::CLIENT_ADDRESS,
        self::SERVER_ADDRESS,
        self::SERVER_PORT,
        self::USER_AGENT_ORIGINAL,
        self::NETWORK_TRANSPORT,
        self::NETWORK_PROTOCOL_NAME,
        self::NETWORK_PROTOCOL_VERSION,
        self::RPC_STATUS_CODE,
        self::JSONRPC_REQUEST_ID,
        self::GEN_AI_OPERATION_NAME,
        self::GEN_AI_TOOL_NAME,
        self::GEN_AI_PROMPT_NAME,
        self::GEN_AI_TOOL_CALL_ARGUMENTS,
        self::GEN_AI_TOOL_CALL_RESULT,
        self::GEN_AI_PROMPT_VARIABLES,
        self::GEN_AI_TOOL_DEFINITIONS,
        self::MCP_METHOD_NAME,
        self::MCP_PROTOCOL_VERSION,
        self::MCP_SESSION_ID,
        self::MCP_RESOURCE_URI,
        // The proposed names that are span attributes.
        self::GEN_AI_TOOL_CALL_INTENT,
        self::GEN_AI_FEEDBACK_ID,
        self::GEN_AI_FEEDBACK_TYPE,
        self::GEN_AI_FEEDBACK_CATEGORY,
        self::GEN_AI_FEEDBACK_SEVERITY,
        self::GEN_AI_FEEDBACK_SUMMARY,
        self::GEN_AI_FEEDBACK_ACTUAL,
        self::GEN_AI_FEEDBACK_EXPECTED,
        self::GEN_AI_FEEDBACK_WORKAROUND,
        self::GEN_AI_FEEDBACK_PROPOSAL,
        self::GEN_AI_FEEDBACK_MODEL,
        self::GEN_AI_FEEDBACK_TOOL_NAME,
        self::GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS,
        self::MCP_RESOURCE_CONTENTS,
        self::MCP_CLIENT_NAME,
        self::MCP_CLIENT_VERSION,
        self::MCP_REQUEST_SIZE,
        self::MCP_RESPONSE_SIZE,
    ];

    // --- values ----------------------------------------------------------------

    /**
     * The fallback the conventions define for error.type. The SDK uses the same
     * token for every guarded metric attribute, so one query finds them all.
     */
    public const OTHER = '_OTHER';

    /**
     * The error.type of a tools/call reply with isError true. The conventions
     * give no type of their own for it and ask for _OTHER.
     */
    public const TOOL_ERROR = self::OTHER;

    /**
     * JSON-RPC codes that say the caller sent a request the server could not
     * serve. They are not server failures and keep the span status UNSET.
     */
    public const NOT_SERVER_ERROR_CODES = [-32700, -32600, -32601, -32602, -32002];

    public const METHOD_INITIALIZE = 'initialize';
    public const METHOD_TOOLS_LIST = 'tools/list';
    public const METHOD_TOOLS_CALL = 'tools/call';
    public const METHOD_PROMPTS_LIST = 'prompts/list';
    public const METHOD_PROMPTS_GET = 'prompts/get';
    public const METHOD_RESOURCES_READ = 'resources/read';
    public const METHOD_CANCELLED = 'notifications/cancelled';

    /**
     * The well-known values of mcp.method.name. Any other method is _OTHER in
     * metrics, because a client can send any text there.
     */
    public const KNOWN_METHODS = [
        'completion/complete',
        'elicitation/create',
        'initialize',
        'logging/setLevel',
        'notifications/cancelled',
        'notifications/initialized',
        'notifications/message',
        'notifications/progress',
        'notifications/prompts/list_changed',
        'notifications/resources/list_changed',
        'notifications/resources/updated',
        'notifications/roots/list_changed',
        'notifications/tools/list_changed',
        'ping',
        'prompts/get',
        'prompts/list',
        'resources/list',
        'resources/read',
        'resources/subscribe',
        'resources/templates/list',
        'resources/unsubscribe',
        'roots/list',
        'sampling/createMessage',
        'tools/call',
        'tools/list',
    ];

    public const RESOURCE_URI_METHODS = [
        'resources/read',
        'resources/subscribe',
        'resources/unsubscribe',
        'notifications/resources/updated',
    ];

    /**
     * Keys that the 2026-07-28 MCP revision puts in params._meta of every
     * request. Older clients send this information once, in initialize.
     */
    public const META_PROTOCOL_VERSION = 'io.modelcontextprotocol/protocolVersion';
    public const META_CLIENT_INFO = 'io.modelcontextprotocol/clientInfo';

    public const TRANSPORT_TCP = 'tcp';
    public const TRANSPORT_PIPE = 'pipe';
    public const PROTOCOL_HTTP = 'http';

    private function __construct()
    {
    }
}
