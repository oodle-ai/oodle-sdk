// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import io.modelcontextprotocol.modern.JsonRpc;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link Codec} for the JSON-RPC records of the 2026-07-28 ("modern") API, which has types of its
 * own. A class apart, so the legacy hooks never load a modern type.
 */
final class ModernCodec {

    private final Codec codec;

    ModernCodec(Codec codec) {
        this.codec = codec;
    }

    Map<String, Object> toMap(Object message) {
        return codec.toMap(message);
    }

    JsonRpc.JSONRPCRequest toRequest(Map<String, Object> map, Object id) {
        Map<String, Object> copy = new LinkedHashMap<>(map);
        copy.put("id", id);
        JsonRpc.JSONRPCRequest request = codec.convert(copy, JsonRpc.JSONRPCRequest.class);
        // The mapper can widen or narrow a number; the library matches the reply by the object.
        return id.equals(request.id())
                ? request
                : new JsonRpc.JSONRPCRequest(JsonRpc.JSONRPC_VERSION, request.method(), id, request.params());
    }

    JsonRpc.JSONRPCNotification toNotification(Map<String, Object> map) {
        return codec.convert(map, JsonRpc.JSONRPCNotification.class);
    }

    JsonRpc.JSONRPCResponse toResponse(Map<String, Object> map, Object id) {
        Map<String, Object> copy = new LinkedHashMap<>(map);
        copy.put("id", id);
        JsonRpc.JSONRPCResponse response = codec.convert(copy, JsonRpc.JSONRPCResponse.class);
        return id.equals(response.id())
                ? response
                : new JsonRpc.JSONRPCResponse(JsonRpc.JSONRPC_VERSION, id, response.result(), response.error());
    }
}
