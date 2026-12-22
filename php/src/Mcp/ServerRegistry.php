<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * What the server has registered. It feeds the cardinality guard.
 *
 * The tool and prompt names are read at call time, so a server that registers
 * tools after start is read correctly. When they are not given (a server
 * whose list cannot be read at call time), the registry learns the names from
 * the server's own listings, as the client side does: before the first
 * listing every name passes the guard.
 */
final class ServerRegistry
{
    /** @var (\Closure(): iterable<string>)|null */
    private readonly ?\Closure $tools;

    /** @var (\Closure(): iterable<string>)|null */
    private readonly ?\Closure $prompts;

    /** @var array<string, true>|null */
    private ?array $learnedTools = null;

    /** @var array<string, true>|null */
    private ?array $learnedPrompts = null;

    /**
     * @param (callable(): iterable<string>)|null $tools        the registered tool names, read at call time; null to learn them
     * @param (callable(): iterable<string>)|null $prompts      the registered prompt names, read at call time; null to learn them
     * @param string|null                         $instructions the server instructions, or null
     */
    public function __construct(
        ?callable $tools = null,
        ?callable $prompts = null,
        public readonly ?string $instructions = null,
    ) {
        $this->tools = null === $tools ? null : $tools(...);
        $this->prompts = null === $prompts ? null : $prompts(...);
    }

    /**
     * The tool names, or null when they are not known yet.
     *
     * @return array<string, true>|null
     */
    public function knownTools(): ?array
    {
        return null === $this->tools ? $this->learnedTools : self::namesOf($this->tools);
    }

    /**
     * The prompt names, or null when they are not known yet.
     *
     * @return array<string, true>|null
     */
    public function knownPrompts(): ?array
    {
        return null === $this->prompts ? $this->learnedPrompts : self::namesOf($this->prompts);
    }

    /**
     * @param array<string, true> $names
     */
    public function learnTools(array $names): void
    {
        $this->learnedTools = $names;
    }

    /**
     * @param array<string, true> $names
     */
    public function learnPrompts(array $names): void
    {
        $this->learnedPrompts = $names;
    }

    /**
     * @param \Closure(): iterable<string> $source
     *
     * @return array<string, true>
     */
    private static function namesOf(\Closure $source): array
    {
        $out = [];
        foreach ($source() as $name) {
            $out[$name] = true;
        }

        return $out;
    }
}
