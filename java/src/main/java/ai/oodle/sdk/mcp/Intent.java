// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.core.JsonValue;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The intent argument: into the tool schemas, out of the call arguments.
 *
 * <p>The contract is {@code spec/mcp/intent.md}.
 */
public final class Intent {

    private final McpConfig.Settings.IntentSettings config;
    private final Set<String> excluded;

    Intent(McpConfig.Settings.IntentSettings config, Set<String> alwaysExcluded) {
        this.config = config;
        Set<String> all = new HashSet<>(config.excludeTools());
        all.addAll(alwaysExcluded);
        this.excluded = Set.copyOf(all);
    }

    public boolean enabled() {
        return config.enabled();
    }

    public boolean appliesTo(String toolName) {
        return config.enabled() && toolName != null && !excluded.contains(toolName);
    }

    /** Add the optional property to each tool schema in a tools/list result. */
    public List<Object> addToListing(List<Object> tools) {
        if (!config.enabled()) {
            return new ArrayList<>(tools);
        }
        List<Object> out = new ArrayList<>();
        for (Object tool : tools) {
            Map<String, Object> obj = JsonValue.asObject(tool);
            if (obj == null || !appliesTo(JsonValue.asStr(obj.get("name")))) {
                out.add(tool);
                continue;
            }
            Map<String, Object> schema = JsonValue.asObject(obj.get("inputSchema"));
            if (schema == null) {
                schema = new LinkedHashMap<>();
                schema.put("type", "object");
            }
            Map<String, Object> properties = JsonValue.asObject(schema.get("properties"));
            if (properties == null) {
                properties = new LinkedHashMap<>();
            }
            if (properties.containsKey(config.property())) {
                out.add(tool);
                continue;
            }
            // Last, so the model reads the tool's own arguments first.
            Map<String, Object> property = new LinkedHashMap<>();
            property.put("type", "string");
            property.put("description", config.description());
            properties.put(config.property(), property);
            schema.put("properties", properties);
            obj.put("inputSchema", schema);
            out.add(obj);
        }
        return out;
    }

    /**
     * Remove the intent from the arguments, in place, and give it; {@code null} when there is
     * none. A wrapper tool that finds an intent inside its nested arguments calls this, then
     * {@link ServerCore#setIntent}.
     */
    public String take(String toolName, Map<String, Object> args) {
        if (!appliesTo(toolName)) {
            return null;
        }
        String prop = config.property();
        if (args.containsKey(prop)) {
            Object value = args.remove(prop);
            // A non-string intent must not fail the call; keep what the agent sent, as text.
            return value instanceof String text ? text : Json.dumps(value);
        }
        return fromJsonArguments(args);
    }

    private String fromJsonArguments(Map<String, Object> args) {
        String prop = config.property();
        String marker = "\"" + prop + "\"";
        for (String name : config.recoverFromJsonArgs()) {
            String value = JsonValue.asStr(args.get(name));
            if (value == null || !value.contains(marker)) {
                continue;
            }
            Map<String, Object> parsed;
            try {
                parsed = JsonValue.asObject(Json.parse(value));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (parsed == null) {
                continue;
            }
            String intent = JsonValue.asStr(parsed.get(prop));
            if (intent != null) {
                parsed.remove(prop);
                args.put(name, Json.dumps(parsed));
                return intent;
            }
        }
        return null;
    }
}
