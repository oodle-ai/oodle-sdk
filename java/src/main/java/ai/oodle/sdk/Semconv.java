// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Attribute, metric and event names that the SDK records.
 *
 * <p>A name comes from the OpenTelemetry semantic conventions when one exists. A name in {@link
 * #PROPOSED} has no convention yet; the draft proposal is in {@code
 * spec/upstream/semconv-proposal.md}. Every proposed name lives in this class and nowhere else, so
 * a rename upstream is one change. The contract is {@code spec/mcp/attributes.md}. A host reads
 * the names it queries from here.
 */
public final class Semconv {

    private Semconv() {}

    // --- semconv: general ----------------------------------------------------
    public static final String ERROR_TYPE = "error.type";
    public static final String CLIENT_ADDRESS = "client.address";
    public static final String SERVER_ADDRESS = "server.address";
    public static final String SERVER_PORT = "server.port";
    public static final String USER_AGENT_ORIGINAL = "user_agent.original";
    public static final String SERVICE_INSTANCE_ID = "service.instance.id";
    public static final String K8S_POD_NAME = "k8s.pod.name";
    public static final String K8S_CONTAINER_NAME = "k8s.container.name";
    public static final String NETWORK_TRANSPORT = "network.transport";
    public static final String NETWORK_PROTOCOL_NAME = "network.protocol.name";
    public static final String NETWORK_PROTOCOL_VERSION = "network.protocol.version";
    public static final String RPC_STATUS_CODE = "rpc.status_code";
    public static final String JSONRPC_REQUEST_ID = "jsonrpc.request.id";

    // --- semconv: gen_ai -----------------------------------------------------
    public static final String GEN_AI_OPERATION_NAME = "gen_ai.operation.name";
    public static final String GEN_AI_TOOL_NAME = "gen_ai.tool.name";
    public static final String GEN_AI_PROMPT_NAME = "gen_ai.prompt.name";
    public static final String GEN_AI_TOOL_CALL_ARGUMENTS = "gen_ai.tool.call.arguments";
    public static final String GEN_AI_TOOL_CALL_RESULT = "gen_ai.tool.call.result";
    public static final String GEN_AI_PROMPT_VARIABLES = "gen_ai.prompt.variables";
    public static final String GEN_AI_TOOL_DEFINITIONS = "gen_ai.tool.definitions";
    public static final String TOOL_TYPE_FUNCTION = "function";
    public static final String OPERATION_EXECUTE_TOOL = "execute_tool";

    // --- semconv: mcp --------------------------------------------------------
    public static final String MCP_METHOD_NAME = "mcp.method.name";
    public static final String MCP_PROTOCOL_VERSION = "mcp.protocol.version";
    public static final String MCP_SESSION_ID = "mcp.session.id";
    public static final String MCP_RESOURCE_URI = "mcp.resource.uri";

    public static final String METRIC_SERVER_OPERATION_DURATION = "mcp.server.operation.duration";
    public static final String METRIC_CLIENT_OPERATION_DURATION = "mcp.client.operation.duration";
    public static final String METRIC_SERVER_SESSION_DURATION = "mcp.server.session.duration";
    public static final String METRIC_CLIENT_SESSION_DURATION = "mcp.client.session.duration";

    /** The advisory bucket boundaries of the conventions, in seconds. */
    public static final List<Double> DURATION_BUCKETS =
            List.of(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0);

    // --- proposed (no convention yet) ---------------------------------------
    public static final String GEN_AI_TOOL_CALL_INTENT = "gen_ai.tool.call.intent";
    public static final String GEN_AI_FEEDBACK_ID = "gen_ai.feedback.id";
    public static final String GEN_AI_FEEDBACK_TYPE = "gen_ai.feedback.type";
    public static final String GEN_AI_FEEDBACK_CATEGORY = "gen_ai.feedback.category";
    public static final String GEN_AI_FEEDBACK_SEVERITY = "gen_ai.feedback.severity";
    public static final String GEN_AI_FEEDBACK_SUMMARY = "gen_ai.feedback.summary";
    public static final String GEN_AI_FEEDBACK_ACTUAL = "gen_ai.feedback.actual";
    public static final String GEN_AI_FEEDBACK_EXPECTED = "gen_ai.feedback.expected";
    public static final String GEN_AI_FEEDBACK_WORKAROUND = "gen_ai.feedback.workaround";
    public static final String GEN_AI_FEEDBACK_PROPOSAL = "gen_ai.feedback.proposal";
    public static final String GEN_AI_FEEDBACK_MODEL = "gen_ai.feedback.model";
    public static final String GEN_AI_FEEDBACK_TOOL_NAME = "gen_ai.feedback.tool.name";
    public static final String GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS = "gen_ai.feedback.tool.call.arguments";
    public static final String EVENT_GEN_AI_FEEDBACK = "gen_ai.feedback";
    public static final String METRIC_GEN_AI_FEEDBACK_REPORTS = "gen_ai.feedback.reports";
    public static final String MCP_RESOURCE_CONTENTS = "mcp.resource.contents";
    public static final String MCP_CLIENT_NAME = "mcp.client.name";
    public static final String MCP_CLIENT_VERSION = "mcp.client.version";
    public static final String MCP_REQUEST_SIZE = "mcp.request.size";
    public static final String MCP_RESPONSE_SIZE = "mcp.response.size";
    public static final String METRIC_SERVER_REQUEST_SIZE = "mcp.server.request.size";
    public static final String METRIC_SERVER_RESPONSE_SIZE = "mcp.server.response.size";
    public static final String METRIC_CLIENT_REQUEST_SIZE = "mcp.client.request.size";
    public static final String METRIC_CLIENT_RESPONSE_SIZE = "mcp.client.response.size";
    public static final String METRIC_SERVER_TOOL_DEFINITION_SIZE = "mcp.server.tool.definition.size";
    public static final String METRIC_SERVER_TOOL_DESCRIPTION_SIZE = "mcp.server.tool.description.size";
    public static final String METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE = "mcp.server.tool.input_schema.size";

