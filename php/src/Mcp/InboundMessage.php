<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Trace\SpanInterface;
use OpenTelemetry\Context\Context;
use OpenTelemetry\Context\ContextInterface;
use OpenTelemetry\Context\ContextKeyInterface;

/**
 * One message the server received.
 *
 * {@see self::dispatch()} is the request the handler must see, or null when
 * the core answered it itself (a feedback tool) and {@see self::answer()}
 * holds the reply. Run the handler in {@see self::context()}, then give its
 * reply to {@see self::complete()}.
 */
final class InboundMessage extends Operation
{
    /** @var ContextKeyInterface<InboundMessage>|null */
    private static ?ContextKeyInterface $key = null;

    /** @internal */
    public ?\stdClass $dispatch;

    /** @internal */
    public ?\stdClass $answer = null;

    /**
     * The message as received, to measure it again when the id arrives late.
     *
     * @internal
     */
    public ?\stdClass $received = null;

    /** @internal */
    public function __construct(
        private readonly ServerCore $server,
        MessageFacts $facts,
        SpanInterface $span,
        ContextInterface $context,
        TransportInfo $transport,
        ?\stdClass $dispatch,
        bool $traced,
        float $started,
    ) {
        parent::__construct($server, $facts, $span, $context, $transport, $traced, $started, false);
        $this->dispatch = $dispatch;
        if ($traced) {
            // The execute_tool helper finds the request it runs under here.
            $this->runContext = $context->with(self::key(), $this);
        }
    }

    /**
     * @return ContextKeyInterface<InboundMessage>
     *
     * @internal
     */
    public static function key(): ContextKeyInterface
    {
        /** @var ContextKeyInterface<InboundMessage> $key */
        $key = self::$key ??= Context::createKey('oodle_sdk.mcp.inbound');

        return $key;
    }

    /** The message whose handler runs in the given or the current context, if any. */
    public static function current(?ContextInterface $context = null): ?self
    {
        $value = ($context ?? Ctx::current())->get(self::key());

        return $value instanceof self ? $value : null;
    }

    /** The request the handler must see; null when the core answered it itself. */
    public function dispatch(): ?\stdClass
    {
        return $this->dispatch;
    }

    /** The reply the core made itself (a feedback tool), else null. */
    public function answer(): ?\stdClass
    {
        return $this->answer;
    }

    /**
     * Give the JSON-RPC id of the request when the library shows it to the
     * hook only with the reply. The hook gave {@see ServerCore::receive()} the
     * message with an `id` of null; this puts the real id on the span and
     * measures the request again with it. Call it before {@see self::complete()}.
     */
    public function setRequestId(string|int|null $id): void
    {
        if (!$this->traced || $this->isDone() || null === $id || null === $this->received) {
            return;
        }
        $message = clone $this->received;
        $message->id = $id;
        $requestId = Messages::requestId($message) ?? '';
        $this->facts->attributes[Semconv::JSONRPC_REQUEST_ID] = $requestId;
        $this->span->setAttribute(Semconv::JSONRPC_REQUEST_ID, $requestId);
        $this->measureRequest($message);
    }

    /**
     * Record the reply and give the reply the client must see. A null reply
     * means nothing came back (a notification); the core then uses its own
     * answer, if it has one.
     */
    public function complete(?\stdClass $reply): ?\stdClass
    {
        if (!$this->begin()) {
            return null === $reply ? null : clone $reply;
        }
        $seen = $reply ?? $this->answer;
        $this->recordReply($seen);
        $this->recordResultContent($seen);
        $out = $this->server->rewriteReply($this, $seen);
        $this->recordResponseSize($out);
        $this->finish();

        return $out;
    }
}
