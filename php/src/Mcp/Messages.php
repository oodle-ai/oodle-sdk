<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;

/**
 * Reads of one JSON-RPC message.
 *
 * @internal
 */
final class Messages
{
    private function __construct()
    {
    }

    public static function paramsOf(\stdClass $message): \stdClass
    {
        return Json::obj(Json::get($message, 'params')) ?? new \stdClass();
    }

    public static function metaOf(\stdClass $params): \stdClass
    {
        return Json::obj(Json::get($params, '_meta')) ?? new \stdClass();
    }

    /**
     * JSON-RPC: a request without an id member is a notification. An id of
     * null is a request; the conventions only ask not to record that id.
     */
    public static function isNotification(\stdClass $message): bool
    {
        return !property_exists($message, 'id');
    }

    public static function requestId(\stdClass $message): ?string
    {
        $value = Json::get($message, 'id');
        if (null === $value) {
            return null;
        }
        if (\is_float($value) && is_finite($value) && floor($value) === $value) {
            return (string) (int) $value;
        }
        if (\is_bool($value)) {
            return $value ? 'true' : 'false';
        }
        if (\is_scalar($value)) {
            return (string) $value;
        }

        return Json::dumps($value);
    }

    /**
     * The message as a plain object, or null when it is not a JSON object.
     *
     * A hook can give a message as a JSON text, a decoded object or an array.
     */
    public static function asMessage(mixed $message): ?\stdClass
    {
        if (\is_string($message)) {
            try {
                $message = Json::parse($message);
            } catch (\JsonException) {
                return null;
            }
        }

        return Json::obj($message);
    }

    /**
     * The names in a listing (`tools`, `prompts`), as a set.
     *
     * @param list<mixed> $items
     *
     * @return array<string, true>
     */
    public static function namesIn(array $items): array
    {
        $names = [];
        foreach ($items as $item) {
            $name = Json::str(Json::get($item, 'name'));
            if (null !== $name) {
                $names[$name] = true;
            }
        }

        return $names;
    }
}
