<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Psr\Http\Message\ResponseInterface;
use Psr\Http\Message\ServerRequestInterface;
use Psr\Http\Server\MiddlewareInterface;
use Psr\Http\Server\RequestHandlerInterface;

/**
 * Gives the server hook the HTTP request while the transport handles it.
 *
 * @internal
 */
final class HttpMiddleware implements MiddlewareInterface
{
    public function __construct(private readonly HttpFacts $facts)
    {
    }

    public function process(ServerRequestInterface $request, RequestHandlerInterface $handler): ResponseInterface
    {
        $this->facts->push(HttpFacts::fromRequest($request));
        try {
            return $handler->handle($request);
        } finally {
            $this->facts->pop();
        }
    }
}
