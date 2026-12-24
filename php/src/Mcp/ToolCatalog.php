<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Semconv;

/**
 * The tools of the server's listings in this process, with their sizes.
 *
 * A client puts the listing in the context of its model in each session, so
 * the size of each tool is a cost in tokens also when no agent calls the
 * tool. The catalog keeps the sizes for the gauges of
 * `spec/mcp/attributes.md` section 5. Each listing updates the tools it
 * names. A tool that a later listing leaves out stays: a server can list
 * other tools to other callers, and every tool that one caller sees is part
 * of the server.
 *
 * @internal
 */
final class ToolCatalog
{
    /**
     * How many tools a process keeps in its catalog. The names come from the
     * server's own listing, so they are a known set; the limit stops a server
     * that makes a new tool for each caller from making a series for each.
     */
    public const MAX_CATALOG_TOOLS = 1000;

    /** @var array<string, array{definition: int, description: int, inputSchema: int}> */
    private array $tools = [];

    public function __construct(private readonly int $limit = self::MAX_CATALOG_TOOLS)
    {
    }

    /**
     * Measure one tool object of a `tools/list` result.
     *
     * @return array{definition: int, description: int, inputSchema: int}
     */
    public static function sizes(\stdClass $tool): array
    {
        $description = Json::str(Json::get($tool, 'description'));

        return [
            'definition' => Json::byteSize($tool),
            'description' => null === $description ? 0 : \strlen($description),
            'inputSchema' => Json::has($tool, 'inputSchema') ? Json::byteSize(Json::get($tool, 'inputSchema')) : 0,
        ];
    }

    /**
     * One MCP tool in the form of `gen_ai.tool.definitions`. The conventions
     * name the schema `parameters` and give each tool a `type`; every other
     * member of the MCP tool stays as it is.
     */
    public static function definition(\stdClass $tool): \stdClass
    {
        $out = new \stdClass();
        $out->type = Semconv::TOOL_TYPE_FUNCTION;
        foreach (get_object_vars($tool) as $key => $value) {
            if ('inputSchema' === $key) {
                $out->parameters = $value;
            } elseif ('type' !== $key) {
                $out->{$key} = $value;
            }
        }

        return $out;
    }

    /**
     * The value of `gen_ai.tool.definitions`: a JSON array of the tools.
     *
     * @param list<mixed> $tools
     */
    public static function definitions(array $tools): string
    {
        $items = [];
        foreach ($tools as $tool) {
            if ($tool instanceof \stdClass) {
                $items[] = self::definition($tool);
            }
        }

        return Json::dumps($items);
    }

    /**
     * @param list<mixed> $listed
     */
    public function update(array $listed): void
    {
        foreach ($listed as $tool) {
            if (!$tool instanceof \stdClass) {
                continue;
            }
            $name = Json::str(Json::get($tool, 'name'));
            if (null !== $name && (isset($this->tools[$name]) || \count($this->tools) < $this->limit)) {
                $this->tools[$name] = self::sizes($tool);
            }
        }
    }

    /**
     * @return array<string, array{definition: int, description: int, inputSchema: int}>
     */
    public function snapshot(): array
    {
        return $this->tools;
    }
}
