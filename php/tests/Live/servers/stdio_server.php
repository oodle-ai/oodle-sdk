<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

/*
 * An instrumented MCP server over stdio for the client tests. It writes its
 * spans to the file named by OODLE_TEST_SPANS.
 */

require dirname(__DIR__, 3).'/vendor/autoload.php';

use Mcp\Server\Server;
use Mcp\Server\Transport\StdioTransport;
use Oodle\Sdk\Mcp\CoreOptions;
use Oodle\Sdk\Mcp\OodleMcp;
use Oodle\Sdk\Tests\Support\JsonLinesExporter;
use OpenTelemetry\API\Baggage\Propagation\BaggagePropagator;
use OpenTelemetry\API\Trace\Propagation\TraceContextPropagator;
use OpenTelemetry\Context\Propagation\MultiTextMapPropagator;
use OpenTelemetry\SDK\Trace\SpanProcessor\SimpleSpanProcessor;
use OpenTelemetry\SDK\Trace\TracerProvider;

$provider = new TracerProvider(new SimpleSpanProcessor(new JsonLinesExporter((string) getenv('OODLE_TEST_SPANS'))));
$propagator = new MultiTextMapPropagator([TraceContextPropagator::getInstance(), BaggagePropagator::getInstance()]);

$builder = Server::builder()
    ->setServerInfo('stdio-test', '1.0.0')
    ->addTool(static fn (int $a, int $b): int => $a + $b, 'add', description: 'Add two numbers.');
OodleMcp::instrument($builder, options: CoreOptions::of($provider, null, $propagator));
try {
    $builder->build()->run(new StdioTransport());
} finally {
    $provider->shutdown();
}
