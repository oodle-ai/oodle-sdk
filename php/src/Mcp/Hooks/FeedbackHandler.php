<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Schema\JsonRpc\Request;
use Mcp\Schema\JsonRpc\Response;
use Mcp\Schema\Request\CallToolRequest;
use Mcp\Server\Handler\Request\RequestHandlerInterface;
use Mcp\Server\Session\SessionInterface;

/**
 * Answers the calls of the feedback tools with the reply of the core, before
 * the library looks for a registered tool of that name.
 *
 * @implements RequestHandlerInterface<RewrittenResult>
 *
 * @internal
 */
final class FeedbackHandler implements RequestHandlerInterface
{
    public function __construct(private readonly ServerHook $hook)
    {
    }

    public function supports(Request $request): bool
    {
        return $request instanceof CallToolRequest && $this->hook->isFeedbackTool($request->name);
    }

    /**
     * @return Response<RewrittenResult>
     */
    public function handle(Request $request, SessionInterface $session): Response
    {
        \assert($request instanceof CallToolRequest);

        return $this->hook->feedbackResponse($request);
    }
}
