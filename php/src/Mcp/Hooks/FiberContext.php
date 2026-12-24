<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Server\Fiber\FiberContextInterface;

/**
 * Runs each handler fiber with the span of its message current (rule P4).
 *
 * The default context storage of the OpenTelemetry API gives each fiber a
 * context of its own, so the context attached here stays in the handler's
 * fiber when the handler waits on the client, and the server loop never sees
 * it. A fiber context the host set runs inside it.
 *
 * @internal
 */
final class FiberContext implements FiberContextInterface
{
    public function __construct(
        private readonly ServerHook $hook,
        private readonly ?FiberContextInterface $inner,
    ) {
    }

    public function wrap(\Closure $handler): \Closure
    {
        $wrapped = $this->hook->wrapHandler($handler);

        return null === $this->inner ? $wrapped : $this->inner->wrap($wrapped);
    }
}
