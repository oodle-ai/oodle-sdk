<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * Attribute values.
 *
 * The core keeps the attributes of a message in a plain map (string, int,
 * float, bool, or a homogeneous list of one of those), as the other
 * languages do, and gives that map to the OpenTelemetry API as it is.
 *
 * @internal
 */
final class Attrs
{
    private function __construct()
    {
    }

    private static function kind(mixed $value): ?string
    {
        return match (true) {
            \is_string($value) => 'string',
            \is_bool($value) => 'bool',
            \is_int($value), \is_float($value) => 'number',
            default => null,
        };
    }

    /**
     * The map as the OpenTelemetry API types it: every value is already an
     * attribute value, so only the types change.
     *
     * @param array<string, mixed> $values
     *
     * @return array<non-empty-string, bool|int|float|string|array<mixed>|null>
     */
    public static function otel(array $values): array
    {
        $out = [];
        foreach ($values as $key => $value) {
            if ('' !== $key && (null === $value || \is_scalar($value) || \is_array($value))) {
                $out[$key] = $value;
            }
        }

        return $out;
    }

    /** A string, number, boolean, or a homogeneous list of one of those. */
    public static function isAttributeValue(mixed $value): bool
    {
        if (null !== self::kind($value)) {
            return true;
        }
        if (!\is_array($value) || !array_is_list($value)) {
            return false;
        }
        // An empty list is a valid attribute value.
        $first = null;
        foreach ($value as $item) {
            $kind = self::kind($item);
            if (null === $kind) {
                return false;
            }
            $first ??= $kind;
            if ($first !== $kind) {
                return false;
            }
        }

        return true;
    }
}
