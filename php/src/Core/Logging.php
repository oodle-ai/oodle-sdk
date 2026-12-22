<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Core;

use Psr\Log\LoggerInterface;

/**
 * The few log lines the SDK writes, behind one small interface.
 *
 * The logger names and levels are part of the contract (`spec/fixtures`):
 * `oodle_sdk.mcp.feedback` carries one INFO line per feedback report, and
 * `oodle_sdk.mcp` carries WARNING lines about configuration faults.
 *
 * By default the lines go to `error_log()`: on the command line that is the
 * standard error stream, so a stdio server keeps its standard output clean.
 * {@see self::setLogger()} sends them to a PSR-3 logger, with the logger name
 * in the context under `logger`; {@see self::setSink()} sends them anywhere.
 */
final class Logging
{
    public const MCP_LOGGER = 'oodle_sdk.mcp';
    public const FEEDBACK_LOGGER = 'oodle_sdk.mcp.feedback';

    public const INFO = 'INFO';
    public const WARNING = 'WARNING';

    /** @var (\Closure(string, string, string): void)|null */
    private static ?\Closure $sink = null;

    private function __construct()
    {
    }

    /**
     * Route the SDK's log lines. The sink gets the logger name, the level
     * (`INFO` or `WARNING`) and the message. Null restores the default.
     *
     * @param (callable(string, string, string): void)|null $sink
     */
    public static function setSink(?callable $sink): void
    {
        self::$sink = null === $sink ? null : $sink(...);
    }

    /** Send the SDK's log lines to a PSR-3 logger. Null restores the default. */
    public static function setLogger(?LoggerInterface $logger): void
    {
        if (null === $logger) {
            self::$sink = null;

            return;
        }
        self::$sink = static function (string $name, string $level, string $message) use ($logger): void {
            if (self::WARNING === $level) {
                $logger->warning($message, ['logger' => $name]);
            } else {
                $logger->info($message, ['logger' => $name]);
            }
        };
    }

    public static function info(string $logger, string $message): void
    {
        self::write($logger, self::INFO, $message);
    }

    public static function warn(string $logger, string $message): void
    {
        self::write($logger, self::WARNING, $message);
    }

    private static function write(string $logger, string $level, string $message): void
    {
        $sink = self::$sink;
        try {
            if (null !== $sink) {
                $sink($logger, $level, $message);

                return;
            }
            error_log($logger.' '.$level.': '.$message);
        } catch (\Throwable) {
            // A log line must never fail the call that writes it.
        }
    }

    /** The class name and message of an exception, for a log line. */
    public static function describe(\Throwable $error): string
    {
        $message = $error->getMessage();

        return self::errorType($error).('' === $message ? '' : ': '.$message);
    }

    /** The class name of an exception without its namespace, for `error.type`. */
    public static function errorType(\Throwable $error): string
    {
        $class = $error::class;
        // An anonymous class has a generated name; its parent names the kind of failure.
        if (str_contains($class, '@anonymous')) {
            $parent = get_parent_class($error);
            $class = false === $parent ? 'Exception' : $parent;
        }
        $slash = strrpos($class, '\\');

        return false === $slash ? $class : substr($class, $slash + 1);
    }

    /** The message of an exception, for a span status description. */
    public static function errorMessage(\Throwable $error): string
    {
        return $error->getMessage();
    }
}
