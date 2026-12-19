// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed views of untyped JSON values.
 *
 * <p>A JSON-RPC message is untyped all the way down. These helpers give each read a type, so the
 * compiler can check the code that uses the value. A view of an object or a list is a shallow
 * copy, so the caller can change it without a change to the message it came from.
 */
public final class JsonValue {

    private JsonValue() {}

    /** The value as a JSON object (a shallow copy), or {@code null} when it is not one. */
    public static Map<String, Object> asObject(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    /** The value as a JSON array (a shallow copy), or {@code null} when it is not one. */
    public static List<Object> asList(Object value) {
        if (value instanceof Collection<?> items) {
            return new ArrayList<>(items);
        }
        if (value instanceof Object[] items) {
            return new ArrayList<>(List.of(items));
        }
        return null;
    }

    /** The value as a string, or {@code null} when it is not one. */
    public static String asStr(Object value) {
        return value instanceof String text ? text : null;
    }

    public static boolean isObject(Object value) {
        return value instanceof Map<?, ?>;
    }

    /** A short name for the type of a value, for log lines. */
    public static String typeName(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?>) {
            return "object";
        }
        if (value instanceof Collection<?> || value instanceof Object[]) {
            return "array";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Number) {
            return "number";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        return value.getClass().getSimpleName();
    }
}
