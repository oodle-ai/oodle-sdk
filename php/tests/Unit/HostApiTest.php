<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Unit;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Mcp\FeedbackConfig;
use Oodle\Sdk\Mcp\FeedbackReport;
use Oodle\Sdk\Mcp\InboundMessage;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\ProviderRequest;
use Oodle\Sdk\Mcp\ServerCore;
use Oodle\Sdk\Mcp\ServerRegistry;
use Oodle\Sdk\Mcp\ToolRun;
use Oodle\Sdk\Mcp\TransportInfo;
use Oodle\Sdk\Tests\Support\Telemetry;
use OpenTelemetry\SDK\Trace\SpanDataInterface;
use PHPUnit\Framework\TestCase;

/** The API a host uses next to the hooks: feedback, intent and the helper span. */
final class HostApiTest extends TestCase
{
    private Telemetry $telemetry;

    /** @var list<FeedbackReport> */
    private array $reports = [];

    protected function setUp(): void
    {
        $this->telemetry = new Telemetry();
        Logging::setSink(static function (): void {
        });
    }

    protected function tearDown(): void
    {
        Logging::setSink(null);
    }

    private function core(?McpConfig $config = null, ?ServerRegistry $registry = null): ServerCore
    {
        $config ??= new McpConfig(feedback: new FeedbackConfig(onFeedback: function (FeedbackReport $report): void {
            $this->reports[] = $report;
        }));

        return new ServerCore($config, $registry ?? new ServerRegistry(static fn (): array => ['query', 'none']), $this->telemetry->options());
    }

    /**
     * Run `$fn` as the handler of a tools/call request of the given client.
     *
     * @template T
     *
     * @param \Closure(InboundMessage): T $fn
     *
     * @return T
     */
    private static function inRequest(ServerCore $core, \Closure $fn, string $client = 'agent-x'): mixed
    {
        $message = Json::parse('{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"query","arguments":{"q":"up"},"_meta":{"io.modelcontextprotocol/clientInfo":{"name":"'.$client.'","version":"1"}}}}');
        \assert($message instanceof \stdClass);
        $inbound = $core->receive($message, TransportInfo::stdio());
        $scope = $inbound->context()->activate();
        try {
            return $fn($inbound);
        } finally {
            $scope->detach();
            $inbound->complete(Json::obj(Json::parse('{"jsonrpc":"2.0","id":1,"result":{"content":[]}}')));
        }
    }

    private function span(string $name): SpanDataInterface
    {
        foreach ($this->telemetry->finishedSpans() as $span) {
            if ($span->getName() === $name) {
                return $span;
            }
        }
        self::fail('no span '.$name);
    }

    public function testRecordFeedbackGivesTheReplyOfADirectCall(): void
    {
        $reply = $this->core()->recordFeedback('report_bug', ['tool_name' => 'query', 'summary' => 'Fails', 'goal' => 'Find it', 'actual' => 'internal error again']);
        $body = Json::parse((string) Json::str(Json::get($reply->content[0], 'text')));

        self::assertMatchesRegularExpression('/^[0-9a-f]{32}$/', (string) Json::str(Json::get($body, 'report_id')));
        self::assertObjectNotHasProperty('isError', $reply);
        self::assertSame('', $this->reports[0]->traceId);
    }

    public function testRecordFeedbackInsideARequestNamesItsClientAndJoinsItsTrace(): void
    {
        $core = $this->core();
        $traceId = self::inRequest($core, static function (InboundMessage $inbound) use ($core): string {
            $core->recordFeedback('report_bug', ['tool_name' => 'query', 'summary' => 'Fails', 'goal' => 'Find it', 'actual' => 'internal error again']);

            return $inbound->span()->getContext()->getTraceId();
        });

        self::assertSame('agent-x', $this->reports[0]->client);
        self::assertSame($traceId, $this->reports[0]->traceId);
        self::assertSame($this->span('tools/call query')->getSpanId(), $this->span('execute_tool report_bug')->getParentSpanId());
    }

    public function testAnExplicitClientWinsInsideARequest(): void
    {
        $core = $this->core();
        self::inRequest($core, static fn (): \stdClass => $core->recordFeedback('request_feature', ['summary' => 'A map', 'goal' => 'Plan', 'proposal' => 'map()'], 'wrapper-agent'));

        self::assertSame('wrapper-agent', $this->reports[0]->client);
    }

