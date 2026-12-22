<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Core;

/**
 * Serialization and limits for captured content.
 *
 * Content capture is on by default, so every captured value passes here
 * before it reaches a span. The rules are in `spec/mcp/attributes.md`, section
 * 6. Every language serializes the same way, so one fixture value has one
 * length in each. The unit of every limit is the Unicode code point.
 */
final class Content
{
    public const DEFAULT_MAX_CONTENT_CHARS = 4000;
    public const STATUS_DESCRIPTION_CHARS = 500;
    public const REDACTED = '[REDACTED]';

    private function __construct()
    {
    }

    /** The length of a UTF-8 string in Unicode code points. */
    public static function charCount(string $text): int
    {
        // Each code point has one byte that is not a continuation byte. This
        // needs no mbstring extension, which a host may not have.
        return \strlen($text) - (int) preg_match_all('/[\x80-\xBF]/', $text);
    }

    /** The first `$limit` code points of a UTF-8 string. */
    public static function take(string $text, int $limit): string
    {
        $limit = max($limit, 0);
        // A string of no more bytes than the limit has no more code points.
        if (\strlen($text) <= $limit) {
            return $text;
        }
        $length = \strlen($text);
        $seen = 0;
        for ($i = 0; $i < $length; ++$i) {
            // A cut inside a multi-byte sequence gives text that is not valid
            // UTF-8, and the other languages count code points.
            if ((\ord($text[$i]) & 0xC0) !== 0x80) {
                if ($seen === $limit) {
                    return substr($text, 0, $i);
                }
                ++$seen;
            }
        }

        return $text;
    }

    /** Cut a string to the limit and mark the cut with the original length. */
    public static function cut(string $text, int $limit): string
    {
        $length = self::charCount($text);
        if ($length <= $limit) {
            return $text;
        }

        return self::take($text, $limit).'... [cut from '.$length.' chars]';
    }

    /** Redact, serialize and cut one content value for a span attribute. */
    public static function contentAttribute(mixed $value, Redactor $redactor, int $limit): string
    {
        return self::cut(Json::dumps($redactor->redact($value)), $limit);
    }

    /** The text of the first text item in a tools/call content list, or empty. */
    public static function firstText(mixed $content): string
    {
        $items = Json::lst($content);
        if (null === $items) {
            return '';
        }
        foreach ($items as $item) {
            if ('text' === Json::get($item, 'type')) {
                return Json::str(Json::get($item, 'text')) ?? '';
            }
        }

        return '';
    }
}
