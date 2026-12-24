<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Semconv;

/**
 * The client names a server keeps on its metrics (spec section 10).
 *
 * @internal
 */
final class ClientNames
{
    /** @var array<string, true> */
    private array $names = [];

    public function __construct(private readonly int $limit = Instruments::MAX_CLIENT_NAMES)
    {
    }

    /** The name, when it is one of the first `limit` names; else _OTHER. */
    public function admit(string $name): string
    {
        if (isset($this->names[$name])) {
            return $name;
        }
        if (\count($this->names) >= $this->limit) {
            return Semconv::OTHER;
        }
        $this->names[$name] = true;

        return $name;
    }
}
