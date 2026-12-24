<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Semconv;

/**
 * The transport one message arrived on, or goes out on.
 *
 * The library hooks build this from the MCP library they wrap; the core reads
 * it and never touches the library. That split keeps the core pure, so the
 * golden fixtures can drive it without a live library.
 */
final class TransportInfo
{
    public const STDIO = 'stdio';
    public const STREAMABLE_HTTP = 'streamable_http';

    public readonly SessionState $session;

    /**
     * @param string            $kind        {@see self::STDIO} or {@see self::STREAMABLE_HTTP}
     * @param HttpInfo|null     $http        the HTTP facts, or null on stdio
     * @param SessionState|null $session     the session state, shared by the messages of one session; null gives a new state for this message alone
     * @param bool              $sessionTask true when the server handles every message of the session in one task that the first request started; the ambient context of that task belongs to the first request, so the core must not read it
     */
    public function __construct(
        public readonly string $kind,
        public readonly ?HttpInfo $http = null,
        ?SessionState $session = null,
        public readonly bool $sessionTask = false,
    ) {
        $this->session = $session ?? new SessionState();
    }

    public static function stdio(?SessionState $session = null): self
    {
        return new self(self::STDIO, null, $session);
    }

    public static function http(?HttpInfo $http, ?SessionState $session = null): self
    {
        return new self(self::STREAMABLE_HTTP, $http, $session);
    }

    public function isHttp(): bool
    {
        return self::STDIO !== $this->kind;
    }

    public function networkTransport(): string
    {
        return $this->isHttp() ? Semconv::TRANSPORT_TCP : Semconv::TRANSPORT_PIPE;
    }
}
