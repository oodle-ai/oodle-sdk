// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.Semconv;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.metrics.data.MetricData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The tool catalog: its switch, its limit and one point per tool and process. */
class ToolCatalogTest {

    private static McpConfig plain() {
        return McpConfig.builder().intent(false).feedback(false).build();
    }

    private static void list(ServerCore core, List<Object> tools) {
        InboundMessage inbound =
                core.receive(Map.of("jsonrpc", "2.0", "id", 1L, "method", "tools/list"), TransportInfo.stdio(null));
        inbound.complete(Map.of("jsonrpc", "2.0", "id", 1L, "result", Map.of("tools", tools)));
    }

    private static Map<String, Long> gauge(Telemetry telemetry, String name) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (MetricData metric : telemetry.reader.collectAllMetrics()) {
            if (metric.getName().equals(name)) {
                metric.getLongGaugeData()
                        .getPoints()
                        .forEach(p -> out.put(
                                p.getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_TOOL_NAME)), p.getValue()));
            }
        }
        return out;
    }

    @Test
    void theEnvironmentTurnsTheDefinitionsOff() {
        Map<String, String> env = Map.of(McpConfig.ENV_CAPTURE_TOOL_DEFINITIONS, "false");
        assertFalse(McpConfig.defaults().resolve(env::get).captureToolDefinitions());
    }

    @Test
    void theEnvironmentDoesNotTurnTheDefinitionsOn() {
        Map<String, String> env = Map.of(McpConfig.ENV_CAPTURE_TOOL_DEFINITIONS, "true");
        McpConfig config = McpConfig.builder().captureToolDefinitions(false).build();
        assertFalse(config.resolve(env::get).captureToolDefinitions());
    }

    @Test
    void contentCaptureOffKeepsTheDefinitions() {
        McpConfig config = McpConfig.builder().captureContent(false).build();
        assertTrue(config.resolve(name -> null).captureToolDefinitions());
    }

    @Test
    void theCatalogKeepsTheFirstNamesUpToItsLimit() {
        ToolCatalog catalog = new ToolCatalog(2);
        catalog.update(List.of(Map.of("name", "a"), Map.of("name", "b"), Map.of("name", "c")));
        catalog.update(List.of(Map.of("name", "a", "description", "now longer"), Map.of("name", "d")));
        Map<String, ToolCatalog.ToolSizes> snapshot = catalog.snapshot();
        assertEquals(List.of("a", "b"), new ArrayList<>(snapshot.keySet()));
        assertEquals("now longer".length(), snapshot.get("a").description());
    }

    @Test
    void twoCoresOnOneMeterGiveOnePointForEachTool() {
        try (Telemetry telemetry = new Telemetry()) {
            ServerCore first = new ServerCore(plain(), null, telemetry.options());
            ServerCore second = new ServerCore(plain(), null, telemetry.options());
            list(first, List.of(Map.of("name", "search", "description", "short")));
            list(second, List.of(Map.of("name", "search", "description", "a longer text"), Map.of("name", "x")));
            assertEquals(
                    Map.of("search", (long) "a longer text".length(), "x", 0L),
                    gauge(telemetry, Semconv.METRIC_SERVER_TOOL_DESCRIPTION_SIZE));
        }
    }

    @Test
    void theGaugesReportAtEveryCollectionWithoutANewListing() {
        try (Telemetry telemetry = new Telemetry()) {
            ServerCore core = new ServerCore(plain(), null, telemetry.options());
            list(core, List.of(Map.of("name", "search", "inputSchema", Map.of("type", "object"))));
            Map<String, Long> expected = Map.of("search", (long) "{\"type\":\"object\"}".length());
            assertEquals(expected, gauge(telemetry, Semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE));
            assertEquals(expected, gauge(telemetry, Semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE));
        }
    }

    @Test
    void noListingGivesNoPoint() {
        try (Telemetry telemetry = new Telemetry()) {
            new ServerCore(plain(), null, telemetry.options());
            assertEquals(Map.of(), gauge(telemetry, Semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE));
        }
    }
}
