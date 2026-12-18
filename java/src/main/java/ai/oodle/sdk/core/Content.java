// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Redaction, serialization and limits for captured content.
 *
 * <p>Content capture is on by default, so every captured value passes here before it reaches a
 * span. The rules are in {@code spec/mcp/attributes.md}, section 6. Every language serializes the
 * same way, so one fixture value has one length in each.
 */
public final class Content {

    public static final int DEFAULT_MAX_CONTENT_CHARS = 4000;
    public static final int STATUS_DESCRIPTION_CHARS = 500;
    public static final String REDACTED = "[REDACTED]";

    /**
     * Normalized key suffixes that name a credential. A key matches when its normalized form
     * equals or ends with one of them.
     */
    public static final List<String> CREDENTIAL_KEY_SUFFIXES = List.of(
            "password",
            "passwd",
            "pwd",
            "secret",
            "token",
            "apikey",
            "accesskey",
            "secretkey",
            "privatekey",
            "authorization",
            "cookie",
            "credential",
            "credentials",
            "bearer");

    private static final Pattern CREDENTIAL_VALUE = Pattern.compile("^(Bearer|Basic) \\S+");
    private static final Pattern KEY_NOISE = Pattern.compile("[-_ ]");
    private static final Set<String> BINARY_ITEM_TYPES = Set.of("image", "audio");

    private Content() {}

    /** The length of a string in Unicode code points: the unit of every limit. */
    public static int charCount(String text) {
        return text.codePointCount(0, text.length());
    }

    /** The first {@code limit} code points of a string. */
    public static String take(String text, int limit) {
        // Code points, not UTF-16 units: a cut inside a surrogate pair gives text that is not
        // valid, and the other languages count code points.
        if (charCount(text) <= limit) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, Math.max(limit, 0)));
    }

    /** Lowercase a key and remove the separators, so {@code api_key} and {@code apiKey} meet. */
    public static String normalizeKey(String key) {
        return KEY_NOISE.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /** Cut a string to the limit and mark the cut with the original length. */
    public static String cut(String text, int limit) {
        int length = charCount(text);
        if (length <= limit) {
            return text;
        }
        return take(text, limit) + "... [cut from " + length + " chars]";
    }

    /** Redact, serialize and cut one content value for a span attribute. */
    public static String contentAttribute(Object value, Redactor redactor, int limit) {
        return cut(Json.dumps(redactor.redact(value)), limit);
    }

    /** The text of the first text item in a tools/call content list, or empty. */
    public static String firstText(Object content) {
        List<Object> items = JsonValue.asList(content);
        if (items == null) {
            return "";
        }
        for (Object item : items) {
            Map<String, Object> obj = JsonValue.asObject(item);
            if (obj != null && "text".equals(obj.get("type"))) {
                String text = JsonValue.asStr(obj.get("text"));
                return text == null ? "" : text;
            }
        }
        return "";
    }

    /** Redacts credential-like keys and values and binary content. */
    public static final class Redactor {
        private final List<String> suffixes;
        private final Set<String> keep;

        public Redactor() {
            this(List.of(), List.of());
        }

        public Redactor(Iterable<String> extraKeys, Iterable<String> keepKeys) {
            List<String> all = new ArrayList<>(CREDENTIAL_KEY_SUFFIXES);
            for (String key : extraKeys) {
                all.add(normalizeKey(key));
            }
            this.suffixes = List.copyOf(all);
            // The ends-with rule on "token" also hits pagination keys that a person needs to
            // debug a call. A kept key wins over the list.
            Set<String> kept = new HashSet<>();
            for (String key : keepKeys) {
                kept.add(normalizeKey(key));
            }
            this.keep = Set.copyOf(kept);
        }

        public boolean isCredentialKey(String key) {
            String norm = normalizeKey(key);
            if (keep.contains(norm)) {
                return false;
            }
            for (String suffix : suffixes) {
                if (norm.equals(suffix) || norm.endsWith(suffix)) {
                    return true;
                }
            }
            return false;
        }

        /** Give a copy of the value with secrets and binary data replaced. */
        public Object redact(Object value) {
            Map<String, Object> obj = JsonValue.asObject(value);
            if (obj != null) {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : obj.entrySet()) {
                    out.put(entry.getKey(), isCredentialKey(entry.getKey()) ? REDACTED : redact(entry.getValue()));
                }
                omitBinary(obj, out);
                return out;
            }
            List<Object> items = JsonValue.asList(value);
            if (items != null) {
                List<Object> out = new ArrayList<>(items.size());
                for (Object item : items) {
                    out.add(redact(item));
                }
                return out;
            }
            if (value instanceof String text && CREDENTIAL_VALUE.matcher(text).find()) {
                return REDACTED;
            }
            return value;
        }

        private static void omitBinary(Map<String, Object> original, Map<String, Object> out) {
            // Encoded binary data is large and tells a reader nothing. The type and the MIME
            // type stay, so the trace still shows what was sent.
            String data = JsonValue.asStr(original.get("data"));
            Object type = original.get("type");
            if (type instanceof String kind && BINARY_ITEM_TYPES.contains(kind) && data != null) {
                out.put("data", "[" + charCount(data) + " chars omitted]");
            }
            String blob = JsonValue.asStr(original.get("blob"));
            if (blob != null) {
                out.put("blob", "[" + charCount(blob) + " chars omitted]");
            }
        }
    }
}
