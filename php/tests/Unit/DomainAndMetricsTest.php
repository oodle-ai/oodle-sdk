<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Unit;

use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Mcp\Attrs;
use Oodle\Sdk\Mcp\ClientNames;
use Oodle\Sdk\Mcp\DomainAttributes;
use Oodle\Sdk\Mcp\FeedbackConfig;
use Oodle\Sdk\Mcp\HttpInfo;
use Oodle\Sdk\Mcp\Instruments;
use Oodle\Sdk\Mcp\IntentConfig;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Semconv;
use Oodle\Sdk\Tests\Support\Telemetry;
use OpenTelemetry\Context\Context;
use OpenTelemetry\SDK\Common\Attribute\Attributes;
use OpenTelemetry\SDK\Metrics\MeterProvider;
use OpenTelemetry\SDK\Metrics\MetricExporter\InMemoryExporter;
use OpenTelemetry\SDK\Metrics\MetricReader\ExportingReader;
use OpenTelemetry\SDK\Resource\ResourceInfo;
use PHPUnit\Framework\TestCase;

/** Domain attributes, configuration and the metric rules. */
final class DomainAndMetricsTest extends TestCase
{
    /** @var list<string> */
    private array $warnings = [];

    private float $now = 1000.0;

    protected function setUp(): void
    {
        Logging::setSink(function (string $logger, string $level, string $message): void {
            $this->warnings[] = $message;
        });
        DomainAttributes::$clock = fn (): float => $this->now;
    }

    protected function tearDown(): void
    {
        Logging::setSink(null);
        DomainAttributes::$clock = null;
    }

    private static function failing(): DomainAttributes
    {
        return new DomainAttributes((new McpConfig(attributesProvider: static function (): array {
            throw new \RuntimeException('no tenant');
        }))->resolve([]));
    }

    private static function request(): \Oodle\Sdk\Mcp\ProviderRequest
    {
        return new \Oodle\Sdk\Mcp\ProviderRequest('tools/call', [], [], 'x', null, null, null, null, []);
    }

    public function testRepeatedProviderFailuresWarnOncePerInterval(): void
    {
        $domain = self::failing();
        $domain->forMessage(self::request(), Context::getRoot());
        $this->now += 30;
        $domain->forMessage(self::request(), Context::getRoot());
        $this->now += 31;
        $domain->forMessage(self::request(), Context::getRoot());

        self::assertCount(2, $this->warnings);
        self::assertStringContainsString('attributes_provider failed: RuntimeException: no tenant', $this->warnings[0]);
    }

    public function testTheWarningStateIsPerInstance(): void
    {
        self::failing()->forMessage(self::request(), Context::getRoot());
        self::failing()->forMessage(self::request(), Context::getRoot());

        self::assertCount(2, $this->warnings);
    }

    public function testAnEmptyListIsAValidAttributeValueAndAMixedListIsNot(): void
    {
        self::assertTrue(Attrs::isAttributeValue([]));
        self::assertTrue(Attrs::isAttributeValue([1, 2.5]));
        self::assertFalse(Attrs::isAttributeValue(['a', 1]));
        self::assertFalse(Attrs::isAttributeValue(['a' => 'b']));
        self::assertFalse(Attrs::isAttributeValue(null));
    }

    public function testADomainKeyNeverReplacesAnSdkAttribute(): void
    {
        $domain = new DomainAttributes((new McpConfig(attributes: ['mcp.method.name' => 'x', 'example.tenant' => 'acme']))->resolve([]));

        self::assertSame(['example.tenant' => 'acme'], $domain->forMessage(null, Context::getRoot()));
        self::assertCount(1, $this->warnings);
        self::assertStringContainsString('domain attribute ignored: mcp.method.name', $this->warnings[0]);
    }

