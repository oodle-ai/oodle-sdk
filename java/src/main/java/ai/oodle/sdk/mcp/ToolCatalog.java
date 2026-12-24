// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Json;
import ai.oodle.sdk.core.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tools of the server's listings in this process, with their sizes.
 *
 * <p>A client puts the listing in the context of its model in each session, so the size of each
 * tool is a cost in tokens also when no agent calls the tool. The catalog keeps the sizes for the
 * gauges of {@code spec/mcp/attributes.md} section 5. Each listing updates the tools it names. A
 * tool that a later listing leaves out stays: a server can list other tools to other callers, and
 * every tool that one caller sees is part of the server.
 */
final class ToolCatalog {

    /**
     * How many tools a process keeps in its catalog. The names come from the server's own listing,
     * so they are a known set; the limit stops a server that makes a new tool for each caller from
     * making a series for each.
     */
    static final int MAX_CATALOG_TOOLS = 1000;

    /** The sizes of one tool in the listing, in bytes. */
    record ToolSizes(long definition, long description, long inputSchema) {}

    private final int limit;
    private final Map<String, ToolSizes> tools = new LinkedHashMap<>();

    ToolCatalog() {
        this(MAX_CATALOG_TOOLS);
    }

    ToolCatalog(int limit) {
        this.limit = limit;
    }

    /** Measure one tool object of a {@code tools/list} result. */
    static ToolSizes sizes(Map<String, Object> tool) {
        String description = JsonValue.asStr(tool.get("description"));
        Object schema = tool.get("inputSchema");
        return new ToolSizes(
                Json.byteSize(tool),
                description == null ? 0 : description.getBytes(StandardCharsets.UTF_8).length,
                schema == null ? 0 : Json.byteSize(schema));
    }

    /**
     * One MCP tool in the form of {@code gen_ai.tool.definitions}. The conventions name the schema
     * {@code parameters} and give each tool a {@code type}; every other member of the MCP tool stays
     * as it is.
     */
    static Map<String, Object> definition(Map<String, Object> tool) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", Semconv.TOOL_TYPE_FUNCTION);
        for (Map.Entry<String, Object> entry : tool.entrySet()) {
            if (entry.getKey().equals("inputSchema")) {
                out.put("parameters", entry.getValue());
            } else if (!entry.getKey().equals("type")) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    /** The value of {@code gen_ai.tool.definitions}: a JSON array of the tools. */
    static String definitions(List<Object> tools) {
        List<Object> items = new ArrayList<>();
        for (Object tool : tools) {
            Map<String, Object> obj = JsonValue.asObject(tool);
            if (obj != null) {
                items.add(definition(obj));
            }
        }
        return Json.dumps(items);
    }

    void update(List<Object> listed) {
        Map<String, ToolSizes> measured = new LinkedHashMap<>();
        for (Object tool : listed) {
            Map<String, Object> obj = JsonValue.asObject(tool);
            String name = obj == null ? null : JsonValue.asStr(obj.get("name"));
            if (name != null) {
                measured.put(name, sizes(obj));
            }
        }
        synchronized (tools) {
            for (Map.Entry<String, ToolSizes> entry : measured.entrySet()) {
                if (tools.containsKey(entry.getKey()) || tools.size() < limit) {
                    tools.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    Map<String, ToolSizes> snapshot() {
        synchronized (tools) {
            return new LinkedHashMap<>(tools);
        }
    }
}
