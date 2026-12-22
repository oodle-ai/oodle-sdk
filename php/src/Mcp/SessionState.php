<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * What one MCP session remembers between messages.
 *
 * A client on a protocol revision before 2026-07-28 names itself only in
 * `initialize`. The session keeps that name, so every later span on stdio and
 * on a stateful HTTP session still names the client. The client side also
 * keeps the last listings, so the cardinality guard knows which tool and
 * prompt names the server has.
 */
final class SessionState
{
    public ?string $protocolVersion = null;
    public ?string $clientName = null;
    public ?string $clientVersion = null;

    /** @var array<string, true>|null */
    public ?array $knownTools = null;

    /** @var array<string, true>|null */
    public ?array $knownPrompts = null;

    public function __construct(public ?string $sessionId = null)
    {
    }
}
