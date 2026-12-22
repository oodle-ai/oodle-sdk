<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Oodle\Sdk\Core\Logging;

/**
 * A fault of the SDK must never fail a call.
 *
 * Every SDK step inside a library hook goes through here: a fault lets the
 * message through without a span, and the SDK logs it at most once a minute,
 * because the same fault repeats on every message.
 *
 * @internal
 */
final class Faults
{
    public const INTERVAL_S = 60.0;

    private static ?float $last = null;

    private function __construct()
    {
    }

    /**
     * Run an SDK step; on a fault, log it and give the fallback.
     *
     * @template T
     * @template F
     *
     * @param \Closure(): T $step
     * @param F             $fallback
     *
     * @return T|F
     */
    public static function call(string $what, \Closure $step, mixed $fallback = null): mixed
    {
        try {
            return $step();
        } catch (\Throwable $e) {
            self::report($what, $e);

            return $fallback;
        }
    }

    public static function report(string $what, \Throwable $error): void
    {
        $now = hrtime(true) / 1e9;
        if (null !== self::$last && $now - self::$last < self::INTERVAL_S) {
            return;
        }
        self::$last = $now;
        Logging::warn(Logging::MCP_LOGGER, 'MCP instrumentation fault in '.$what.', the message went through without it: '.Logging::describe($error));
    }

    /** Forget the last report, so a test sees the next one. */
    public static function reset(): void
    {
        self::$last = null;
    }
}
