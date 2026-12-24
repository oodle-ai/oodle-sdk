<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * What the core learned about one message before the span started.
 *
 * @internal
 */
final class MessageFacts
{
    public \stdClass $params;
    public \stdClass $meta;
    public ?string $toolName = null;
    public ?string $promptName = null;
    public ?string $intent = null;
    public ?string $clientName = null;
    public ?string $clientVersion = null;

    /** @var array<string, mixed> */
    public array $domain = [];

    /** @var array<string, mixed> */
    public array $attributes = [];

    public function __construct(public readonly string $method)
    {
        $this->params = new \stdClass();
        $this->meta = new \stdClass();
    }
}