    /**
     * Advisory bucket boundaries of the size histograms, in bytes. A tool reply runs from a few
     * hundred bytes to a megabyte; the duration buckets would put every reply in the last bucket.
     */
    public static final List<Long> SIZE_BUCKETS = List.of(
            100L,
            250L,
            500L,
            1_000L,
            2_500L,
            5_000L,
            10_000L,
            25_000L,
            50_000L,
            100_000L,
            250_000L,
            500_000L,
            1_000_000L);

    public static final String FEEDBACK_TYPE_BUG = "bug";
    public static final String FEEDBACK_TYPE_FEATURE_REQUEST = "feature_request";

    /** Every name that has no convention yet. */
    public static final Set<String> PROPOSED = Set.of(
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
            METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE);

    /** The proposed names that are signals, not span attributes. */
    public static final Set<String> PROPOSED_SIGNALS = Set.of(
            EVENT_GEN_AI_FEEDBACK,
            METRIC_GEN_AI_FEEDBACK_REPORTS,
            METRIC_SERVER_REQUEST_SIZE,
            METRIC_SERVER_RESPONSE_SIZE,
            METRIC_CLIENT_REQUEST_SIZE,
            METRIC_CLIENT_RESPONSE_SIZE,
            METRIC_SERVER_TOOL_DEFINITION_SIZE,
            METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
            METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE);

    /**
     * Every span attribute the SDK itself sets. A domain attribute with one of these keys is
     * ignored, because a host value there would break the queries that read the convention name.
     */
    public static final Set<String> SDK_SPAN_ATTRIBUTES = sdkSpanAttributes();

    private static Set<String> sdkSpanAttributes() {
        Set<String> names = new LinkedHashSet<>(List.of(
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
                MCP_RESOURCE_URI));
        for (String name : PROPOSED) {
            if (!PROPOSED_SIGNALS.contains(name)) {
                names.add(name);
            }
        }
        return Set.copyOf(names);
    }

    // --- values ----------------------------------------------------------------

    /**
     * The fallback the conventions define for error.type. The SDK uses the same token for every
     * guarded metric attribute, so one query finds them all.
     */
    public static final String OTHER = "_OTHER";

    /**
     * The error.type of a tools/call reply with isError true. The conventions give no type of
     * their own for it and ask for _OTHER.
     */
    public static final String TOOL_ERROR = OTHER;

    /**
     * JSON-RPC codes that say the caller sent a request the server could not serve. They are not
     * server failures and keep the span status UNSET.
     */
    public static final Set<Long> NOT_SERVER_ERROR_CODES = Set.of(-32700L, -32600L, -32601L, -32602L, -32002L);

    public static final String METHOD_INITIALIZE = "initialize";
    public static final String METHOD_TOOLS_LIST = "tools/list";
    public static final String METHOD_TOOLS_CALL = "tools/call";
    public static final String METHOD_PROMPTS_LIST = "prompts/list";
    public static final String METHOD_PROMPTS_GET = "prompts/get";
    public static final String METHOD_RESOURCES_READ = "resources/read";
    public static final String METHOD_CANCELLED = "notifications/cancelled";

    /**
     * The well-known values of mcp.method.name. Any other method is _OTHER in metrics, because a
     * client can send any text there.
     */
    public static final Set<String> KNOWN_METHODS = Set.of(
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
            "tools/list");

    public static final Set<String> RESOURCE_URI_METHODS =
            Set.of("resources/read", "resources/subscribe", "resources/unsubscribe", "notifications/resources/updated");

    /**
     * Keys that the 2026-07-28 MCP revision puts in params._meta of every request. Older clients
     * send this information once, in initialize.
     */
    public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

    public static final String TRANSPORT_TCP = "tcp";
    public static final String TRANSPORT_PIPE = "pipe";
    public static final String PROTOCOL_HTTP = "http";
}
