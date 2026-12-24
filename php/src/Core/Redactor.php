<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Core;

/**
 * Redacts credential-like keys and values and binary content
 * (`spec/mcp/attributes.md`, section 6).
 */
final class Redactor
{
    /**
     * Normalized key suffixes that name a credential. A key matches when its
     * normalized form equals or ends with one of them.
     */
    public const CREDENTIAL_KEY_SUFFIXES = [
        'password',
        'passwd',
        'pwd',
        'secret',
        'token',
        'apikey',
        'accesskey',
        'secretkey',
        'privatekey',
        'authorization',
        'cookie',
        'credential',
        'credentials',
        'bearer',
    ];

    private const BINARY_ITEM_TYPES = ['image', 'audio'];

    /** @var list<string> */
    private readonly array $suffixes;

    /** @var array<string, true> */
    private readonly array $keep;

    /**
     * @param iterable<string> $extraKeys more keys to redact
     * @param iterable<string> $keepKeys  keys the credential rule must keep
     */
    public function __construct(iterable $extraKeys = [], iterable $keepKeys = [])
    {
        $suffixes = self::CREDENTIAL_KEY_SUFFIXES;
        foreach ($extraKeys as $key) {
            $suffixes[] = self::normalizeKey($key);
        }
        $this->suffixes = $suffixes;
        // The ends-with rule on "token" also hits pagination keys that a person
        // needs to debug a call. A kept key wins over the list.
        $keep = [];
        foreach ($keepKeys as $key) {
            $keep[self::normalizeKey($key)] = true;
        }
        $this->keep = $keep;
    }

    /** Lowercase a key and remove the separators, so `api_key` and `apiKey` meet. */
    public static function normalizeKey(string $key): string
    {
        return str_replace(['-', '_', ' '], '', strtolower($key));
    }

    public function isCredentialKey(string $key): bool
    {
        $norm = self::normalizeKey($key);
        if (isset($this->keep[$norm])) {
            return false;
        }
        foreach ($this->suffixes as $suffix) {
            if ('' !== $suffix && str_ends_with($norm, $suffix)) {
                return true;
            }
        }

        return false;
    }

    /** A copy of the value with secrets and binary data replaced. */
    public function redact(mixed $value): mixed
    {
        $object = Json::obj($value);
        if (null !== $object) {
            $out = new \stdClass();
            foreach (Json::entries($object) as $key => $item) {
                $out->{$key} = $this->isCredentialKey($key) ? Content::REDACTED : $this->redact($item);
            }
            self::omitBinary($object, $out);

            return $out;
        }
        $items = Json::lst($value);
        if (null !== $items) {
            $out = [];
            foreach ($items as $item) {
                $out[] = $this->redact($item);
            }

            return $out;
        }
        if (\is_string($value) && 1 === preg_match('/^(Bearer|Basic) \S+/', $value)) {
            return Content::REDACTED;
        }

        return $value;
    }

    private static function omitBinary(\stdClass $original, \stdClass $out): void
    {
        // Encoded binary data is large and tells a reader nothing. The type and
        // the MIME type stay, so the trace still shows what was sent.
        $data = Json::str(Json::get($original, 'data'));
        $type = Json::get($original, 'type');
        if (\is_string($type) && \in_array($type, self::BINARY_ITEM_TYPES, true) && null !== $data) {
            $out->data = '['.Content::charCount($data).' chars omitted]';
        }
        $blob = Json::str(Json::get($original, 'blob'));
        if (null !== $blob) {
            $out->blob = '['.Content::charCount($blob).' chars omitted]';
        }
    }
}
