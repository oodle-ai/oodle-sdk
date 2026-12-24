<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Server\Capability\Registry\Loader\LoaderInterface;
use Mcp\Server\Capability\RegistryInterface;
use Oodle\Sdk\Mcp\ServerRegistry;

/**
 * A loader that registers nothing: it gives the cardinality guard the
 * server's own registry when the library loads it.
 *
 * @internal
 */
final class RegistryLoader implements LoaderInterface
{
    public function __construct(private readonly ServerRegistry $registry)
    {
    }

    public function load(RegistryInterface $registry): void
    {
        $this->registry->useChecks(
            static fn (string $name): bool => $registry->hasTool($name),
            static fn (string $name): bool => $registry->hasPrompt($name),
        );
    }
}
