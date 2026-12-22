<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/** The resolved intent options. */
final class IntentSettings
{
    /**
     * @param list<string> $excludeTools
     * @param list<string> $recoverFromJsonArgs
     */
    public function __construct(
        public readonly bool $enabled,
        public readonly string $property,
        public readonly string $description,
        public readonly array $excludeTools,
        public readonly array $recoverFromJsonArgs,
    ) {
    }
}