    public function testTheEnvironmentTurnsFeaturesOffButNeverOn(): void
    {
        $off = ['OODLE_MCP_INTENT' => 'false', 'OODLE_MCP_FEEDBACK' => 'no', 'OODLE_MCP_CAPTURE_CONTENT' => '0'];
        $settings = (new McpConfig())->resolve($off);
        self::assertFalse($settings->intent->enabled);
        self::assertFalse($settings->feedback->enabled);
        self::assertFalse($settings->captureContent);

        $on = ['OODLE_MCP_INTENT' => 'true', 'OODLE_MCP_FEEDBACK' => 'yes'];
        $settings = (new McpConfig(intent: new IntentConfig(enabled: false), feedback: new FeedbackConfig(enabled: false)))->resolve($on);
        self::assertFalse($settings->intent->enabled);
        self::assertFalse($settings->feedback->enabled);

        // The standard switch turns capture off; it never turns it on over the SDK switch.
        self::assertFalse((new McpConfig())->resolve(['OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT' => 'false'])->captureContent);
        self::assertFalse((new McpConfig())->resolve(['OODLE_MCP_CAPTURE_CONTENT' => 'off', 'OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT' => 'true'])->captureContent);
        self::assertTrue((new McpConfig(captureContent: true))->resolve(['OODLE_MCP_CAPTURE_CONTENT' => 'false'])->captureContent);
        self::assertSame(120, (new McpConfig())->resolve(['OODLE_MCP_MAX_CONTENT_CHARS' => ' 120 '])->maxContentChars);
        self::assertSame(4000, (new McpConfig())->resolve(['OODLE_MCP_MAX_CONTENT_CHARS' => 'lots'])->maxContentChars);
    }

    public function testClientNamesKeepTheFirstNamesAndFoldTheRest(): void
    {
        $names = new ClientNames(2);

        self::assertSame(['a', 'b', '_OTHER', 'a'], [$names->admit('a'), $names->admit('b'), $names->admit('c'), $names->admit('a')]);
    }

    public function testTheProcessIsNamedOnEveryPointWhenTheResourceDoesNot(): void
    {
        [$instruments, $exporter, $reader] = self::instruments(ResourceInfo::create(Attributes::create(['k8s.pod.name' => 'api-7', 'k8s.container.name' => 'mcp'])));
        $instruments->recordServerDuration(0.1, ['mcp.method.name' => 'ping']);
        $reader->collect();
        $attributes = self::firstPoint($exporter);

        self::assertSame(Instruments::processInstanceId('api-7/mcp'), $attributes[Semconv::SERVICE_INSTANCE_ID]);
        self::assertStringEndsWith(':'.getmypid(), (string) $attributes[Semconv::SERVICE_INSTANCE_ID]);
    }

    public function testNoIdIsAddedWhenTheResourceNamesTheProcess(): void
    {
        [$instruments, $exporter, $reader] = self::instruments(ResourceInfo::create(Attributes::create(['service.instance.id' => 'set'])));
        $instruments->recordServerDuration(0.1, ['mcp.method.name' => 'ping']);
        $reader->collect();

        self::assertSame(['mcp.method.name' => 'ping'], self::firstPoint($exporter));
    }

    public function testTheResourceOfAProviderOfAnotherKindCannotBeRead(): void
    {
        self::assertNull(Instruments::resourceAttributes(new \stdClass()));
        self::assertNotNull(Instruments::resourceAttributes((new Telemetry())->meterProvider));
    }

    public function testTheClientAddressComesFromTheProxyHeaders(): void
    {
        self::assertSame('203.0.113.7', (new HttpInfo(['X-Forwarded-For' => '203.0.113.7, 10.0.0.1'], null, null, '10.0.0.2'))->clientAddress());
        self::assertSame('2001:db8::1', (new HttpInfo(['Forwarded' => 'for="[2001:db8::1]:4711";proto=https'], null, null, '10.0.0.2'))->clientAddress());
        self::assertSame('192.0.2.60', (new HttpInfo(['forwarded' => 'For=192.0.2.60:8080'], null, null, null))->clientAddress());
        self::assertSame('10.0.0.2', (new HttpInfo([], null, null, '10.0.0.2'))->clientAddress());
        self::assertSame(['::1', 443], HttpInfo::forUrl('https://[::1]/mcp')->serverAddress());
    }

    /**
     * @return array<array-key, mixed>
     */
    private static function firstPoint(InMemoryExporter $exporter): array
    {
        $data = $exporter->collect()[0]->data;
        self::assertInstanceOf(\OpenTelemetry\SDK\Metrics\Data\Histogram::class, $data);

        return $data->dataPoints[0]->attributes->toArray();
    }

    /**
     * @return array{Instruments, InMemoryExporter, ExportingReader}
     */
    private static function instruments(ResourceInfo $resource): array
    {
        $exporter = new InMemoryExporter();
        $reader = new ExportingReader($exporter);
        $provider = MeterProvider::builder()->setResource($resource)->addReader($reader)->build();

        return [new Instruments($provider), $exporter, $reader];
    }
}
