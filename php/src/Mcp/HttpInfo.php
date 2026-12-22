<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/** The HTTP request (server side) or the server URL (client side) of one message. */
final class HttpInfo
{
    /** @var array<string, string> */
    public readonly array $headers;

    /**
     * @param array<string, string|list<string>> $headers     the request headers; the names are kept in lowercase, and a repeated header is joined with ", "
     * @param string|null                        $httpVersion the HTTP version (`1.1`, `2`), or null
     * @param string|null                        $url         client side: the server URL
     * @param string|null                        $peerAddress server side: the address of the connection peer, when the transport gives it; it is the client only when no proxy sits in between
     */
    public function __construct(
        array $headers = [],
        public readonly ?string $httpVersion = null,
        public readonly ?string $url = null,
        public readonly ?string $peerAddress = null,
    ) {
        $lower = [];
        foreach ($headers as $name => $value) {
            $lower[strtolower((string) $name)] = \is_array($value) ? implode(', ', $value) : $value;
        }
        $this->headers = $lower;
    }

    /** Client side: only the server URL is known. */
    public static function forUrl(string $url): self
    {
        return new self([], null, $url, null);
    }

    public function header(string $name): ?string
    {
        return $this->headers[strtolower($name)] ?? null;
    }

    /** The client behind any proxy: X-Forwarded-For, then Forwarded, then the peer. */
    public function clientAddress(): ?string
    {
        $forwardedFor = $this->header('x-forwarded-for');
        if (null !== $forwardedFor && '' !== $forwardedFor) {
            $first = trim(explode(',', $forwardedFor, 2)[0]);
            if ('' !== $first) {
                return $first;
            }
        }
        $forwarded = $this->header('forwarded');
        if (null !== $forwarded && '' !== $forwarded) {
            $address = self::forwardedForNode($forwarded);
            if (null !== $address && '' !== $address) {
                return $address;
            }
        }

        return null === $this->peerAddress || '' === $this->peerAddress ? null : $this->peerAddress;
    }

    /**
     * The host and port of the server URL; the port is the scheme default when
     * not given. Either can be null.
     *
     * @return array{0: ?string, 1: ?int}
     */
    public function serverAddress(): array
    {
        if (null === $this->url || '' === $this->url) {
            return [null, null];
        }
        $parts = parse_url($this->url);
        if (false === $parts) {
            return [null, null];
        }
        $host = $parts['host'] ?? null;
        if (null !== $host && str_starts_with($host, '[') && str_ends_with($host, ']')) {
            $host = substr($host, 1, -1);
        }
        $port = $parts['port'] ?? null;
        $scheme = strtolower($parts['scheme'] ?? '');
        if (null === $port && ('http' === $scheme || 'https' === $scheme)) {
            $port = 'https' === $scheme ? 443 : 80;
        }

        return [null === $host || '' === $host ? null : $host, $port];
    }

    /** The first `for=` node of a Forwarded header, without its port. */
    public static function forwardedForNode(string $value): ?string
    {
        if (1 !== preg_match('/(?:^|[;,]\s*)for=("?)([^;,"]+)\1/i', $value, $match)) {
            return null;
        }
        $node = trim($match[2]);
        if (str_starts_with($node, '[')) {
            // An IPv6 node is bracketed; the port follows the closing bracket.
            $end = strpos($node, ']');

            return false !== $end && $end > 0 ? substr($node, 1, $end - 1) : null;
        }
        $colon = strrpos($node, ':');
        if (false === $colon) {
            return $node;
        }
        $host = substr($node, 0, $colon);

        return '' === $host ? $node : $host;
    }
}
