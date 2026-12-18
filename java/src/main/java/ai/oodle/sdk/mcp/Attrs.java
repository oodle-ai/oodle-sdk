// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Attribute maps and their OpenTelemetry form.
 *
 * <p>The core keeps the attributes of a message in a plain map (string, long, double, boolean, or
 * a homogeneous list of one of those), as the other languages do, and turns the map into
 * OpenTelemetry {@link Attributes} when it calls the API.
 */
final class Attrs {

    private Attrs() {}

    private static boolean isInteger(Object value) {
        return value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte;
    }

    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Boolean || value instanceof Number;
    }

    /** A string, number, boolean, or a homogeneous list of one of those. */
    static boolean isAttributeValue(Object value) {
        if (isScalar(value)) {
            return true;
        }
        if (!(value instanceof Collection<?> items)) {
            return false;
        }
        // An empty list is a valid attribute value.
        Class<?> kind = null;
        for (Object item : items) {
            if (!isScalar(item)) {
                return false;
            }
            Class<?> itemKind = item instanceof Number ? Number.class : item.getClass();
            if (kind == null) {
                kind = itemKind;
            } else if (kind != itemKind) {
                return false;
            }
        }
        return true;
    }

    static Attributes toOtel(Map<String, Object> values) {
        AttributesBuilder builder = Attributes.builder();
        values.forEach((key, value) -> put(builder, key, value));
        return builder.build();
    }

    static void set(Span span, String key, Object value) {
        if (value instanceof String text) {
            span.setAttribute(key, text);
        } else if (value instanceof Boolean flag) {
            span.setAttribute(key, flag);
        } else if (isInteger(value)) {
            span.setAttribute(key, ((Number) value).longValue());
        } else if (value instanceof Number number) {
            span.setAttribute(key, number.doubleValue());
        } else if (value instanceof Collection<?>) {
            span.setAllAttributes(toOtel(Map.of(key, value)));
        }
    }

    static void put(AttributesBuilder builder, String key, Object value) {
        if (value instanceof String text) {
            builder.put(key, text);
        } else if (value instanceof Boolean flag) {
            builder.put(key, flag);
        } else if (isInteger(value)) {
            builder.put(key, ((Number) value).longValue());
        } else if (value instanceof Number number) {
            builder.put(key, number.doubleValue());
        } else if (value instanceof Collection<?> items) {
            putList(builder, key, items);
        }
    }

    private static void putList(AttributesBuilder builder, String key, Collection<?> items) {
        if (items.isEmpty()) {
            builder.put(AttributeKey.stringArrayKey(key), List.of());
            return;
        }
        Object first = items.iterator().next();
        if (first instanceof String) {
            List<String> out = new ArrayList<>();
            items.forEach(item -> out.add((String) item));
            builder.put(AttributeKey.stringArrayKey(key), out);
        } else if (first instanceof Boolean) {
            List<Boolean> out = new ArrayList<>();
            items.forEach(item -> out.add((Boolean) item));
            builder.put(AttributeKey.booleanArrayKey(key), out);
        } else if (items.stream().allMatch(Attrs::isInteger)) {
            List<Long> out = new ArrayList<>();
            items.forEach(item -> out.add(((Number) item).longValue()));
            builder.put(AttributeKey.longArrayKey(key), out);
        } else {
            List<Double> out = new ArrayList<>();
            items.forEach(item -> out.add(((Number) item).doubleValue()));
            builder.put(AttributeKey.doubleArrayKey(key), out);
        }
    }
}
