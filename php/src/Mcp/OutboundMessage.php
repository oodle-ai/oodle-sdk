<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use OpenTelemetry\API\Trace\SpanInterface;
use OpenTelemetry\Context\ContextInterface;

/**
 * One message the client sends. {@see self::wire()} is the message to put on
 * the wire: the request with the trace context in `params._meta`.
 */
final class OutboundMessage extends Operation
{
    /** @internal */
    public function __construct(
        private readonly ClientCore $client,
        MessageFacts $facts,
        SpanInterface $span,
        ContextInterface $context,
        TransportInfo $transport,
        private readonly \stdClass $wire,
        bool $traced,
        float $started,
    ) {
        parent::__construct($client, $facts, $span, $context, $transport, $traced, $started, true);
    }

    public function wire(): \stdClass
    {
        return $this->wire;
    }

    /** Record the reply the server sent and give it to the caller unchanged. */
    public function complete(?\stdClass $reply): ?\stdClass
    {
        if (!$this->begin()) {
            return null === $reply ? null : clone $reply;
        }
        $this->client->learnFromReply($this, $reply);
        $this->recordReply($reply);
        $this->recordResultContent($reply);
        $this->recordResponseSize($reply);
        $this->finish();

        return null === $reply ? null : clone $reply;
    }

    /** The HTTP response ended the request without a JSON-RPC message. */
    public function failHttp(int $status, ?string $reason = null): void
    {
        if (!$this->begin()) {
            return;
        }
        $this->setError((string) $status, null === $reason || '' === $reason ? 'HTTP '.$status : $reason);
        $this->finish();
    }
}
