// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Logging;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.resources.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The rate limit of the provider warnings, the attribute types and the process identity. */
class DomainAndMetricsTest {

    private final List<String> warnings = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            warnings.add(record.getMessage());
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };
    private DoubleSupplier savedClock;
    private double now;

    @BeforeEach
    void capture() {
        Logger.getLogger(Logging.MCP_LOGGER).addHandler(handler);
        savedClock = DomainAttributes.clock;
        // A clock close to zero, as on a host just after boot.
        now = 5.0;
        DomainAttributes.clock = () -> now;
    }

    @AfterEach
    void release() {
        Logger.getLogger(Logging.MCP_LOGGER).removeHandler(handler);
        DomainAttributes.clock = savedClock;
    }

    private static ProviderRequest request() {
        return new ProviderRequest("tools/call", Map.of(), Map.of(), "add", null, null, null, null, Map.of());
    }

    private static DomainAttributes failing() {
        return new DomainAttributes(McpConfig.builder()
                .attributesProvider(r -> {
                    throw new IllegalStateException("down");
                })
                .build()
                .resolve(name -> null));
    }

    @Test
    void theFirstWarningIsLoggedRightAfterBoot() {
        failing().forMessage(request(), Context.root());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("attributes_provider failed"));
        assertTrue(warnings.get(0).contains("IllegalStateException"));
    }

    @Test
    void repeatedProviderFailuresWarnOncePerInterval() {
        DomainAttributes domain = failing();
        domain.forMessage(request(), Context.root());
        now += 30;
        domain.forMessage(request(), Context.root());
        assertEquals(1, warnings.size());
        now += 31;
        domain.forMessage(request(), Context.root());
        assertEquals(2, warnings.size());
    }

    @Test
    void theWarningStateIsPerInstance() {
        failing().forMessage(request(), Context.root());
        failing().forMessage(request(), Context.root());
        assertEquals(2, warnings.size());
    }

    @Test
    void anEmptyListIsAValidAttributeValueAndAMixedListIsNot() {
        DomainAttributes domain = new DomainAttributes(McpConfig.builder()
                .attributesProvider(r -> Map.of("example.tags", List.of(), "example.mixed", List.of("a", 1)))
                .build()
                .resolve(name -> null));
        Map<String, Object> values = domain.forMessage(request(), Context.root());
        assertEquals(List.of(), values.get("example.tags"));
        assertFalse(values.containsKey("example.mixed"));
        assertEquals(1, warnings.size());
    }

    @Test
    void aDomainKeyNeverReplacesAnSdkAttribute() {
        DomainAttributes domain = new DomainAttributes(McpConfig.builder()
                .attributes(Map.of(Semconv.GEN_AI_TOOL_NAME, "spoof"))
                .build()
                .resolve(name -> null));
        assertTrue(domain.forMessage(request(), Context.root()).isEmpty());
        assertEquals(List.of("domain attribute ignored: gen_ai.tool.name is set by the SDK"), warnings);
    }

    @Test
    void theEnvironmentTurnsFeaturesOffButNeverOn() {
        Map<String, String> env = Map.of(
                McpConfig.ENV_INTENT, "false",
                McpConfig.ENV_CAPTURE_CONTENT, "no",
                McpConfig.ENV_MAX_CONTENT_CHARS, "12");
        McpConfig.Settings settings = McpConfig.defaults().resolve(env::get);
        assertFalse(settings.intent().enabled());
        assertTrue(settings.feedback().enabled());
        assertFalse(settings.captureContent());
        assertEquals(12, settings.maxContentChars());
        McpConfig.Settings code =
                McpConfig.builder().captureContent(true).build().resolve(env::get);
        assertTrue(code.captureContent());
        McpConfig.Settings otel =
                McpConfig.defaults().resolve(Map.of(McpConfig.ENV_OTEL_CAPTURE_CONTENT, "false")::get);
        assertFalse(otel.captureContent());
    }

    @Test
    void clientNamesKeepTheFirstNamesAndFoldTheRest() {
        Instruments.ClientNames names = new Instruments.ClientNames(2);
        assertEquals("claude-code", names.admit("claude-code"));
        assertEquals("cursor", names.admit("cursor"));
        assertEquals(Semconv.OTHER, names.admit("made-up-1"));
        assertEquals("claude-code", names.admit("claude-code"));
    }

    @Test
    void theProcessIsNamedOnEveryPointWhenTheResourceDoesNot() {
        try (Telemetry telemetry = new Telemetry(Resource.empty())) {
            ServerCore core = new ServerCore(McpConfig.defaults(), null, telemetry.options());
            core.receive(Map.of("jsonrpc", "2.0", "id", 1L, "method", "ping"), TransportInfo.stdio(null))
                    .complete(Map.of("jsonrpc", "2.0", "id", 1L, "result", Map.of()));
            Map<String, Object> point =
                    telemetry.points(Semconv.METRIC_SERVER_OPERATION_DURATION).get(0);
            String id = (String) point.get(Semconv.SERVICE_INSTANCE_ID);
            assertTrue(id.endsWith(":" + ProcessHandle.current().pid()), id);
        }
    }

    @Test
    void theProcessIsNamedAfterThePodAndContainerOfTheResource() {
        Attributes resource = Attributes.of(
                AttributeKey.stringKey(Semconv.K8S_POD_NAME), "orders-7b6ff",
                AttributeKey.stringKey(Semconv.K8S_CONTAINER_NAME), "mcp");
        assertEquals("orders-7b6ff/mcp", Instruments.hostName(resource));
        try (Telemetry telemetry = new Telemetry(Resource.create(resource))) {
            assertEquals(resource, Instruments.resourceAttributes(telemetry.sdk.getMeterProvider()));
        }
    }

    @Test
    void noIdIsAddedWhenTheResourceNamesTheProcess() {
        try (Telemetry telemetry = new Telemetry()) {
            ServerCore core = new ServerCore(McpConfig.defaults(), null, telemetry.options());
            core.receive(Map.of("jsonrpc", "2.0", "id", 1L, "method", "ping"), TransportInfo.stdio(null))
                    .complete(Map.of("jsonrpc", "2.0", "id", 1L, "result", Map.of()));
            Map<String, Object> point =
                    telemetry.points(Semconv.METRIC_SERVER_OPERATION_DURATION).get(0);
            assertFalse(point.containsKey(Semconv.SERVICE_INSTANCE_ID));
        }
    }

    @Test
    void theResourceOfAProviderOfAnotherKindCannotBeRead() {
        assertNull(Instruments.resourceAttributes(MeterProvider.noop()));
    }
}
