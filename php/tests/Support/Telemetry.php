<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Support;

use Oodle\Sdk\Mcp\CoreOptions;
use OpenTelemetry\API\Baggage\Propagation\BaggagePropagator;
use OpenTelemetry\API\Trace\Propagation\TraceContextPropagator;
use OpenTelemetry\Context\ContextInterface;
use OpenTelemetry\Context\Propagation\MultiTextMapPropagator;
use OpenTelemetry\Context\Propagation\TextMapPropagatorInterface;
use OpenTelemetry\SDK\Common\Attribute\Attributes;
use OpenTelemetry\SDK\Common\Future\CancellationInterface;
use OpenTelemetry\SDK\Metrics\Data\Gauge;
use OpenTelemetry\SDK\Metrics\Data\Histogram;
use OpenTelemetry\SDK\Metrics\Data\Sum;
use OpenTelemetry\SDK\Metrics\MeterProvider;
use OpenTelemetry\SDK\Metrics\MetricExporter\InMemoryExporter as InMemoryMetricExporter;
use OpenTelemetry\SDK\Metrics\MetricReader\ExportingReader;
use OpenTelemetry\SDK\Resource\ResourceInfo;
use OpenTelemetry\SDK\Trace\ReadableSpanInterface;
use OpenTelemetry\SDK\Trace\ReadWriteSpanInterface;
use OpenTelemetry\SDK\Trace\Sampler\AlwaysOnSampler;
use OpenTelemetry\SDK\Trace\Sampler\ParentBased;
use OpenTelemetry\SDK\Trace\SpanDataInterface;
use OpenTelemetry\SDK\Trace\SpanExporter\InMemoryExporter;
use OpenTelemetry\SDK\Trace\SpanProcessor\MultiSpanProcessor;
use OpenTelemetry\SDK\Trace\SpanProcessor\SimpleSpanProcessor;
use OpenTelemetry\SDK\Trace\SpanProcessorInterface;
use OpenTelemetry\SDK\Trace\TracerProvider;

/**
 * An OpenTelemetry SDK for the tests: an in-memory span exporter behind a
 * `ParentBased(ALWAYS_ON)` sampler, an in-memory metric reader and the W3C
 * trace-context and baggage propagators.
 */
final class Telemetry
{
    public readonly InMemoryExporter $spans;
    public readonly TracerProvider $tracerProvider;
    public readonly \OpenTelemetry\SDK\Metrics\MeterProviderInterface $meterProvider;
    public readonly TextMapPropagatorInterface $propagator;
    private readonly InMemoryMetricExporter $metricExporter;
    private readonly ExportingReader $reader;

    /** @var array<string, int> span id => start order */
    private array $starts = [];

    public function __construct(?TextMapPropagatorInterface $propagator = null)
    {
        $this->spans = new InMemoryExporter();
        $starts = &$this->starts;
        $order = new class($starts) implements SpanProcessorInterface {
            /** @var array<string, int> */
            private array $starts;

            /**
             * @param array<string, int> $starts
             */
            public function __construct(array &$starts)
            {
                $this->starts = &$starts;
            }

            public function onStart(ReadWriteSpanInterface $span, ContextInterface $parentContext): void
            {
                $this->starts[$span->getContext()->getSpanId()] = \count($this->starts);
            }

            public function onEnd(ReadableSpanInterface $span): void
            {
            }

            public function forceFlush(?CancellationInterface $cancellation = null): bool
            {
                return true;
            }

            public function shutdown(?CancellationInterface $cancellation = null): bool
            {
                return true;
            }
        };
        $this->tracerProvider = new TracerProvider(
            new MultiSpanProcessor($order, new SimpleSpanProcessor($this->spans)),
            new ParentBased(new AlwaysOnSampler()),
        );
        $this->metricExporter = new InMemoryMetricExporter();
        $this->reader = new ExportingReader($this->metricExporter);
        // The resource names the process, as a deployed SDK's resource should,
        // so the fixture points carry no service.instance.id.
        $this->meterProvider = MeterProvider::builder()
            ->setResource(ResourceInfo::create(Attributes::create(['service.instance.id' => 'fixture'])))
            ->addReader($this->reader)
            ->build();
        $this->propagator = $propagator ?? new MultiTextMapPropagator([
            TraceContextPropagator::getInstance(),
            BaggagePropagator::getInstance(),
        ]);
    }

    public function options(): CoreOptions
    {
        return CoreOptions::of($this->tracerProvider, $this->meterProvider, $this->propagator);
    }

    /**
     * The finished spans in the order they started.
     *
     * @return list<SpanDataInterface>
     */
    public function finishedSpans(): array
    {
        /** @var list<SpanDataInterface> $spans */
        $spans = array_values(array_filter($this->spans->getSpans(), static fn ($s): bool => $s instanceof SpanDataInterface));
        usort($spans, fn (SpanDataInterface $a, SpanDataInterface $b): int => ($this->starts[$a->getSpanId()] ?? 0) <=> ($this->starts[$b->getSpanId()] ?? 0));

        return $spans;
    }

    /**
     * The metric points by instrument name: attributes, count or value, and
     * the histogram sum (null for a counter).
     *
     * @return array<string, list<array{attributes: array<string, mixed>, value: float, sum: ?float}>>
     */
    public function metricPoints(): array
    {
        $this->reader->collect();
        $out = [];
        foreach ($this->metricExporter->collect(true) as $metric) {
            $points = [];
            $data = $metric->data;
            if ($data instanceof Histogram) {
                foreach ($data->dataPoints as $point) {
                    $points[] = ['attributes' => self::attributes($point->attributes->toArray()), 'value' => (float) $point->count, 'sum' => (float) $point->sum];
                }
            } elseif ($data instanceof Sum || $data instanceof Gauge) {
                foreach ($data->dataPoints as $point) {
                    $points[] = ['attributes' => self::attributes($point->attributes->toArray()), 'value' => (float) $point->value, 'sum' => null];
                }
            }
            $out[$metric->name] = [...($out[$metric->name] ?? []), ...$points];
        }

        return $out;
    }

    /**
     * @param array<array-key, mixed> $values
     *
     * @return array<string, mixed>
     */
    private static function attributes(array $values): array
    {
        $out = [];
        foreach ($values as $key => $value) {
            $out[(string) $key] = $value;
        }

        return $out;
    }

    public function shutdown(): void
    {
        $this->tracerProvider->shutdown();
        $this->meterProvider->shutdown();
    }
}
