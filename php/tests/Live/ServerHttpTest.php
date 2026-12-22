<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Live;

use Mcp\Server\Builder;
use Mcp\Server\Fiber\FiberContextInterface;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Mcp\Hooks\Faults;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\OodleMcp;
use Oodle\Sdk\Tests\Support\Telemetry;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\ContextInterface;
use OpenTelemetry\Context\Propagation\PropagationGetterInterface;
use OpenTelemetry\Context\Propagation\PropagationSetterInterface;
use OpenTelemetry\Context\Propagation\TextMapPropagatorInterface;
use OpenTelemetry\SDK\Trace\SpanDataInterface;
use PHPUnit\Framework\TestCase;
use Psr\EventDispatcher\EventDispatcherInterface;

/**
 * The server hook on a real MCP PHP SDK server over streamable HTTP.
 */
final class ServerHttpTest extends TestCase
{
    protected function setUp(): void
    {
        Faults::reset();
    }

    protected function tearDown(): void
    {
        Logging::setSink(null);
    }

    /**
     * @return list<SpanDataInterface>
     */
    private static function serverSpans(LiveServer $live): array
    {
        return array_values(array_filter(
            $live->telemetry->finishedSpans(),
            static fn (SpanDataInterface $s): bool => SpanKind::KIND_SERVER === $s->getKind(),
        ));
    }

    private static function span(LiveServer $live, string $name): SpanDataInterface
    {
        foreach ($live->telemetry->finishedSpans() as $span) {
            if ($span->getName() === $name) {
                return $span;
            }
        }
        self::fail('no span '.$name);
    }

    public function testOneSpanPerRequestAndTheIntentLeavesTheArguments(): void
    {
        $live = new LiveServer();
        $before = LiveServer::outsideSpanId();
        $reply = $live->callTool(1, 'weather', ['city' => 'Pune', 'intent' => 'plan a trip']);

        self::assertSame('sunny in Pune', $reply->result->content[0]->text);
        self::assertSame(['city' => 'Pune'], $live->seen[0]['arguments']);
        $span = self::span($live, 'tools/call weather');
        $attributes = $span->getAttributes()->toArray();
        self::assertSame('plan a trip', $attributes['gen_ai.tool.call.intent']);
        self::assertSame('{"city":"Pune"}', $attributes['gen_ai.tool.call.arguments']);
        self::assertSame('1', $attributes['jsonrpc.request.id']);
        self::assertSame('tcp', $attributes['network.transport']);
        self::assertSame('10.0.0.9', $attributes['client.address']);
        self::assertSame('live-client', $attributes['mcp.client.name']);
        self::assertGreaterThan(0, $attributes['mcp.request.size']);
        self::assertGreaterThan(0, $attributes['mcp.response.size']);
        // P5: nothing the server attached stays after the reply.
        self::assertSame($before, LiveServer::outsideSpanId());
    }

    public function testTheListingGetsTheIntentAndTheFeedbackTools(): void
    {
        $live = new LiveServer();
        $reply = $live->call(['jsonrpc' => '2.0', 'id' => 1, 'method' => 'tools/list'], ['Mcp-Protocol-Version' => '2025-11-25']);
        $tools = [];
        foreach ($reply->result->tools as $tool) {
            $tools[$tool->name] = $tool;
        }

        self::assertSame(['weather', 'broken', 'progress', 'report_bug', 'request_feature'], array_keys($tools));
        self::assertSame('string', $tools['weather']->inputSchema->properties->intent->type);
        self::assertSame(['city'], $tools['weather']->inputSchema->required);
        self::assertObjectNotHasProperty('intent', $tools['report_bug']->inputSchema->properties);
    }

    public function testInitializeAddsTheInstructions(): void
    {
        $live = new LiveServer();
        $reply = $live->initialize();

        self::assertStringContainsString('report them with report_bug', $reply->result->instructions);
    }

