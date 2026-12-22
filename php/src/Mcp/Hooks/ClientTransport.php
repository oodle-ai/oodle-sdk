<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Client\State\ClientStateInterface;
use Mcp\Client\Transport\TransportInterface;
use Mcp\Schema\JsonRpc\Error;
use Mcp\Schema\JsonRpc\Response;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Mcp\ClientCore;
use Oodle\Sdk\Mcp\CoreBase;
use Oodle\Sdk\Mcp\Ctx;
use Oodle\Sdk\Mcp\Messages;
use Oodle\Sdk\Mcp\OutboundMessage;
use Oodle\Sdk\Mcp\TransportInfo;
use OpenTelemetry\Context\ContextInterface;

/**
 * A client transport of the MCP PHP SDK with a span around each message.
 *
 * It wraps the transport the host gives the client: each request and
 * notification gets a CLIENT span and the trace context in `params._meta`
 * (rule P1), and each reply ends the span of its request.
 *
 * @internal
 */
class ClientTransport implements TransportInterface
{
    /** @var array<string, OutboundMessage> the requests that wait for a reply, by id */
    private array $pending = [];

    /**
     * The caller's context. The client sends from a fiber of its own, which
     * has no context; the context of the code that called the client is read
     * before the fiber starts.
     */
    private ?ContextInterface $ambient = null;

    private ?float $connectedAt = null;

    public function __construct(
        private readonly ClientCore $core,
        protected readonly TransportInterface $inner,
        private readonly TransportInfo $info,
    ) {
    }

    public function connect(): void
    {
        $this->connectedAt = CoreBase::now();
        $previous = $this->ambient;
        $this->ambient = Ctx::current();
        try {
            $this->inner->connect();
        } finally {
            $this->ambient = $previous;
        }
    }

    public function send(string $data): void
    {
        $outbound = Faults::call('a client message', fn (): ?OutboundMessage => $this->start($data));
        if (null === $outbound) {
            $this->inner->send($data);

            return;
        }
        $wire = Json::dumps($outbound->wire());
        try {
            $this->inner->send($wire);
        } catch (\Throwable $e) {
            Faults::call('a client failure', function () use ($outbound, $e): void {
                $this->forget($outbound);
                $outbound->fail($e);
            });

            throw $e;
        }
        if (!$this->isPending($outbound)) {
            // A notification gets no reply.
            Faults::call('a client notification', static fn (): ?\stdClass => $outbound->complete(null));
        }
    }

    public function runRequest(\Fiber $fiber, ?callable $onProgress = null): Response|Error
    {
        $previous = $this->ambient;
        $this->ambient = Ctx::current();
        $before = $this->pending;
        try {
            $result = $this->inner->runRequest($fiber, $onProgress);
        } catch (\Throwable $e) {
            Faults::call('a client failure', function () use ($before, $e): void {
                foreach ($this->startedSince($before) as $outbound) {
                    $this->forget($outbound);
                    $outbound->fail($e);
                }
            });

            throw $e;
        } finally {
            $this->ambient = $previous;
        }
        Faults::call('a client reply', function () use ($before, $result): void {
            // A reply that the transport made itself (a timeout, a lost
            // connection, an HTTP error) never reaches the message listener.
            foreach ($this->startedSince($before) as $outbound) {
                $this->forget($outbound);
                if ($result instanceof Error && 1 === preg_match('/^Server answered with HTTP (\d+)/', $result->message, $match)) {
                    // The HTTP response ended the request without a JSON-RPC message.
                    $outbound->failHttp((int) $match[1], $result->message);
                    continue;
                }
                $reply = Json::obj(Json::parse(Json::dumps($result))) ?? new \stdClass();
                $id = Json::get($outbound->wire(), 'id');
                if (null !== $id) {
                    $reply->id = $id;
                }
                $outbound->complete($reply);
            }
        });

        return $result;
    }

    public function close(): void
    {
        try {
            $this->inner->close();
        } finally {
            Faults::call('the end of a client session', function (): void {
                foreach ($this->pending as $outbound) {
                    $outbound->fail(new \RuntimeException('The transport closed before the reply came.'));
                }
                $this->pending = [];
                if (null !== $this->connectedAt) {
                    $this->core->recordSessionEnd($this->info, CoreBase::now() - $this->connectedAt);
                    $this->connectedAt = null;
                }
            });
        }
    }

    public function onInitialize(callable $callback): void
    {
        $this->inner->onInitialize($callback);
    }

    public function onMessage(callable $callback): void
    {
        $this->inner->onMessage(function (string $message) use ($callback): void {
            Faults::call('a client reply', fn () => $this->received($message));
            $callback($message);
        });
    }

    public function onError(callable $callback): void
    {
        $this->inner->onError($callback);
    }

    public function onClose(callable $callback): void
    {
        $this->inner->onClose($callback);
    }

    public function setState(ClientStateInterface $state): void
    {
        $this->inner->setState($state);
    }

    /** The transport this one wraps. */
    public function inner(): TransportInterface
    {
        return $this->inner;
    }

    private function start(string $data): ?OutboundMessage
    {
        $message = Messages::asMessage($data);
        if (null === $message || !\is_string(Json::get($message, 'method'))) {
            // A reply to a request of the server: no span of its own.
            return null;
        }
        $ambient = null !== \Fiber::getCurrent() ? $this->ambient : null;
        $outbound = $this->core->send($message, $this->info, null, $ambient);
        $id = Messages::requestId($message);
        if (!Messages::isNotification($message) && null !== $id) {
            $this->pending[$id] = $outbound;
        }

        return $outbound;
    }

    private function received(string $message): void
    {
        $reply = Messages::asMessage($message);
        if (null === $reply || Json::has($reply, 'method')) {
            return;
        }
        $id = Messages::requestId($reply);
        $outbound = null === $id ? null : ($this->pending[$id] ?? null);
        if (null === $outbound) {
            return;
        }
        $this->forget($outbound);
        $outbound->complete($reply);
    }

    private function isPending(OutboundMessage $outbound): bool
    {
        return \in_array($outbound, $this->pending, true);
    }

    private function forget(OutboundMessage $outbound): void
    {
        $key = array_search($outbound, $this->pending, true);
        if (false !== $key) {
            unset($this->pending[$key]);
        }
    }

    /**
     * @param array<string, OutboundMessage> $before
     *
     * @return list<OutboundMessage>
     */
    private function startedSince(array $before): array
    {
        $out = [];
        foreach ($this->pending as $outbound) {
            if (!\in_array($outbound, $before, true)) {
                $out[] = $outbound;
            }
        }

        return $out;
    }
}
