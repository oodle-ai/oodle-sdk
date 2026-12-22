<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use OpenTelemetry\Context\Context;
use OpenTelemetry\Context\ContextInterface;

/**
 * The current context, read without a warning inside a fiber.
 *
 * The default context storage of the OpenTelemetry API gives each fiber its
 * own context, and reading it in a fiber that nothing attached a context to
 * raises a warning before it falls back to the context of the main thread.
 * The MCP library runs every handler in a fiber, and a test runner turns a
 * warning into a failure, so the SDK reads the fallback without the warning.
 *
 * @internal
 */
final class Ctx
{
    private function __construct()
    {
    }

    public static function current(): ContextInterface
    {
        if (null === \Fiber::getCurrent()) {
            return Context::getCurrent();
        }
        set_error_handler(
            static fn (int $level, string $message): bool => str_contains($message, 'OpenTelemetry context in fiber'),
            \E_USER_WARNING,
        );
        try {
            return Context::getCurrent();
        } finally {
            restore_error_handler();
        }
    }
}
