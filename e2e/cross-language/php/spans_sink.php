<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

/*
 * One line of JSON per finished span, in the file named by `E2E_SPANS`.
 *
 * The harness reads the files of both processes of a pairing, so each
 * language writes the same record shape. The import of the OpenTelemetry SDK
 * stays here: the server and the client scripts show only the SDK call.
 */

namespace E2e;

use OpenTelemetry\API\Baggage\Propagation\BaggagePropagator;
use OpenTelemetry\API\Trace\Propagation\TraceContextPropagator;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\Propagation\MultiTextMapPropagator;
use OpenTelemetry\SDK\Common\Future\CancellationInterface;
use OpenTelemetry\SDK\Common\Future\CompletedFuture;
use OpenTelemetry\SDK\Common\Future\FutureInterface;
use OpenTelemetry\SDK\Trace\SpanDataInterface;
use OpenTelemetry\SDK\Trace\SpanExporterInterface;
use OpenTelemetry\SDK\Trace\SpanProcessor\SimpleSpanProcessor;
use OpenTelemetry\SDK\Trace\TracerProvider;
use Oodle\Sdk\Mcp\CoreOptions;

final class JsonLinesExporter implements SpanExporterInterface
{
    public function __construct(private readonly string $path)
    {
    }

    public function export(iterable $batch, ?CancellationInterface $cancellation = null): FutureInterface
    {
        $lines = '';
        foreach ($batch as $span) {
            if ($span instanceof SpanDataInterface) {
                $lines .= json_encode(self::record($span), \JSON_UNESCAPED_SLASHES)."\n";
            }
        }
        file_put_contents($this->path, $lines, \FILE_APPEND | \LOCK_EX);

        return new CompletedFuture(true);
    }

    public function shutdown(?CancellationInterface $cancellation = null): bool
    {
        return true;
    }

    public function forceFlush(?CancellationInterface $cancellation = null): bool
    {
        return true;
    }

    /** @return array<string, mixed> */
    private static function record(SpanDataInterface $span): array
    {
        $kinds = [
            SpanKind::KIND_INTERNAL => 'INTERNAL',
            SpanKind::KIND_SERVER => 'SERVER',
            SpanKind::KIND_CLIENT => 'CLIENT',
            SpanKind::KIND_PRODUCER => 'PRODUCER',
            SpanKind::KIND_CONSUMER => 'CONSUMER',
        ];
        $parent = $span->getParentContext();
        $links = [];
        foreach ($span->getLinks() as $link) {
            $links[] = ['trace_id' => $link->getSpanContext()->getTraceId(), 'span_id' => $link->getSpanContext()->getSpanId()];
        }

        return [
            'name' => $span->getName(),
            'kind' => $kinds[$span->getKind()] ?? 'INTERNAL',
            'trace_id' => $span->getTraceId(),
            'span_id' => $span->getSpanId(),
            'parent_span_id' => $parent->isValid() ? $parent->getSpanId() : null,
            'attributes' => (object) $span->getAttributes()->toArray(),
            'status' => strtoupper($span->getStatus()->getCode()),
            'links' => $links,
        ];
    }
}

/**
 * The tracer provider of this process, writing to `E2E_SPANS`, and the
 * options that give it and W3C propagation to the SDK.
 *
 * @return array{TracerProvider, CoreOptions}
 */
function setupTelemetry(): array
{
    $path = getenv('E2E_SPANS');
    if (!\is_string($path) || '' === $path) {
        throw new \RuntimeException('E2E_SPANS is not set');
    }
    $provider = new TracerProvider(new SimpleSpanProcessor(new JsonLinesExporter($path)));
    $propagator = new MultiTextMapPropagator([TraceContextPropagator::getInstance(), BaggagePropagator::getInstance()]);

    return [$provider, CoreOptions::of($provider, null, $propagator)];
}
