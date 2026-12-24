<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/** The optional intent argument on each tool (`spec/mcp/intent.md`). */
final class IntentConfig
{
    public const DEFAULT_PROPERTY = 'intent';
    public const DEFAULT_DESCRIPTION = "Why you call this: the user's goal. Example: 'find why checkout errors rose'.";

    /**
     * @param bool|null    $enabled             on by default
     * @param string|null  $property            the name of the argument; default `intent`
     * @param string|null  $description         the description sent in each tool schema
     * @param list<string> $excludeTools        tools that do not get the argument
     * @param list<string> $recoverFromJsonArgs string arguments that hold JSON, in which an intent is looked for
     */
    public function __construct(
        public readonly ?bool $enabled = null,
        public readonly ?string $property = null,
        public readonly ?string $description = null,
        public readonly array $excludeTools = [],
        public readonly array $recoverFromJsonArgs = [],
    ) {
    }

    /**
     * @param \Closure(string): ?string $env
     */
    public function resolve(\Closure $env): IntentSettings
    {
        return new IntentSettings(
            enabled: McpConfig::enabledAfterEnvironment(false !== $this->enabled, $env, McpConfig::ENV_INTENT),
            property: $this->property ?? self::DEFAULT_PROPERTY,
            description: $this->description ?? self::DEFAULT_DESCRIPTION,
            excludeTools: $this->excludeTools,
            recoverFromJsonArgs: $this->recoverFromJsonArgs,
        );
    }
}
