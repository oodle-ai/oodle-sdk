<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Unit;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\ServerCore;
use Oodle\Sdk\Mcp\ToolCatalog;
use Oodle\Sdk\Mcp\TransportInfo;
use Oodle\Sdk\Tests\Support\Telemetry;
use PHPUnit\Framework\TestCase;

/** The tool catalog and its gauges. */
final class ToolCatalogTest extends TestCase
{
    private static function listTools(ServerCore $core, string $tools): void
    {
        $request = Json::obj(Json::parse('{"jsonrpc":"2.0","id":1,"method":"tools/list"}'));
        \assert(null !== $request);
        $inbound = $core->receive($request, TransportInfo::stdio());
        $inbound->complete(Json::obj(Json::parse('{"jsonrpc":"2.0","id":1,"result":{"tools":'.$tools.'}}')));
    }

    public function testTwoCoresOnOneProviderGiveOnePointForEachTool(): void
    {
        $telemetry = new Telemetry();
        $config = new McpConfig(intent: false, feedback: false);
        $small = new ServerCore($config, options: $telemetry->options());
        $large = new ServerCore($config, options: $telemetry->options());
        self::listTools($small, '[{"name":"query","description":"Run.","inputSchema":{"type":"object"}}]');
        self::listTools($large, '[{"name":"query","description":"Run a query.","inputSchema":{"type":"object"}}]');
        $points = $telemetry->metricPoints()['mcp.server.tool.description.size'];

        self::assertCount(1, $points);
        self::assertSame('query', $points[0]['attributes']['gen_ai.tool.name']);
        self::assertSame(12.0, $points[0]['value']);
    }

    public function testTheCatalogKeepsAtMostItsLimit(): void
    {
        $catalog = new ToolCatalog(2);
        $catalog->update(Json::lst(Json::parse('[{"name":"a"},{"name":"b"},{"name":"c"}]')) ?? []);
        $catalog->update(Json::lst(Json::parse('[{"name":"a","description":"é"}]')) ?? []);

        self::assertSame(['a', 'b'], array_keys($catalog->snapshot()));
        self::assertSame(2, $catalog->snapshot()['a']['description']);
    }

    public function testADefinitionRenamesTheSchemaAndSetsTheType(): void
    {
        $tools = Json::lst(Json::parse('[{"name":"a","type":"x","inputSchema":{"type":"object"},"title":"A"}]')) ?? [];

        self::assertSame('[{"type":"function","name":"a","parameters":{"type":"object"},"title":"A"}]', ToolCatalog::definitions($tools));
    }

    public function testTheEnvironmentTurnsToolDefinitionsOffButNeverOn(): void
    {
        self::assertFalse((new McpConfig())->resolve(['OODLE_MCP_CAPTURE_TOOL_DEFINITIONS' => 'false'])->captureToolDefinitions);
        self::assertFalse((new McpConfig(captureToolDefinitions: false))->resolve(['OODLE_MCP_CAPTURE_TOOL_DEFINITIONS' => 'true'])->captureToolDefinitions);
        self::assertTrue((new McpConfig(captureContent: false))->resolve([])->captureToolDefinitions);
    }
}
