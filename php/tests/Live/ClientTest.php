<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Live;

use Mcp\Client\Client;
use Mcp\Client\State\ClientStateInterface;
use Mcp\Client\Transport\StdioTransport;
use Mcp\Client\Transport\TransportInterface;
use Mcp\Schema\Enum\ProtocolVersion;
use Mcp\Schema\JsonRpc\Error;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Mcp\OodleMcp;
use Oodle\Sdk\Tests\Support\JsonLinesExporter;
use Oodle\Sdk\Tests\Support\Telemetry;
use OpenTelemetry\API\Baggage\Baggage;
use OpenTelemetry\API\Trace\Span;
use OpenTelemetry\API\Trace\SpanContext;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\Context;
use OpenTelemetry\Context\ContextInterface;
use OpenTelemetry\Context\Propagation\PropagationGetterInterface;
use OpenTelemetry\Context\Propagation\PropagationSetterInterface;
use OpenTelemetry\Context\Propagation\TextMapPropagatorInterface;
use OpenTelemetry\SDK\Trace\SpanDataInterface;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * The client hook on a real MCP PHP SDK client: over stdio with a server in
 * another process, and over a recording transport for the wire form.
 */
final class ClientTest extends TestCase
{
    private string $spansFile;

    protected function setUp(): void
    {
        $this->spansFile = tempnam(sys_get_temp_dir(), 'oodle-spans-').'.jsonl';
    }

    protected function tearDown(): void
    {
        @unlink($this->spansFile);
    }

    private function stdioTransport(): StdioTransport
    {
        $env = getenv();
        $env['OODLE_TEST_SPANS'] = $this->spansFile;

        return new StdioTransport(\PHP_BINARY, [__DIR__.'/servers/stdio_server.php'], env: $env);
    }

    /**
     * @return iterable<string, array{ProtocolVersion}>
     */
    public static function versions(): iterable
    {
        yield 'initialize handshake' => [ProtocolVersion::V2025_11_25];
        yield '2026-07-28' => [ProtocolVersion::V2026_07_28];
    }

    #[DataProvider('versions')]
    public function testOneTraceOverStdio(ProtocolVersion $version): void
    {
        // P8, and P9 inside one language.
        $telemetry = new Telemetry();
        $client = Client::builder()->setClientInfo('stdio-test-client', '1.0')->setProtocolVersion($version)->build();
        $client->connect(OodleMcp::instrumentClient($this->stdioTransport(), options: $telemetry->options()));
        $client->listTools();
        $caller = $telemetry->tracerProvider->getTracer('test')->spanBuilder('caller')->startSpan();
        $scope = $caller->activate();
        try {
            $result = $client->callTool('add', ['a' => 2, 'b' => 3, 'intent' => 'add two numbers']);
        } finally {
            $scope->detach();
            $caller->end();
        }
        $client->disconnect();

        self::assertSame('5', $result->content[0]->text ?? null);
        $call = null;
        foreach ($telemetry->finishedSpans() as $span) {
            if ('tools/call add' === $span->getName()) {
                $call = $span;
            }
        }
        self::assertInstanceOf(SpanDataInterface::class, $call);
        self::assertSame(SpanKind::KIND_CLIENT, $call->getKind());
        self::assertSame($caller->getContext()->getSpanId(), $call->getParentSpanId());
        self::assertSame('pipe', $call->getAttributes()->get('network.transport'));
        self::assertSame($version->value, $call->getAttributes()->get('mcp.protocol.version'));
        self::assertNull($call->getAttributes()->get('gen_ai.tool.call.intent'));

        $served = array_values(array_filter(JsonLinesExporter::read($this->spansFile), static fn (array $s): bool => 'tools/call add' === $s['name']));
        self::assertCount(1, $served);
        self::assertSame($call->getTraceId(), $served[0]['trace_id']);
        self::assertSame($call->getSpanId(), $served[0]['parent_span_id']);
        self::assertSame(0, $served[0]['links']);
        self::assertSame('pipe', $served[0]['attributes']['network.transport']);
        self::assertSame('add two numbers', $served[0]['attributes']['gen_ai.tool.call.intent']);
        self::assertSame('stdio-test-client', $served[0]['attributes']['mcp.client.name']);

        $points = $telemetry->metricPoints();
        self::assertCount(1, $points['mcp.client.session.duration']);
        // The client learned the tools of the server from its listing.
        foreach ($points['mcp.client.operation.duration'] as $point) {
            if ('tools/call' === $point['attributes']['mcp.method.name']) {
                self::assertSame('add', $point['attributes']['gen_ai.tool.name']);
            }
        }
    }

    public function testARequestWithoutContextStartsANewRootOverStdio(): void
    {
        // P8: an uninstrumented client sends no _meta.
        $client = Client::builder()->setProtocolVersion(ProtocolVersion::V2025_11_25)->build();
        $client->connect($this->stdioTransport());
        $client->callTool('add', ['a' => 1, 'b' => 1]);
        $client->disconnect();
        $served = array_values(array_filter(JsonLinesExporter::read($this->spansFile), static fn (array $s): bool => 'tools/call add' === $s['name']));

        self::assertCount(1, $served);
        self::assertNull($served[0]['parent_span_id']);
        self::assertSame(0, $served[0]['links']);
    }