    public function testMetaWinsOverHttpAndLinksIt(): void
    {
        // P2
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune'], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_META, LiveServer::SPAN_META)], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_HTTP, LiveServer::SPAN_HTTP)]);
        $span = self::span($live, 'tools/call weather');

        self::assertSame(LiveServer::TRACE_META, $span->getTraceId());
        self::assertSame(LiveServer::SPAN_META, $span->getParentSpanId());
        self::assertCount(1, $span->getLinks());
        self::assertSame(LiveServer::SPAN_HTTP, $span->getLinks()[0]->getSpanContext()->getSpanId());
    }

    public function testTheHttpHeaderIsTheParentWithoutMeta(): void
    {
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune'], [], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_HTTP, LiveServer::SPAN_HTTP)]);
        $span = self::span($live, 'tools/call weather');

        self::assertSame(LiveServer::TRACE_HTTP, $span->getTraceId());
        self::assertSame(LiveServer::SPAN_HTTP, $span->getParentSpanId());
        self::assertCount(0, $span->getLinks());
    }

    public function testEachRequestTakesItsOwnHttpParent(): void
    {
        // P3, on a stateful session.
        $live = new LiveServer(sessions: true);
        $live->initialize('session-agent');
        self::assertNotNull($live->sessionId);
        $live->callTool(1, 'weather', ['city' => 'A'], [], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_HTTP, LiveServer::SPAN_HTTP)]);
        $live->callTool(2, 'weather', ['city' => 'B'], [], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_HTTP, LiveServer::SPAN_HTTP_2)]);
        $live->callTool(3, 'weather', ['city' => 'C']);
        $calls = array_values(array_filter(self::serverSpans($live), static fn (SpanDataInterface $s): bool => 'tools/call weather' === $s->getName()));

        self::assertCount(3, $calls);
        self::assertSame(LiveServer::SPAN_HTTP, $calls[0]->getParentSpanId());
        self::assertSame(LiveServer::SPAN_HTTP_2, $calls[1]->getParentSpanId());
        self::assertFalse($calls[2]->getParentContext()->isValid());
        foreach ($calls as $call) {
            $attributes = $call->getAttributes()->toArray();
            self::assertSame($live->sessionId, $attributes['mcp.session.id']);
            // The session remembers the client of initialize, whatever the User-Agent says.
            self::assertSame('session-agent', $attributes['mcp.client.name']);
            self::assertSame('2025-11-25', $attributes['mcp.protocol.version']);
        }
    }

    public function testHandlerSpansSitUnderTheServerSpan(): void
    {
        // P4
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune']);
        $span = self::span($live, 'tools/call weather');
        $child = self::span($live, 'handler child');

        self::assertSame($span->getSpanId(), $live->seen[0]['span_id']);
        self::assertSame($span->getSpanId(), $child->getParentSpanId());
        self::assertSame($span->getTraceId(), $child->getTraceId());
    }

    public function testTheSpanStaysCurrentAcrossAWaitOnTheClient(): void
    {
        // P5: the handler fiber suspends for the notification and resumes.
        $live = new LiveServer();
        $before = LiveServer::outsideSpanId();
        $answer = $live->post(
            ['jsonrpc' => '2.0', 'id' => 7, 'method' => 'tools/call', 'params' => ['name' => 'progress', 'arguments' => new \stdClass(), '_meta' => ['progressToken' => 'p-1']]],
            ['Mcp-Protocol-Version' => '2025-11-25'],
        );
        $span = self::span($live, 'tools/call progress');
        $seen = $live->seen[0];

        self::assertSame('notifications/progress', $answer['messages'][0]->method);
        self::assertSame('done', $answer['messages'][1]->result->content[0]->text);
        self::assertSame($span->getSpanId(), $seen['before']);
        self::assertSame($span->getSpanId(), $seen['after']);
        self::assertSame($before, LiveServer::outsideSpanId());
    }

    public function testAnInvalidTraceparentFallsBack(): void
    {
        // P6
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune'], ['traceparent' => '00-xyz-abc-01'], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_HTTP, LiveServer::SPAN_HTTP)]);
        $span = self::span($live, 'tools/call weather');

        self::assertSame(LiveServer::SPAN_HTTP, $span->getParentSpanId());
        self::assertCount(0, $span->getLinks());
    }

    public function testAnUnsampledParentExportsNoSpanButRecordsTheMetric(): void
    {
        // P6
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune'], ['traceparent' => LiveServer::traceparent(LiveServer::TRACE_META, LiveServer::SPAN_META, '00')]);

        self::assertSame([], self::serverSpans($live));
        self::assertCount(1, $live->telemetry->metricPoints()['mcp.server.operation.duration']);
    }

    public function testBaggageReachesTheHandler(): void
    {
        // P7
        $live = new LiveServer();
        $live->callTool(1, 'weather', ['city' => 'Pune'], [
            'traceparent' => LiveServer::traceparent(LiveServer::TRACE_META, LiveServer::SPAN_META),
            'baggage' => 'userId=alice',
        ]);

        self::assertSame('alice', $live->seen[0]['baggage']);
    }

    public function testTheSdkAnswersAFeedbackTool(): void
    {
        $reports = [];
        $live = new LiveServer(new McpConfig(feedback: new \Oodle\Sdk\Mcp\FeedbackConfig(onFeedback: static function ($report) use (&$reports): void {
            $reports[] = $report;
        })));
        Logging::setSink(static function (): void {
        });
        $reply = $live->callTool(1, 'report_bug', [
            'tool_name' => 'weather',
            'summary' => 'Wrong city',
            'goal' => 'Plan a trip',
            'actual' => 'It gave the weather of another city',
        ]);
        $body = Json::parse($reply->result->content[0]->text);

        self::assertMatchesRegularExpression('/^[0-9a-f]{32}$/', Json::str(Json::get($body, 'report_id')) ?? '');
        self::assertCount(1, $reports);
        self::assertSame([], $live->seen);
        $feedback = self::span($live, 'execute_tool report_bug');
        self::assertSame(self::span($live, 'tools/call report_bug')->getSpanId(), $feedback->getParentSpanId());
        self::assertSame('weather', $feedback->getAttributes()->get('gen_ai.feedback.tool.name'));
        self::assertSame(1.0, (float) $live->telemetry->metricPoints()['gen_ai.feedback.reports'][0]['value']);
    }

    public function testAFailedToolGetsTheBugHint(): void
    {
        $live = new LiveServer();
        $reply = $live->callTool(1, 'broken', []);
        $texts = array_map(static fn (\stdClass $item): string => $item->text, $reply->result->content);

        self::assertTrue($reply->result->isError);
        self::assertSame(['the upstream service is down', 'If this error seems like a bug or blocks your progress, report it with report_bug.'], $texts);
        $span = self::span($live, 'tools/call broken');
        self::assertSame('Error', $span->getStatus()->getCode());
        self::assertSame('_OTHER', $span->getAttributes()->get('error.type'));
    }

    public function testAnUnknownToolIsOtherInTheMetrics(): void
    {
        $live = new LiveServer();
        $reply = $live->callTool(1, 'no_such_tool', []);
        $points = $live->telemetry->metricPoints()['mcp.server.operation.duration'];

        self::assertSame(-32602, $reply->error->code);
        self::assertSame('no_such_tool', self::span($live, 'tools/call no_such_tool')->getAttributes()->get('gen_ai.tool.name'));
        self::assertSame('_OTHER', $points[0]['attributes']['gen_ai.tool.name']);
    }

    public function testAModernEraRequestIsTraced(): void
    {
        // A 2026-07-28 request carries its version and client in _meta and
        // goes to the stateless dispatcher of the library.
        $live = new LiveServer();
        $meta = [
            'io.modelcontextprotocol/protocolVersion' => '2026-07-28',
            'io.modelcontextprotocol/clientInfo' => ['name' => 'modern-agent', 'version' => '9.0'],
            'io.modelcontextprotocol/clientCapabilities' => new \stdClass(),
            'traceparent' => LiveServer::traceparent(LiveServer::TRACE_META, LiveServer::SPAN_META),
        ];
        $list = $live->call(['jsonrpc' => '2.0', 'id' => 1, 'method' => 'tools/list', 'params' => ['_meta' => $meta]], ['Mcp-Protocol-Version' => '2026-07-28', 'Mcp-Method' => 'tools/list']);
        $call = $live->call(
            ['jsonrpc' => '2.0', 'id' => 2, 'method' => 'tools/call', 'params' => ['name' => 'weather', 'arguments' => ['city' => 'Pune', 'intent' => 'plan a trip'], '_meta' => $meta]],
            ['Mcp-Protocol-Version' => '2026-07-28', 'Mcp-Method' => 'tools/call', 'Mcp-Name' => 'weather'],
        );
        $names = array_map(static fn (\stdClass $tool): string => $tool->name, $list->result->tools);

        self::assertContains('report_bug', $names);
        self::assertSame('sunny in Pune', $call->result->content[0]->text);
        self::assertSame(['city' => 'Pune'], $live->seen[0]['arguments']);
        $span = self::span($live, 'tools/call weather');
        $attributes = $span->getAttributes()->toArray();
        self::assertSame(LiveServer::TRACE_META, $span->getTraceId());
        self::assertSame('2026-07-28', $attributes['mcp.protocol.version']);
        self::assertSame('modern-agent', $attributes['mcp.client.name']);
        self::assertSame('plan a trip', $attributes['gen_ai.tool.call.intent']);
    }

    public function testAFaultInTheSdkDoesNotFailTheCall(): void
    {
        $logs = [];
        Logging::setSink(static function (string $logger, string $level, string $message) use (&$logs): void {
            $logs[] = $level.' '.$message;
        });
        $telemetry = new Telemetry(new FailingPropagator());
        $live = new LiveServer(telemetry: $telemetry);
        $reply = $live->callTool(1, 'weather', ['city' => 'Pune', 'intent' => 'plan a trip']);

        self::assertSame('sunny in Pune', $reply->result->content[0]->text);
        self::assertSame([], self::serverSpans($live));
        self::assertCount(1, $logs);
        self::assertStringContainsString('the propagator broke', $logs[0]);
    }

    public function testTheHostDispatcherAndFiberContextStillRun(): void
    {
        $events = [];
        $wrapped = 0;
        $live = new LiveServer(configure: static function (Builder $builder) use (&$events, &$wrapped): void {
            $builder->setEventDispatcher(new class($events) implements EventDispatcherInterface {
                /** @param list<string> $events */
                public function __construct(private array &$events)
                {
                }

                public function dispatch(object $event): object
                {
                    $this->events[] = (new \ReflectionClass($event))->getShortName();

                    return $event;
                }
            });
            $builder->setFiberContext(new class($wrapped) implements FiberContextInterface {
                public function __construct(private int &$wrapped)
                {
                }

                public function wrap(\Closure $handler): \Closure
                {
                    ++$this->wrapped;

                    return $handler;
                }
            });
        });
        $live->callTool(1, 'weather', ['city' => 'Pune']);

        self::assertSame(['RequestEvent', 'ResponseEvent'], $events);
        self::assertSame(1, $wrapped);
        self::assertCount(1, self::serverSpans($live));
    }

    public function testASecondInstrumentChangesNothing(): void
    {
        $telemetry = new Telemetry();
        $builder = \Mcp\Server\Server::builder();
        $first = OodleMcp::instrument($builder, null, $telemetry->options());
        $second = OodleMcp::instrument($builder, null, $telemetry->options());
        $live = new LiveServer(builder: $builder, telemetry: $telemetry);

        self::assertSame($first, $second);
        self::assertSame($first, $live->hook);
        $live->callTool(1, 'weather', ['city' => 'Pune']);
        self::assertCount(1, self::serverSpans($live));
    }

    public function testTheContentSwitchKeepsTheSizes(): void
    {
        $live = new LiveServer(new McpConfig(captureContent: false));
        $live->callTool(1, 'weather', ['city' => 'Pune']);
        $attributes = self::span($live, 'tools/call weather')->getAttributes()->toArray();

        self::assertArrayNotHasKey('gen_ai.tool.call.arguments', $attributes);
        self::assertArrayNotHasKey('gen_ai.tool.call.result', $attributes);
        self::assertGreaterThan(0, $attributes['mcp.response.size']);
    }

    public function testAProviderReadsTheHeaders(): void
    {
        $live = new LiveServer(new McpConfig(
            attributesProvider: static fn (\Oodle\Sdk\Mcp\ProviderRequest $request): array => ['example.tenant' => $request->header('X-Tenant')],
            metricAttributes: ['example.tenant'],
        ));
        $live->callTool(1, 'weather', ['city' => 'Pune'], [], ['X-Tenant' => 'acme']);

        self::assertSame('acme', self::span($live, 'tools/call weather')->getAttributes()->get('example.tenant'));
        self::assertSame('acme', $live->telemetry->metricPoints()['mcp.server.operation.duration'][0]['attributes']['example.tenant']);
    }

    public function testTheHostApiRecordsFeedbackAndToolSpans(): void
    {
        $live = new LiveServer();
        Logging::setSink(static function (): void {
        });
        $core = $live->hook->core();
        $result = $core->toolSpan('lookup', ['q' => 'x'], static fn (): string => 'found');
        $reply = $core->recordFeedback('request_feature', ['summary' => 'A map tool', 'goal' => 'Plan a trip', 'proposal' => 'map(city)']);

        self::assertSame('found', $result);
        self::assertObjectNotHasProperty('isError', $reply);
        self::assertSame('feature_request', self::span($live, 'execute_tool request_feature')->getAttributes()->get('gen_ai.feedback.type'));
        self::assertSame('lookup', self::span($live, 'execute_tool lookup')->getAttributes()->get('gen_ai.tool.name'));
    }

    public function testTheMiddlewareGivesTheRequest(): void
    {
        $live = new LiveServer();
        $factory = new \Nyholm\Psr7\Factory\Psr17Factory();
        $request = new \Nyholm\Psr7\ServerRequest(
            'POST',
            'http://localhost/mcp',
            ['Content-Type' => 'application/json', 'Accept' => 'application/json, text/event-stream', 'User-Agent' => 'mw-client/1.0', 'Mcp-Protocol-Version' => '2025-11-25'],
            '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"weather","arguments":{"city":"Pune"}}}',
            '2',
            ['REMOTE_ADDR' => '10.1.1.1'],
        );
        $middleware = [...\Mcp\Server\Transport\StreamableHttpTransport::defaultMiddleware(), $live->hook->middleware()];
        $live->server->run(new \Mcp\Server\Transport\StreamableHttpTransport($request, $factory, $factory, middleware: $middleware));
        $attributes = self::span($live, 'tools/call weather')->getAttributes()->toArray();

        self::assertSame('10.1.1.1', $attributes['client.address']);
        self::assertSame('2', $attributes['network.protocol.version']);
        self::assertSame('mw-client', $attributes['mcp.client.name']);
    }
}

/** A propagator that fails, to prove that a fault of the SDK lets the call through. */
final class FailingPropagator implements TextMapPropagatorInterface
{
    public function fields(): array
    {
        return [];
    }

    public function inject(mixed &$carrier, ?PropagationSetterInterface $setter = null, ?ContextInterface $context = null): void
    {
        throw new \RuntimeException('the propagator broke');
    }

    public function extract(mixed $carrier, ?PropagationGetterInterface $getter = null, ?ContextInterface $context = null): ContextInterface
    {
        throw new \RuntimeException('the propagator broke');
    }
}
