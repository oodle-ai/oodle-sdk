<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Support;

use OpenTelemetry\SDK\Common\Future\CancellationInterface;
use OpenTelemetry\SDK\Common\Future\CompletedFuture;
use OpenTelemetry\SDK\Common\Future\FutureInterface;
use OpenTelemetry\SDK\Trace\SpanExporterInterface;

/** Writes one line of JSON per finished span, for a server in another process. */
final class JsonLinesExporter implements SpanExporterInterface
{
    public function __construct(private readonly string $path)
    {
    }

    public function export(iterable $batch, ?CancellationInterface $cancellation = null): FutureInterface
    {
        $lines = '';
        foreach ($batch as $span) {
            $parent = $span->getParentContext();
            $lines .= json_encode([
                'name' => $span->getName(),
                'kind' => $span->getKind(),
                'trace_id' => $span->getTraceId(),
                'span_id' => $span->getSpanId(),
                'parent_span_id' => $parent->isValid() ? $parent->getSpanId() : null,
                'links' => \count($span->getLinks()),
                'attributes' => (object) $span->getAttributes()->toArray(),
            ], \JSON_UNESCAPED_SLASHES)."\n";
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

    /**
     * @return list<array{name: string, kind: int, trace_id: string, span_id: string, parent_span_id: ?string, links: int, attributes: array<string, mixed>}>
     */
    public static function read(string $path): array
    {
        $out = [];
        $text = is_file($path) ? file_get_contents($path) : '';
        foreach (explode("\n", false === $text ? '' : $text) as $line) {
            if ('' !== trim($line)) {
                /** @var array{name: string, kind: int, trace_id: string, span_id: string, parent_span_id: ?string, links: int, attributes: array<string, mixed>} $record */
                $record = json_decode($line, true, 512, \JSON_THROW_ON_ERROR);
                $out[] = $record;
            }
        }

        return $out;
    }
}