    public function testTheClientOverwritesAStaleTraceparent(): void
    {
        // P1
        $telemetry = new Telemetry();
        $inner = new RecordingTransport();
        $transport = OodleMcp::instrumentClient($inner, options: $telemetry->options());
        $parent = $telemetry->tracerProvider->getTracer('test')->spanBuilder('caller')->startSpan();
        $scope = $parent->storeInContext(Context::getCurrent())
            ->withContextValue(Baggage::getBuilder()->set('userId', 'alice')->build())
            ->activate();
        try {
            $transport->send(Json::dumps((object) [
                'jsonrpc' => '2.0',
                'id' => 4,
                'method' => 'tools/call',
                'params' => (object) [
                    'name' => 'add',
                    'arguments' => (object) ['a' => 1],
                    '_meta' => (object) ['x-app' => 'kept', 'traceparent' => '00-11111111111111111111111111111111-2222222222222222-01'],
                ],
            ]));
        } finally {
            $scope->detach();
            $parent->end();
        }
        $wire = Json::parse($inner->sent[0]);
        $meta = Json::get(Json::get($wire, 'params'), '_meta');
        $span = Span::fromContext(Context::getCurrent());

        self::assertSame('kept', Json::get($meta, 'x-app'));
        self::assertSame('userId=alice', Json::get($meta, 'baggage'));
        $traceparent = (string) Json::str(Json::get($meta, 'traceparent'));
        self::assertStringStartsWith('00-'.$parent->getContext()->getTraceId().'-', $traceparent);
        self::assertStringNotContainsString('2222222222222222', $traceparent);
        self::assertFalse($span->getContext()->isValid());
    }

    public function testACustomPropagatorCarriesTheContext(): void
    {
        // P1: a propagator with its own _meta key, read by the server.
        $propagator = new KeyPropagator();
        $clientTelemetry = new Telemetry($propagator);
        $inner = new RecordingTransport();
        $transport = OodleMcp::instrumentClient($inner, options: $clientTelemetry->options());
        $transport->send(Json::dumps((object) [
            'jsonrpc' => '2.0',
            'id' => 1,
            'method' => 'tools/call',
            'params' => (object) ['name' => 'weather', 'arguments' => (object) ['city' => 'Pune']],
        ]));
        $wire = Json::parse($inner->sent[0]);
        $meta = Json::get(Json::get($wire, 'params'), '_meta');
        $clientSpan = [] === $clientTelemetry->finishedSpans() ? null : $clientTelemetry->finishedSpans()[0];

        self::assertIsString(Json::get($meta, 'tp'));
        self::assertNull(Json::get($meta, 'traceparent'));

        $server = new LiveServer(telemetry: new Telemetry($propagator));
        $server->call((array) json_decode((string) $inner->sent[0], true), ['Mcp-Protocol-Version' => '2025-11-25']);
        $served = null;
        foreach ($server->telemetry->finishedSpans() as $span) {
            if ('tools/call weather' === $span->getName()) {
                $served = $span;
            }
        }
        self::assertInstanceOf(SpanDataInterface::class, $served);
        self::assertSame(explode('-', (string) Json::str(Json::get($meta, 'tp')))[1], $served->getParentSpanId());
        self::assertNull($clientSpan, 'the client span ends with its reply');
    }
}

/** A client transport that records what it sends and answers nothing. */
final class RecordingTransport implements TransportInterface
{
    /** @var list<string> */
    public array $sent = [];

    public function connect(): void
    {
    }

    public function send(string $data): void
    {
        $this->sent[] = $data;
    }

    public function runRequest(\Fiber $fiber, ?callable $onProgress = null): Error
    {
        return Error::forInternalError('not used');
    }

    public function close(): void
    {
    }

    public function onInitialize(callable $callback): void
    {
    }

    public function onMessage(callable $callback): void
    {
    }

    public function onError(callable $callback): void
    {
    }

    public function onClose(callable $callback): void
    {
    }

    public function setState(ClientStateInterface $state): void
    {
    }
}

/** A propagator that writes the context under the key `tp`: `<trace id>-<span id>`. */
final class KeyPropagator implements TextMapPropagatorInterface
{
    public function fields(): array
    {
        return ['tp'];
    }

    public function inject(mixed &$carrier, ?PropagationSetterInterface $setter = null, ?ContextInterface $context = null): void
    {
        $spanContext = Span::fromContext($context ?? Context::getCurrent())->getContext();
        if ($spanContext->isValid() && \is_array($carrier)) {
            $carrier['tp'] = $spanContext->getTraceId().'-'.$spanContext->getSpanId();
        }
    }

    public function extract(mixed $carrier, ?PropagationGetterInterface $getter = null, ?ContextInterface $context = null): ContextInterface
    {
        $context ??= Context::getCurrent();
        $value = \is_array($carrier) ? ($carrier['tp'] ?? null) : null;
        if (!\is_string($value) || 1 !== preg_match('/^([0-9a-f]{32})-([0-9a-f]{16})$/', $value, $match)) {
            return $context;
        }

        return $context->withContextValue(Span::wrap(SpanContext::createFromRemoteParent($match[1], $match[2], \OpenTelemetry\API\Trace\TraceFlags::SAMPLED)));
    }
}