    public function testRecordFeedbackOutsideARequestRunsTheProvider(): void
    {
        $core = $this->core(new McpConfig(
            feedback: new FeedbackConfig(onFeedback: function (FeedbackReport $report): void {
                $this->reports[] = $report;
            }),
            attributesProvider: static fn (ProviderRequest $request): array => ['example.tool' => (string) $request->toolName],
        ));
        $core->recordFeedback('report_bug', ['tool_name' => 'query', 'summary' => 'Fails', 'goal' => 'Find it', 'actual' => 'internal error again']);

        self::assertSame(['example.tool' => 'report_bug'], $this->reports[0]->attributes);
    }

    public function testAnEmptyBugReportIsAcceptedNotRefused(): void
    {
        $reply = $this->core(registry: new ServerRegistry(static fn (): array => ['query']))->recordFeedback('report_bug', ['tool_name' => 'none', 'summary' => 'Nothing', 'goal' => 'Test']);

        self::assertSame('empty', $this->reports[0]->category);
        self::assertSame('', $this->reports[0]->toolName);
        self::assertStringContainsString('recorded as empty', (string) Json::str(Json::get($reply->content[0], 'text')));
    }

    public function testARegisteredToolNamedLikeNoneKeepsItsName(): void
    {
        $this->core()->recordFeedback('report_bug', ['tool_name' => 'none', 'summary' => 'Fails', 'goal' => 'Test', 'actual' => 'it broke badly']);

        self::assertSame('none', $this->reports[0]->toolName);
        self::assertSame('error', $this->reports[0]->category);
    }

    public function testRecordFeedbackRefusesAReportWithoutItsRequiredFields(): void
    {
        $reply = $this->core()->recordFeedback('report_bug', ['summary' => 'Fails']);

        self::assertTrue(Json::get($reply, 'isError'));
        self::assertSame('Missing required arguments: tool_name, goal, actual', Json::get($reply->content[0], 'text'));
        self::assertSame([], $this->reports);
    }

    public function testRecordFeedbackRejectsAToolThatIsNotAFeedbackTool(): void
    {
        $this->expectException(\InvalidArgumentException::class);
        $this->core()->recordFeedback('query', []);
    }

    public function testSetIntentReachesTheRequestSpanAndTheHelperSpans(): void
    {
        $core = $this->core();
        $set = self::inRequest($core, static function () use ($core): bool {
            $set = $core->setIntent('find the slow pod');
            $core->toolSpan('inner', null, static fn (): null => null);

            return $set;
        });

        self::assertTrue($set);
        self::assertFalse($core->setIntent('outside'));
        self::assertSame('find the slow pod', $this->span('tools/call query')->getAttributes()->get('gen_ai.tool.call.intent'));
        self::assertSame('find the slow pod', $this->span('execute_tool inner')->getAttributes()->get('gen_ai.tool.call.intent'));
        self::assertSame('agent-x', $this->span('execute_tool inner')->getAttributes()->get('mcp.client.name'));
    }

    public function testSetIntentIsCutToTheContentLimit(): void
    {
        $core = $this->core(new McpConfig(maxContentChars: 5));
        self::inRequest($core, static fn (): bool => $core->setIntent('abcdefgh'));

        self::assertSame('abcde', $this->span('tools/call query')->getAttributes()->get('gen_ai.tool.call.intent'));
    }

    public function testSetErrorMarksTheHelperSpanFailed(): void
    {
        $this->core()->toolSpan('inner', ['a' => 1], static function (ToolRun $run): void {
            $run->setError('Timeout', 'took too long');
            $run->setResult(['partial' => true]);
        });
        $span = $this->span('execute_tool inner');

        self::assertSame('Error', $span->getStatus()->getCode());
        self::assertSame('Timeout', $span->getAttributes()->get('error.type'));
        self::assertSame('{"partial":true}', $span->getAttributes()->get('gen_ai.tool.call.result'));
    }

    public function testAnExceptionInTheHelperNamesItsClassAndGoesOn(): void
    {
        $caught = null;
        try {
            $this->core()->toolSpan('inner', null, static function (): string {
                throw new \LengthException('too long');
            });
        } catch (\LengthException $e) {
            $caught = $e;
        }
        self::assertInstanceOf(\LengthException::class, $caught, 'the exception must reach the caller');
        $span = $this->span('execute_tool inner');

        self::assertSame('LengthException', $span->getAttributes()->get('error.type'));
        self::assertSame('too long', $span->getStatus()->getDescription());
    }
}
