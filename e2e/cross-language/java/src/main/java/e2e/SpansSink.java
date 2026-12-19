// SPDX-License-Identifier: Apache-2.0
package e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One line of JSON per finished span, in the file named by {@code E2E_SPANS}. The record is the
 * one of spans_sink.py and spans_sink.mjs: the harness reads the files of both processes.
 */
final class SpansSink implements SpanExporter {
    private static final ObjectMapper JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private final Path path;

    private SpansSink(Path path) {
        this.path = path;
    }

    /** The OpenTelemetry of this process, writing to {@code E2E_SPANS}; W3C propagation. */
    static OpenTelemetrySdk setupTelemetry() {
        SdkTracerProvider tracers = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new SpansSink(Path.of(System.getenv("E2E_SPANS")))))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracers)
                .setPropagators(ContextPropagators.create(TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())))
                .buildAndRegisterGlobal();
        Runtime.getRuntime().addShutdownHook(new Thread(sdk::close));
        return sdk;
    }

    @Override
    public synchronized CompletableResultCode export(Collection<SpanData> spans) {
        StringBuilder lines = new StringBuilder();
        for (SpanData span : spans) {
            try {
                lines.append(JSON.writeValueAsString(record(span))).append('\n');
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        try {
            Files.writeString(
                    path, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            return CompletableResultCode.ofFailure();
        }
        return CompletableResultCode.ofSuccess();
    }

    private static Map<String, Object> record(SpanData span) {
        Map<String, Object> attributes = new TreeMap<>();
        span.getAttributes().forEach((AttributeKey<?> key, Object value) -> attributes.put(key.getKey(), value));
        List<Map<String, String>> links = new ArrayList<>();
        span.getLinks()
                .forEach(link -> links.add(Map.of(
                        "trace_id", link.getSpanContext().getTraceId(),
                        "span_id", link.getSpanContext().getSpanId())));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", span.getName());
        out.put("kind", span.getKind().name());
        out.put("trace_id", span.getTraceId());
        out.put("span_id", span.getSpanId());
        out.put("parent_span_id", span.getParentSpanContext().isValid() ? span.getParentSpanId() : null);
        out.put("attributes", attributes);
        out.put("status", span.getStatus().getStatusCode().name());
        out.put("links", links);
        return out;
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }
}
