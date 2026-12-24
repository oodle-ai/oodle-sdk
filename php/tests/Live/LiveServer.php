<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Live;

use Mcp\Server\Builder;
use Mcp\Server\Exception\ToolCallException;
use Mcp\Server\RequestContext;
use Mcp\Server\Server;
use Mcp\Server\Transport\StreamableHttpTransport;
use Nyholm\Psr7\Factory\Psr17Factory;
use Nyholm\Psr7\ServerRequest;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Mcp\Ctx;
use Oodle\Sdk\Mcp\Hooks\ServerHook;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\OodleMcp;
use Oodle\Sdk\Tests\Support\Telemetry;
use OpenTelemetry\API\Baggage\Baggage;
use OpenTelemetry\API\Trace\Span;

/**
 * A real MCP PHP SDK server, instrumented, that answers streamable HTTP
 * requests in this process: each request is a PSR-7 request given to a new
 * transport, as a web server gives it.
 */
final class LiveServer
{
    public const TRACE_META = '0af7651916cd43dd8448eb211c80319c';
    public const SPAN_META = 'b7ad6b7169203331';
    public const TRACE_HTTP = '7d1c3e0a9b4f4d2e8a6c5b7e9f0a1b2c';
    public const SPAN_HTTP = '1a2b3c4d5e6f7081';
    public const SPAN_HTTP_2 = '2b3c4d5e6f708192';

    public readonly Telemetry $telemetry;
    public readonly ServerHook $hook;
    public readonly Server $server;
    public ?string $sessionId = null;

    /** @var list<array<string, mixed>> what each tool handler saw */
    public array $seen = [];

    private readonly Psr17Factory $factory;

    public function __construct(?McpConfig $config = null, ?Builder $builder = null, bool $sessions = false, ?Telemetry $telemetry = null, ?\Closure $configure = null)
    {
        $this->telemetry = $telemetry ?? new Telemetry();
        $this->factory = new Psr17Factory();
        $builder ??= Server::builder();
        $builder->setServerInfo('live', '1.0.0');
        if ($sessions) {
            $builder->setSession();
        }
        $tracer = $this->telemetry->tracerProvider->getTracer('live-handler');
        $builder->addTool(function (string $city) use ($tracer): string {
            $child = $tracer->spanBuilder('handler child')->startSpan();
            $child->end();
            $current = Span::getCurrent()->getContext();
            $this->seen[] = [
                'tool' => 'weather',
                'arguments' => ['city' => $city],
                'trace_id' => $current->getTraceId(),
                'span_id' => $current->getSpanId(),
                'child_parent' => $child instanceof \OpenTelemetry\SDK\Trace\ReadableSpanInterface ? $child->getParentContext()->getSpanId() : null,
                'baggage' => Baggage::getCurrent()->getValue('userId'),
            ];

            return 'sunny in '.$city;
        }, 'weather', description: 'The weather of a city.');
        $builder->addTool(static function (): string {
            throw new ToolCallException('the upstream service is down');
        }, 'broken', description: 'A tool that fails.');
        $builder->addTool(function (RequestContext $context): string {
            $before = Span::getCurrent()->getContext()->getSpanId();
            // The notification suspends the handler fiber; the span must stay
            // current in it, and must not leak out of it.
            $context->getClientGateway()->progress(0.5, 1.0, 'half way');
            $this->seen[] = [
                'tool' => 'progress',
                'before' => $before,
                'after' => Span::getCurrent()->getContext()->getSpanId(),
            ];

            return 'done';
        }, 'progress', description: 'A tool that reports progress.');
        if (null !== $configure) {
            $configure($builder);
        }
        $this->hook = OodleMcp::instrument($builder, $config, $this->telemetry->options());
        $this->server = $builder->build();
    }

