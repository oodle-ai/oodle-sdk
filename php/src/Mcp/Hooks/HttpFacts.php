<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Oodle\Sdk\Mcp\HttpInfo;
use Psr\Http\Message\ServerRequestInterface;

/**
 * The HTTP facts of the request a server handles now.
 *
 * The events of the MCP library do not carry the HTTP request, so the hook
 * learns it on its own: from the PSR-7 request a host gives it (directly or
 * through the PSR-15 middleware), else from `$_SERVER` under a web server
 * SAPI, where one process serves one request at a time.
 *
 * @internal
 */
final class HttpFacts
{
    /** @var list<HttpInfo> the requests the middleware handles now, innermost last */
    private array $stack = [];

    private ?HttpInfo $given = null;

    public function push(HttpInfo $info): void
    {
        $this->stack[] = $info;
    }

    public function pop(): void
    {
        array_pop($this->stack);
    }

    public function give(?HttpInfo $info): void
    {
        $this->given = $info;
    }

    /** The facts of the current request; null on stdio. */
    public function current(): ?HttpInfo
    {
        $top = $this->stack[\count($this->stack) - 1] ?? null;
        if (null !== $top) {
            return $top;
        }
        if (null !== $this->given) {
            return $this->given;
        }

        return self::fromServerGlobals();
    }

    public static function fromRequest(ServerRequestInterface $request): HttpInfo
    {
        $headers = [];
        foreach ($request->getHeaders() as $name => $values) {
            $headers[(string) $name] = implode(', ', $values);
        }
        $peer = $request->getServerParams()['REMOTE_ADDR'] ?? null;

        return new HttpInfo($headers, $request->getProtocolVersion(), null, \is_string($peer) ? $peer : null);
    }

    /**
     * The request of a web server SAPI, from `$_SERVER`. Null on the command
     * line, where a server speaks stdio or runs its own HTTP loop.
     */
    public static function fromServerGlobals(): ?HttpInfo
    {
        if (\in_array(\PHP_SAPI, ['cli', 'phpdbg', 'embed'], true) || !isset($_SERVER['REQUEST_METHOD'])) {
            return null;
        }
        $headers = [];
        foreach ($_SERVER as $key => $value) {
            if (!\is_string($value)) {
                continue;
            }
            $key = (string) $key;
            if (str_starts_with($key, 'HTTP_')) {
                $headers[str_replace('_', '-', strtolower(substr($key, 5)))] = $value;
            } elseif ('CONTENT_TYPE' === $key || 'CONTENT_LENGTH' === $key) {
                $headers[str_replace('_', '-', strtolower($key))] = $value;
            }
        }
        $protocol = $_SERVER['SERVER_PROTOCOL'] ?? null;
        $version = \is_string($protocol) && str_starts_with($protocol, 'HTTP/') ? substr($protocol, 5) : null;
        $peer = $_SERVER['REMOTE_ADDR'] ?? null;

        return new HttpInfo($headers, $version, null, \is_string($peer) ? $peer : null);
    }
}
