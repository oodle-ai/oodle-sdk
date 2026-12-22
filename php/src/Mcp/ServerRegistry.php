<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * What the server has registered. It feeds the cardinality guard.
 *
 * The registry answers at call time, so a server that registers tools after
 * start is read correctly. It knows the names in one of three ways: a list
 * of the names (`tools`, `prompts`), a check for one name (`hasTool`,
 * `hasPrompt`) for a server that cannot list its names cheaply, or neither.
 * With neither, the registry learns the names from the server's own
 * listings, as the client side does: before the first listing every name
 * passes the guard.
 */
final class ServerRegistry
{
    /** @var (\Closure(): iterable<string>)|null */
    private readonly ?\Closure $tools;

    /** @var (\Closure(): iterable<string>)|null */
    private readonly ?\Closure $prompts;

    /** @var (\Closure(string): bool)|null */
    private ?\Closure $hasTool;

    /** @var (\Closure(string): bool)|null */
    private ?\Closure $hasPrompt;

    /** @var array<string, true>|null */
    private ?array $learnedTools = null;

    /** @var array<string, true>|null */
    private ?array $learnedPrompts = null;

    /**
     * @param (callable(): iterable<string>)|null $tools        the registered tool names, read at call time
     * @param (callable(): iterable<string>)|null $prompts      the registered prompt names, read at call time
     * @param string|null                         $instructions the server instructions, or null
     * @param (callable(string): bool)|null       $hasTool      whether the server has a tool of this name
     * @param (callable(string): bool)|null       $hasPrompt    whether the server has a prompt of this name
     */
    public function __construct(
        ?callable $tools = null,
        ?callable $prompts = null,
        public readonly ?string $instructions = null,
        ?callable $hasTool = null,
        ?callable $hasPrompt = null,
    ) {
        $this->tools = null === $tools ? null : $tools(...);
        $this->prompts = null === $prompts ? null : $prompts(...);
        $this->hasTool = null === $hasTool ? null : $hasTool(...);
        $this->hasPrompt = null === $hasPrompt ? null : $hasPrompt(...);
    }

    /**
     * Give the checks after the registry was built: a library hook learns the
     * server's own registry only when the server loads it.
     *
     * @param callable(string): bool $hasTool
     * @param callable(string): bool $hasPrompt
     */
    public function useChecks(callable $hasTool, callable $hasPrompt): void
    {
        $this->hasTool = $hasTool(...);
        $this->hasPrompt = $hasPrompt(...);
    }

    /**
     * The tool names, or null when they are not known yet. Null also when
     * only a check for one name is known.
     *
     * @return array<string, true>|null
     */
    public function knownTools(): ?array
    {
        return null !== $this->tools ? self::namesOf($this->tools) : (null === $this->hasTool ? $this->learnedTools : null);
    }

    /**
     * The prompt names, or null when they are not known yet.
     *
     * @return array<string, true>|null
     */
    public function knownPrompts(): ?array
    {
        return null !== $this->prompts ? self::namesOf($this->prompts) : (null === $this->hasPrompt ? $this->learnedPrompts : null);
    }

    /**
     * What the guard reads for tool names: a set, a check, or null when every
     * name passes.
     *
     * @return array<string, true>|(\Closure(string): bool)|null
     *
     * @internal
     */
    public function toolGuard(): array|\Closure|null
    {
        if (null === $this->tools && null !== $this->hasTool) {
            return $this->hasTool;
        }

        return $this->knownTools();
    }

    /**
     * @return array<string, true>|(\Closure(string): bool)|null
     *
     * @internal
     */
    public function promptGuard(): array|\Closure|null
    {
        if (null === $this->prompts && null !== $this->hasPrompt) {
            return $this->hasPrompt;
        }

        return $this->knownPrompts();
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
