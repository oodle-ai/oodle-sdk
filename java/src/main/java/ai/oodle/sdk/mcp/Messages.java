// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.core.JsonValue;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reads of one JSON-RPC message. */
final class Messages {

    private Messages() {}

    static Map<String, Object> paramsOf(Map<String, Object> message) {
        Map<String, Object> params = JsonValue.asObject(message.get("params"));
        return params == null ? new LinkedHashMap<>() : params;
    }

    static Map<String, Object> metaOf(Map<String, Object> params) {
        Map<String, Object> meta = JsonValue.asObject(params.get("_meta"));
        return meta == null ? new LinkedHashMap<>() : meta;
    }

    /**
     * JSON-RPC: a request without an id member is a notification. An id of null is a request; the
     * conventions only ask not to record that id.
     */
    static boolean isNotification(Map<String, Object> message) {
        return !message.containsKey("id");
    }

    static String requestId(Map<String, Object> message) {
        Object value = message.get("id");
        if (value == null) {
            return null;
        }
        if (value instanceof Double number && number == Math.rint(number) && Double.isFinite(number)) {
            return String.valueOf(number.longValue());
        }
        return String.valueOf(value);
    }
}
