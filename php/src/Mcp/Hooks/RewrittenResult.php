<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Schema\JsonRpc\ResultInterface;

/**
 * A result the SDK changed (a listing with the intent and the feedback tools,
 * a hint, the instructions) or made itself (a feedback reply), as the library
 * sends it.
 *
 * @internal
 */
final class RewrittenResult implements ResultInterface
{
    public function __construct(public readonly \stdClass $result)
    {
    }

    public function jsonSerialize(): \stdClass
    {
        return $this->result;
    }
}
