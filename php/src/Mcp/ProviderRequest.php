<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * What an attributes provider sees for one message.
 *
 * `params` has the intent value already removed; it and `meta` are JSON
 * objects decoded into PHP arrays. `headers` is empty on stdio and on the
 * client side; its names are in lowercase.
 */
final class ProviderRequest
{
    /**
     * @param array<string, mixed>  $params
     * @param array<string, mixed>  $meta
     * @param array<string, string> $headers
     */
    public function __construct(
        public readonly string $method,
        public readonly array $params,
        public readonly array $meta,
        public readonly ?string $toolName,
        public readonly ?string $promptName,
        public readonly ?string $clientName,
        public readonly ?string $clientVersion,
        public readonly ?string $sessionId,
        public readonly array $headers,
    ) {
    }

    /** One request header, by its name in any case. */
    public function header(string $name): ?string
    {
        return $this->headers[strtolower($name)] ?? null;
    }
}
