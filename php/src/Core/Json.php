<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Core;

/**
 * Compact JSON, written and read the way the other languages of the SDK do it.
 *
 * A JSON object is a `\stdClass` (its properties keep the key order), a JSON
 * array is a PHP list, and the scalars are PHP scalars. A PHP array with
 * string keys is also written as an object, but the core never reads one as
 * an object: an empty PHP array cannot tell `{}` from `[]`. The writer gives
 * no whitespace between tokens and keeps non-ASCII characters as they are, so
 * one value has one length in every language (`spec/mcp/attributes.md`,
 * section 6).
 */
final class Json
{
    private const FLAGS = \JSON_UNESCAPED_SLASHES
        | \JSON_UNESCAPED_UNICODE
        | \JSON_UNESCAPED_LINE_TERMINATORS
        | \JSON_PRESERVE_ZERO_FRACTION
        | \JSON_INVALID_UTF8_SUBSTITUTE
        | \JSON_PARTIAL_OUTPUT_ON_ERROR;

    private function __construct()
    {
    }

    /** Serialize compactly. A value JSON cannot hold is written as well as it can be. */
    public static function dumps(mixed $value): string
    {
        $text = json_encode($value, self::FLAGS);

        return false === $text ? 'null' : $text;
    }

    /** The size of a message in bytes: compact JSON, encoded as UTF-8. */
    public static function byteSize(mixed $message): int
    {
        return \strlen(self::dumps($message));
    }

    /**
     * Parse one JSON text. Objects become `\stdClass` and keep their key order.
     *
     * @throws \JsonException when the text is not valid JSON
     */
    public static function parse(string $text): mixed
    {
        return json_decode($text, false, 512, \JSON_THROW_ON_ERROR);
    }

    /**
     * A JSON object as the plain PHP array a host callback reads.
     *
     * @return array<string, mixed>
     */
    public static function plain(\stdClass $value): array
    {
        $decoded = json_decode(self::dumps($value), true);
        $out = [];
        if (\is_array($decoded)) {
            foreach ($decoded as $key => $item) {
                $out[(string) $key] = $item;
            }
        }

        return $out;
    }

    /** A deep copy of a JSON value, so a change to the copy never reaches the original. */
    public static function copy(mixed $value): mixed
    {
        if ($value instanceof \stdClass) {
            $out = new \stdClass();
            foreach (get_object_vars($value) as $key => $item) {
                $out->{(string) $key} = self::copy($item);
            }

            return $out;
        }
        if (\is_array($value)) {
            $out = [];
            foreach ($value as $key => $item) {
                $out[$key] = self::copy($item);
            }

            return $out;
        }

        return $value;
    }

    /**
     * The value as a JSON object (a shallow copy), or null when it is not one.
     *
     * An array with string keys counts as an object, so a value a host built
     * as a PHP array still reads.
     */
    public static function obj(mixed $value): ?\stdClass
    {
        if ($value instanceof \stdClass) {
            return clone $value;
        }
        if (\is_array($value) && [] !== $value && !array_is_list($value)) {
            $out = new \stdClass();
            foreach ($value as $key => $item) {
                $out->{(string) $key} = $item;
            }

            return $out;
        }

        return null;
    }

    /**
     * The value as a JSON array (a copy), or null when it is not one.
     *
     * @return list<mixed>|null
     */
    public static function lst(mixed $value): ?array
    {
        if (\is_array($value) && array_is_list($value)) {
            return $value;
        }

        return null;
    }

    /** The value as a string, or null when it is not one. */
    public static function str(mixed $value): ?string
    {
        return \is_string($value) ? $value : null;
    }

    /** The member of an object, or null when the value is not an object or lacks the key. */
    public static function get(mixed $object, string $key): mixed
    {
        if ($object instanceof \stdClass) {
            return property_exists($object, $key) ? $object->{$key} : null;
        }
        if (\is_array($object) && !array_is_list($object)) {
            return $object[$key] ?? null;
        }

        return null;
    }

    /** Whether an object has the key. */
    public static function has(mixed $object, string $key): bool
    {
        if ($object instanceof \stdClass) {
            return property_exists($object, $key);
        }

        return \is_array($object) && !array_is_list($object) && \array_key_exists($key, $object);
    }

    /**
     * The members of an object, in order, with string keys.
     *
     * @return array<string, mixed>
     */
    public static function entries(\stdClass $object): array
    {
        $out = [];
        foreach (get_object_vars($object) as $key => $value) {
            $out[(string) $key] = $value;
        }

        return $out;
    }

    /** A short name for the type of a value, for log lines. */
    public static function typeName(mixed $value): string
    {
        return match (true) {
            null === $value => 'null',
            $value instanceof \stdClass => 'object',
            \is_array($value) => array_is_list($value) ? 'array' : 'object',
            \is_string($value) => 'string',
            \is_int($value), \is_float($value) => 'number',
            \is_bool($value) => 'boolean',
            default => get_debug_type($value),
        };
    }
}
