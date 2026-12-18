// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** An OpenTelemetry SDK that keeps its spans and metrics in memory, for the tests. */
final class Telemetry implements AutoCloseable {

    final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    final InMemoryMetricReader reader = InMemoryMetricReader.create();
    final OpenTelemetrySdk sdk;

    Telemetry() {
        this(Resource.create(Attributes.of(AttributeKey.stringKey("service.instance.id"), "test")));
    }

    Telemetry(Resource resource) {
        this(
                resource,
                TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance()));
    }

    Telemetry(Resource resource, TextMapPropagator propagator) {
        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .setSampler(Sampler.parentBased(Sampler.alwaysOn()))
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                        .build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .registerMetricReader(reader)
                        .setResource(resource)
                        .build())
                .setPropagators(ContextPropagators.create(propagator))
                .build();
    }

    CoreOptions options() {
        return CoreOptions.of(sdk);
    }

    List<SpanData> spans() {
        return exporter.getFinishedSpanItems();
    }

    SpanData span(String name) {
        return spans().stream()
                .filter(s -> s.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no span " + name + " in "
                        + spans().stream().map(SpanData::getName).toList()));
    }

    /** The attributes of every point of one instrument. */
    List<Map<String, Object>> points(String name) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MetricData metric : reader.collectAllMetrics()) {
            if (!metric.getName().equals(name)) {
                continue;
            }
            metric.getData().getPoints().forEach(p -> out.add(Harness.attributesOf(p.getAttributes())));
        }
        return out;
    }

    @Override
    public void close() {
        sdk.getSdkTracerProvider().close();
        sdk.getSdkMeterProvider().close();
    }
}
