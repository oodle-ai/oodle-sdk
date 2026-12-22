<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Server\Event\ErrorEvent;
use Mcp\Server\Event\NotificationEvent;
use Mcp\Server\Event\RequestEvent;
use Mcp\Server\Event\ResponseEvent;
use Psr\EventDispatcher\EventDispatcherInterface;

/**
 * The event dispatcher the hook gives the server builder. It sends each
 * event to the dispatcher the host set, if any, and feeds the hook.
 *
 * The hook sees a request before the host's listeners, so they see the
 * request the handler sees, without the intent. It sees a reply after them,
 * so the client gets the hook's rewrite of the host's reply.
 *
 * @internal
 */
final class EventDispatcher implements EventDispatcherInterface
{
    public function __construct(
        private readonly ServerHook $hook,
        private readonly ?EventDispatcherInterface $inner,
    ) {
    }

    /** The hook this dispatcher feeds. */
    public function hook(): ServerHook
    {
        return $this->hook;
    }

    public function dispatch(object $event): object
    {
        if ($event instanceof RequestEvent) {
            $this->hook->onRequest($event);

            return $this->forward($event);
        }
        $event = $this->forward($event);
        if ($event instanceof ResponseEvent) {
            $this->hook->onResponse($event);
        } elseif ($event instanceof ErrorEvent) {
            $this->hook->onError($event);
        } elseif ($event instanceof NotificationEvent) {
            $this->hook->onNotification($event);
        }

        return $event;
    }

    /**
     * @template T of object
     *
     * @param T $event
     *
     * @return T
     */
    private function forward(object $event): object
    {
        if (null === $this->inner) {
            return $event;
        }
        $dispatched = $this->inner->dispatch($event);

        return $dispatched instanceof $event ? $dispatched : $event;
    }
}
