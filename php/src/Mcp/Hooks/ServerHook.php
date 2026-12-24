<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Schema\JsonRpc\Error;
use Mcp\Schema\JsonRpc\Notification;
use Mcp\Schema\JsonRpc\Request;
use Mcp\Schema\JsonRpc\Response;
use Mcp\Schema\Request\CallToolRequest;
use Mcp\Server\Event\ErrorEvent;
use Mcp\Server\Event\NotificationEvent;
use Mcp\Server\Event\RequestEvent;
use Mcp\Server\Event\ResponseEvent;
use Mcp\Server\Session\SessionInterface;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Mcp\Ctx;
use Oodle\Sdk\Mcp\InboundMessage;
use Oodle\Sdk\Mcp\ServerCore;
use Oodle\Sdk\Mcp\SessionState;
use Oodle\Sdk\Mcp\TransportInfo;
use Oodle\Sdk\Semconv;
use Psr\Http\Message\ServerRequestInterface;
use Psr\Http\Server\MiddlewareInterface;

/**
 * The server hook of the MCP PHP SDK: it feeds the core from the events of
 * the library and runs each handler in the context of its span.
 *
 * {@see \Oodle\Sdk\Mcp\OodleMcp::instrument()} builds it and connects it to a
 * server builder. The library dispatches a `RequestEvent` before it starts the
 * handler fiber, and a `ResponseEvent` or an `ErrorEvent` with the reply; the
 * hook starts the span on the first and ends it on the second. Between the
 * two, the fiber context of the library runs the handler with the span
 * current.
 */
final class ServerHook
{
    /** @var \WeakMap<Request, InboundMessage> */
    private \WeakMap $inbound;

    /** The message whose handler fiber the library starts next. */
    private ?InboundMessage $pending = null;

    private readonly HttpFacts $http;

    /** @internal */
    public function __construct(private readonly ServerCore $core)
    {
        $this->inbound = new \WeakMap();
        $this->http = new HttpFacts();
    }

    /** The core, for the host API: `recordFeedback`, `setIntent`, `toolSpan`. */
    public function core(): ServerCore
    {
        return $this->core;
    }

    /**
     * Give the HTTP request the server handles now, for a server that runs
     * its own HTTP loop on the command line. Under a web server SAPI the hook
     * reads the request from `$_SERVER` without this call. Null forgets it.
     */
    public function setHttpRequest(?ServerRequestInterface $request): void
    {
        $this->http->give(null === $request ? null : HttpFacts::fromRequest($request));
    }

    /**
     * A PSR-15 middleware that gives the hook each HTTP request: put it in the
     * middleware list of the streamable HTTP transport.
     */
    public function middleware(): MiddlewareInterface
    {
        return new HttpMiddleware($this->http);
    }

    // --- events ----------------------------------------------------------------

    /** @internal */
    public function onRequest(RequestEvent $event): void
    {
        Faults::call('the request event', function () use ($event): void {
            $request = $event->getRequest();
            $message = self::messageOf($request);
            $inbound = $this->core->receive($message, $this->transportFor($event->getSession()), Ctx::current());
            $dispatch = $inbound->dispatch();
            if (null !== $dispatch && null !== $inbound->facts->intent) {
                // The intent left the arguments: the handler and its schema check
                // must not see it.
                $request = $request::fromArray([
                    'jsonrpc' => '2.0',
                    'id' => $request->getId(),
                    'method' => $request::getMethod(),
                    'params' => Json::obj(Json::get($dispatch, 'params')) ?? new \stdClass(),
                ]);
                $event->setRequest($request);
            }
            $this->inbound[$request] = $inbound;
            $this->pending = $inbound;
        });
    }

    /** @internal */
    public function onResponse(ResponseEvent $event): void
    {
        Faults::call('the response event', function () use ($event): void {
            $inbound = $this->take($event->getRequest());
            if (null === $inbound) {
                return;
            }
            $response = $event->getResponse();
            $reply = self::messageOf($response);
            $out = $inbound->complete($reply);
            $result = Json::obj(Json::get($out, 'result'));
            if (null !== $result && Json::dumps($out) !== Json::dumps($reply)) {
                $event->setResponse(new Response($response->getId(), new RewrittenResult($result)));
            }
        });
    }

