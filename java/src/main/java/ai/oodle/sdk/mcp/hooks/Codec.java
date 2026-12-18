// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Turns the typed JSON-RPC records of the MCP library into the plain maps the core reads, and back.
 *
 * <p>It goes through the library's own JSON mapper, so a record keeps the form it has on the wire.
 * A rebuilt request or reply keeps the id object of the original: the library matches replies to
 * requests by that object.
 */
public final class Codec {

    private static final TypeRef<Map<String, Object>> MAP = new TypeRef<>() {};

    private final McpJsonMapper mapper;

    public Codec(McpJsonMapper mapper) {
        this.mapper = mapper;
    }

    /** A codec on the library's default mapper. */
    public static Codec defaults() {
        return new Codec(McpJsonDefaults.getMapper());
    }

    public Map<String, Object> toMap(Object message) {
        if (message == null) {
            return null;
        }
        Map<String, Object> out = mapper.convertValue(message, MAP);
        return out == null ? new LinkedHashMap<>() : new LinkedHashMap<>(out);
    }

    /** The request of {@code map}, with the id of the original. */
    public McpSchema.JSONRPCRequest toRequest(Map<String, Object> map, Object id) {
        Map<String, Object> copy = new LinkedHashMap<>(map);
        copy.put("id", id);
        McpSchema.JSONRPCRequest request = mapper.convertValue(copy, McpSchema.JSONRPCRequest.class);
        // The mapper can widen or narrow a number; the library matches the reply by the object.
        return id.equals(request.id())
                ? request
                : new McpSchema.JSONRPCRequest("2.0", request.method(), id, request.params());
    }

    public McpSchema.JSONRPCNotification toNotification(Map<String, Object> map) {
        return mapper.convertValue(map, McpSchema.JSONRPCNotification.class);
    }

    /** The reply of {@code map}, with the id of the original. */
    public McpSchema.JSONRPCResponse toResponse(Map<String, Object> map, Object id) {
        Map<String, Object> copy = new LinkedHashMap<>(map);
        copy.put("id", id);
        McpSchema.JSONRPCResponse response = mapper.convertValue(copy, McpSchema.JSONRPCResponse.class);
        if (id.equals(response.id())) {
            return response;
        }
        return new McpSchema.JSONRPCResponse("2.0", id, response.result(), response.error());
    }

    public <T> T convert(Object value, Class<T> type) {
        return mapper.convertValue(value, type);
    }
}