    /**
     * Post one JSON-RPC message; give the JSON-RPC messages of the answer (one
     * for a JSON answer, more for a stream) and the HTTP status.
     *
     * @param array<string, mixed>  $message
     * @param array<string, string> $headers
     *
     * @return array{status: int, messages: list<\stdClass>}
     */
    public function post(array $message, array $headers = [], string $peer = '10.0.0.9'): array
    {
        $headers = [
            'Content-Type' => 'application/json',
            'Accept' => 'application/json, text/event-stream',
            'User-Agent' => 'live-client/2.0 (php)',
            ...(null === $this->sessionId ? [] : ['Mcp-Session-Id' => $this->sessionId]),
            ...$headers,
        ];
        $request = new ServerRequest('POST', 'http://localhost/mcp', $headers, Json::dumps(self::toJson($message)), '1.1', ['REMOTE_ADDR' => $peer]);
        $this->hook->setHttpRequest($request);
        try {
            $response = $this->server->run(new StreamableHttpTransport($request, $this->factory, $this->factory));
        } finally {
            $this->hook->setHttpRequest(null);
        }
        $session = $response->getHeaderLine('Mcp-Session-Id');
        if ('' !== $session) {
            $this->sessionId = $session;
        }
        // A streamed answer gives its frames one by one.
        $stream = $response->getBody();
        $chunks = $stream instanceof \Mcp\Server\Transport\CallbackStream ? $stream->chunks() : null;
        $body = null === $chunks ? (string) $stream : implode('', iterator_to_array($chunks, false));
        $messages = [];
        if (str_contains($response->getHeaderLine('Content-Type'), 'text/event-stream')) {
            foreach (explode("\n", $body) as $line) {
                if (str_starts_with($line, 'data:')) {
                    $decoded = Json::parse(trim(substr($line, 5)));
                    if ($decoded instanceof \stdClass) {
                        $messages[] = $decoded;
                    }
                }
            }
        } elseif ('' !== trim($body)) {
            $decoded = Json::parse($body);
            if ($decoded instanceof \stdClass) {
                $messages[] = $decoded;
            }
        }

        return ['status' => $response->getStatusCode(), 'messages' => $messages];
    }

    /**
     * The reply to one request: the last message of the answer.
     *
     * @param array<string, mixed>  $message
     * @param array<string, string> $headers
     */
    public function call(array $message, array $headers = []): \stdClass
    {
        $answer = $this->post($message, $headers);
        $last = $answer['messages'][\count($answer['messages']) - 1] ?? null;
        if (null === $last) {
            throw new \RuntimeException('no reply, HTTP '.$answer['status']);
        }

        return $last;
    }

    public function initialize(string $clientName = 'live-agent'): \stdClass
    {
        $reply = $this->call([
            'jsonrpc' => '2.0',
            'id' => 0,
            'method' => 'initialize',
            'params' => [
                'protocolVersion' => '2025-11-25',
                'capabilities' => new \stdClass(),
                'clientInfo' => ['name' => $clientName, 'version' => '3.1'],
            ],
        ]);
        $this->post(['jsonrpc' => '2.0', 'method' => 'notifications/initialized'], ['Mcp-Protocol-Version' => '2025-11-25']);

        return $reply;
    }

    /**
     * @param array<string, mixed>  $arguments
     * @param array<string, mixed>  $meta
     * @param array<string, string> $headers
     */
    public function callTool(int $id, string $name, array $arguments, array $meta = [], array $headers = []): \stdClass
    {
        $params = ['name' => $name, 'arguments' => (object) $arguments];
        if ([] !== $meta) {
            $params['_meta'] = $meta;
        }

        return $this->call(['jsonrpc' => '2.0', 'id' => $id, 'method' => 'tools/call', 'params' => $params], ['Mcp-Protocol-Version' => '2025-11-25', ...$headers]);
    }

    public static function traceparent(string $trace, string $span, string $flags = '01'): string
    {
        return '00-'.$trace.'-'.$span.'-'.$flags;
    }

    /** The context outside every handler: nothing the server attached may stay. */
    public static function outsideSpanId(): string
    {
        return Span::fromContext(Ctx::current())->getContext()->getSpanId();
    }

    private static function toJson(mixed $value): mixed
    {
        if (\is_array($value) && !array_is_list($value)) {
            $out = new \stdClass();
            foreach ($value as $key => $item) {
                $out->{(string) $key} = self::toJson($item);
            }

            return $out;
        }
        if (\is_array($value)) {
            return array_map(self::toJson(...), $value);
        }

        return $value;
    }
}
