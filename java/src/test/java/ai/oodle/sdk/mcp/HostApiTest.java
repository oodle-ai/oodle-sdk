// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.Json;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The surface a host uses when it runs tools behind a wrapper of its own: {@code recordFeedback},
 * {@code setIntent}, {@code toolSpan}, {@code ToolRun.setError} and the {@code Semconv} names.
 */
class HostApiTest {

    private static Map<String, Object> request() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(Semconv.META_CLIENT_INFO, Map.of("name", "agent", "version", "2"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "call_tool");
        params.put("arguments", Map.of("tool", "add", "args", Map.of("a", 1)));
        params.put("_meta", meta);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", 7L);
        request.put("method", "tools/call");
        request.put("params", params);
        return request;
    }

    private static Map<String, Object> report() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool_name", "add");
        out.put("summary", "wrong sum");
        out.put("goal", "add two numbers");
        out.put("actual", "3");
        out.put("expected", "4");
        return out;
    }

    private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        out.put(key, value);
        return out;
    }

    private final Telemetry telemetry = new Telemetry();
    private final List<FeedbackReport> reports = new ArrayList<>();

    @AfterEach
    void close() {
        telemetry.close();
    }

    private ServerCore core(McpConfig.FeedbackBuilder feedback, List<String> tools, McpConfig.Builder config) {
        McpConfig built = config
                .feedback(feedback.onFeedback(reports::add).build())
                .build();
        ServerRegistry registry = tools == null ? null : new ServerRegistry(() -> tools, null, null);
        return new ServerCore(built, registry, telemetry.options());
    }

    private ServerCore core() {
        return core(McpConfig.FeedbackConfig.builder(), null, McpConfig.builder());
    }

    private ServerCore core(List<String> tools) {
        return core(McpConfig.FeedbackConfig.builder(), tools, McpConfig.builder());
    }

    private FeedbackReport onlyReport() {
        assertEquals(1, reports.size(), "expected one report");
        return reports.get(0);
    }

    private <T> T inRequest(ServerCore core, Supplier<T> body) {
        InboundMessage inbound = core.receive(request(), TransportInfo.stdio(null));
        try (Scope ignored = inbound.context().makeCurrent()) {
            return body.get();
        } finally {
            inbound.complete(Map.of("jsonrpc", "2.0", "id", 7L, "result", Map.of("content", List.of())));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> replyBody(Map<String, Object> result) {
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        return (Map<String, Object>) Json.parse((String) content.get(0).get("text"));
    }

    @Test
    void recordFeedbackGivesTheReplyOfADirectCall() {
        ServerCore core = core();
        Map<String, Object> result = core.recordFeedback("report_bug", report(), null);
        assertNull(result.get("isError"));
        Map<String, Object> body = replyBody(result);
        assertEquals(onlyReport().id(), body.get("report_id"));
        assertTrue(((String) body.get("message")).startsWith("Thank you."));
    }

    @Test
    void recordFeedbackInsideARequestNamesItsClientAndJoinsItsTrace() {
        ServerCore core = core();
        inRequest(core, () -> core.recordFeedback("report_bug", report(), null));
        FeedbackReport report = onlyReport();
        assertEquals("agent", report.client());
        assertEquals(telemetry.span("tools/call call_tool").getTraceId(), report.traceId());
        SpanData helper = telemetry.span("execute_tool report_bug");
        assertEquals(telemetry.span("tools/call call_tool").getSpanId(), helper.getParentSpanId());
    }

    @Test
    void anExplicitClientWinsInsideARequest() {
        ServerCore core = core();
        inRequest(core, () -> core.recordFeedback("report_bug", report(), "other-agent"));
        assertEquals("other-agent", onlyReport().client());
    }

    @Test
    void recordFeedbackInsideARequestTakesItsDomainAttributes() {
        ServerCore core = core(
                McpConfig.FeedbackConfig.builder(),
                null,
                McpConfig.builder()
                        .attributesProvider(r -> Map.of("example.tenant", "acme"))
                        .metricAttributes(List.of("example.tenant")));
        inRequest(core, () -> core.recordFeedback("report_bug", report(), null));
        assertEquals(Map.of("example.tenant", "acme"), onlyReport().attributes());
        List<Map<String, Object>> points = telemetry.points(Semconv.METRIC_GEN_AI_FEEDBACK_REPORTS);
        assertEquals(1, points.size());
        assertEquals("acme", points.get(0).get("example.tenant"));
    }

    @Test
    void theFeedbackHelperSpanCarriesTheReportAndTheReply() {
        ServerCore core = core();
        core.recordFeedback("report_bug", report(), null);
        SpanData span = telemetry.span("execute_tool report_bug");
        assertEquals("wrong sum", span.getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_FEEDBACK_SUMMARY)));
        assertEquals(1, span.getEvents().size());
        assertEquals(Semconv.EVENT_GEN_AI_FEEDBACK, span.getEvents().get(0).getName());
        assertNotNull(span.getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_TOOL_CALL_RESULT)));
    }

    @Test
    void recordFeedbackOutsideARequestRunsTheProvider() {
        List<ProviderRequest> seen = new ArrayList<>();
        ServerCore core = core(
                McpConfig.FeedbackConfig.builder(),
                null,
                McpConfig.builder().attributesProvider(r -> {
                    seen.add(r);
                    return Map.of("example.tenant", "acme");
                }));
        core.recordFeedback("report_bug", report(), "agent");
        assertEquals(1, seen.size());
        assertEquals("tools/call", seen.get(0).method());
        assertEquals("report_bug", seen.get(0).toolName());
        assertEquals("agent", seen.get(0).clientName());
        assertEquals("", onlyReport().traceId());
        assertEquals(Map.of("example.tenant", "acme"), onlyReport().attributes());
    }

    @Test
    void anEmptyBugReportIsAcceptedNotRefused() {
        ServerCore core = core();
        Map<String, Object> result =
                core.recordFeedback("report_bug", Map.of("tool_name", "none", "summary", "nothing", "goal", "g"), null);
        assertNull(result.get("isError"));
        assertEquals("empty", onlyReport().category());
        assertEquals("", onlyReport().toolName());
        assertEquals("", onlyReport().actual());
        String message = (String) replyBody(result).get("message");
        assertTrue(message.startsWith("This report names no tool and no problem"));
        assertTrue(message.contains("Call report_bug only when a tool failed you"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"placeholder", "noop", "tbd", "ECONNREFUSED", "Not applicable"})
    void aOneWordOrNoneLikeActualWithNoToolIsEmpty(String actual) {
        ServerCore core = core();
        core.recordFeedback(
                "report_bug", Map.of("tool_name", "none", "summary", "s", "goal", "g", "actual", actual), null);
        assertEquals("empty", onlyReport().category());
    }

    @Test
    void aSentenceInActualWithNoToolIsARealReport() {
        ServerCore core = core();
        core.recordFeedback(
                "report_bug",
                Map.of("tool_name", "none", "summary", "s", "goal", "g", "actual", "no tool could list the hosts"),
                null);
        assertEquals("error", onlyReport().category());
    }

    @Test
    void aOneWordActualWithANamedToolIsARealReport() {
        ServerCore core = core(List.of("add"));
        core.recordFeedback("report_bug", with(report(), "actual", "timeout"), null);
        assertEquals("error", onlyReport().category());
        assertEquals("add", onlyReport().toolName());
    }

    @Test
    void theEmptyReplyIsConfigurableAndFillsTheToolSlot() {
        ServerCore core = core(
                McpConfig.FeedbackConfig.builder()
                        .reportBug("file_bug")
                        .emptyReportMessage("No problem here; {tool} is for failures."),
                null,
                McpConfig.builder());
        Map<String, Object> empty =
                core.recordFeedback("file_bug", Map.of("tool_name", "none", "summary", "nothing", "goal", "g"), null);
        Map<String, Object> real = core.recordFeedback("file_bug", report(), null);
        assertEquals("No problem here; file_bug is for failures.", replyBody(empty).get("message"));
        assertTrue(((String) replyBody(real).get("message")).startsWith("Thank you."));
    }

    @Test
    void anAgentCannotSetTheEmptyCategoryOnARealProblem() {
        ServerCore core = core();
        core.recordFeedback("report_bug", with(report(), "category", "empty"), null);
        assertEquals("other", onlyReport().category());
    }

    @Test
    void anUnregisteredNoneLikeToolNameMeansNoTool() {
        ServerCore core = core(List.of("add"));
        Map<String, Object> args = with(with(report(), "tool_name", "n/a"), "actual", "the sum was wrong");
        core.recordFeedback("report_bug", args, null);
        assertEquals("", onlyReport().toolName());
        assertEquals("error", onlyReport().category());
    }

    @Test
    void aRegisteredToolNamedLikeNoneKeepsItsName() {
        ServerCore core = core(List.of("na"));
        core.recordFeedback("report_bug", with(report(), "tool_name", "na"), null);
        assertEquals("na", onlyReport().toolName());
    }

    @Test
    void recordFeedbackRefusesAReportWithoutItsRequiredFields() {
        ServerCore core = core();
        Map<String, Object> result = core.recordFeedback("report_bug", Map.of("summary", "s"), null);
        assertEquals(true, result.get("isError"));
        assertTrue(reports.isEmpty());
        assertTrue(telemetry.spans().isEmpty());
    }

    @Test
    void recordFeedbackRejectsAToolThatIsNotAFeedbackTool() {
        ServerCore core = core();
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> core.recordFeedback("add", report(), null));
        assertTrue(error.getMessage().contains("not a feedback tool"));
    }

    @Test
    void setIntentReachesTheRequestSpanAndTheHelperSpans() {
        ServerCore core = core();
        assertFalse(core.setIntent("too early"));
        InboundMessage inbound = inRequest(core, () -> {
            assertTrue(core.setIntent("sum the invoice lines"));
            core.toolSpan("add", Map.of("a", 1), run -> null);
            return InboundMessage.current();
        });
        assertNotNull(inbound);
        for (String name : List.of("tools/call call_tool", "execute_tool add")) {
            assertEquals(
                    "sum the invoice lines",
                    telemetry.span(name).getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_TOOL_CALL_INTENT)),
                    name);
        }
    }

    @Test
    void setIntentIsCutToTheContentLimit() {
        ServerCore core = core(McpConfig.FeedbackConfig.builder(), null, McpConfig.builder().maxContentChars(10));
        inRequest(core, () -> {
            core.setIntent("x".repeat(25));
            return core.toolSpan("add", Map.of("a", 1), run -> null);
        });
        for (String name : List.of("tools/call call_tool", "execute_tool add")) {
            assertEquals(
                    "x".repeat(10),
                    telemetry.span(name).getAttributes().get(AttributeKey.stringKey(Semconv.GEN_AI_TOOL_CALL_INTENT)));
        }
    }

    @Test
    void setErrorMarksTheHelperSpanFailed() {
        ServerCore core = core();
        core.toolSpan("add", Map.of("a", 1), run -> {
            run.setError("TypeError", "a is not a number");
            return null;
        });
        SpanData span = telemetry.span("execute_tool add");
        assertEquals("TypeError", span.getAttributes().get(AttributeKey.stringKey(Semconv.ERROR_TYPE)));
        assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
        assertEquals("a is not a number", span.getStatus().getDescription());
    }

    @Test
    void anExceptionInTheHelperNamesItsClassAndGoesOn() {
        ServerCore core = core();
        assertThrows(
                IllegalStateException.class,
                () -> core.toolSpan("add", Map.of(), run -> {
                    throw new IllegalStateException("broken");
                }));
        SpanData span = telemetry.span("execute_tool add");
        assertEquals("IllegalStateException", span.getAttributes().get(AttributeKey.stringKey(Semconv.ERROR_TYPE)));
        assertEquals("broken", span.getStatus().getDescription());
    }

    @Test
    void aCheckedExceptionGoesOnToTheCaller() {
        ServerCore core = core();
        assertThrows(
                java.io.IOException.class,
                () -> core.toolSpan("add", Map.of(), run -> {
                    throw new java.io.IOException("no route");
                }));
        assertEquals(
                "IOException",
                telemetry.span("execute_tool add").getAttributes().get(AttributeKey.stringKey(Semconv.ERROR_TYPE)));
    }

    @Test
    void aFutureKeepsTheHelperSpanOpenUntilItCompletes() {
        ServerCore core = core();
        CompletableFuture<String> future = new CompletableFuture<>();
        core.toolSpan("add", Map.of(), run -> future);
        assertTrue(telemetry.spans().isEmpty());
        future.completeExceptionally(new IllegalArgumentException("bad"));
        SpanData span = telemetry.span("execute_tool add");
        assertEquals("IllegalArgumentException", span.getAttributes().get(AttributeKey.stringKey(Semconv.ERROR_TYPE)));
    }

    @Test
    void theSemconvClassNamesTheAttributes() {
        assertEquals("gen_ai.tool.call.intent", Semconv.GEN_AI_TOOL_CALL_INTENT);
        assertEquals("_OTHER", Semconv.TOOL_ERROR);
        assertEquals("notifications/cancelled", Semconv.METHOD_CANCELLED);
        assertTrue(Semconv.PROPOSED.contains(Semconv.EVENT_GEN_AI_FEEDBACK));
        assertTrue(Semconv.PROPOSED_SIGNALS.contains(Semconv.EVENT_GEN_AI_FEEDBACK));
    }
}