    /** @internal */
    public function onError(ErrorEvent $event): void
    {
        Faults::call('the error event', function () use ($event): void {
            $inbound = $this->take($event->getRequest());
            if (null === $inbound) {
                return;
            }
            $inbound->complete(self::messageOf($event->getError()));
        });
    }

    /** @internal */
    public function onNotification(NotificationEvent $event): void
    {
        if (!$this->core->settings->traceNotifications) {
            return;
        }
        Faults::call('the notification event', function () use ($event): void {
            $message = self::messageOf($event->getNotification());
            $this->core->receive($message, $this->transportFor($event->getSession()), Ctx::current())->complete(null);
        });
    }

    /**
     * The handler of the message whose fiber the library starts now, run in
     * the context of its span. Called in the caller's context, before the
     * fiber starts.
     *
     * @template T
     *
     * @param \Closure(): T $handler
     *
     * @return \Closure(): T
     *
     * @internal
     */
    public function wrapHandler(\Closure $handler): \Closure
    {
        $inbound = $this->pending;
        $this->pending = null;
        // A fiber starts with no context of its own. Without a message (a
        // fault of the SDK, a request it does not trace) the handler gets the
        // caller's context, so a span it opens still has a parent and the API
        // does not warn.
        $context = null !== $inbound ? $inbound->context() : Ctx::current();

        return static function () use ($handler, $context): mixed {
            $scope = $context->activate();
            try {
                return $handler();
            } finally {
                $scope->detach();
            }
        };
    }

    /**
     * The reply of the core to a call of a feedback tool.
     *
     * @return Response<RewrittenResult>
     *
     * @internal
     */
    public function feedbackResponse(CallToolRequest $request): Response
    {
        $inbound = $this->inbound[$request] ?? null;
        $answer = Json::obj(Json::get($inbound?->answer(), 'result'));
        if (null === $answer) {
            // The request event did not reach the core: record the report
            // without the request span.
            $answer = $this->core->recordFeedback($request->name, $request->arguments);
        }

        return new Response($request->getId(), new RewrittenResult($answer));
    }

    /** @internal */
    public function isFeedbackTool(string $name): bool
    {
        return $this->core->feedback()->isFeedbackTool($name);
    }

    // --- helpers ---------------------------------------------------------------

    private function take(Request $request): ?InboundMessage
    {
        $inbound = $this->inbound[$request] ?? null;
        if (null === $inbound) {
            return null;
        }
        unset($this->inbound[$request]);
        if ($this->pending === $inbound) {
            $this->pending = null;
        }

        return $inbound;
    }

    private function transportFor(SessionInterface $session): TransportInfo
    {
        $http = $this->http->current();
        $state = new SessionState(null === $http ? null : $http->header('mcp-session-id'));
        // The library keeps what `initialize` said in the session, also across
        // the processes of a web server.
        $clientInfo = $session->get('client_info');
        $name = Json::get($clientInfo, 'name');
        if (\is_string($name) && '' !== $name) {
            $state->clientName = $name;
            $version = Json::get($clientInfo, 'version');
            $state->clientVersion = \is_string($version) ? $version : null;
        }
        $protocolVersion = $session->get('protocol_version');
        if (\is_string($protocolVersion)) {
            $state->protocolVersion = $protocolVersion;
        }

        return null === $http ? TransportInfo::stdio($state) : TransportInfo::http($http, $state);
    }

    /**
     * A message of the library as the JSON object the core reads.
     *
     * @param Request|Notification|Response<mixed>|Error $message
     */
    private static function messageOf(Request|Notification|Response|Error $message): \stdClass
    {
        $decoded = Json::obj(Json::parse(Json::dumps($message))) ?? new \stdClass();
        $params = Json::obj(Json::get($decoded, 'params'));
        if (null !== $params && Semconv::METHOD_TOOLS_CALL === Json::get($decoded, 'method') && [] === Json::get($params, 'arguments')) {
            // A PHP array cannot tell {} from []: the arguments of a tool call
            // are an object on the wire.
            $params->arguments = new \stdClass();
            $decoded->params = $params;
        }

        return $decoded;
    }
}
