<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Trace\Span;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\ContextInterface;

/**
 * The client side of the MCP module.
 *
 * ```php
 * $outbound = $core->send($message, $transport);
 * $scope = $outbound->context()->activate();
 * try {
 *     $reply = $transport->post($outbound->wire());
 * } finally {
 *     $scope->detach();
 * }
 * $outbound->complete($reply);
 * ```
 */
final class ClientCore extends CoreBase
{
    public function __construct(McpConfig|Settings|null $config = null, ?CoreOptions $options = null)
    {
        parent::__construct($config, $options);
    }

    /**
     * Start one outgoing message. {@see OutboundMessage::wire()} of the result
     * goes on the wire.
     *
     * @param bool|null             $notification whether the message is a notification; null decides by the `id`
     * @param ContextInterface|null $ambient      the caller's context; null reads the current one
     */
    public function send(\stdClass $message, TransportInfo $transport, ?bool $notification = null, ?ContextInterface $ambient = null): OutboundMessage
    {
        $started = self::now();
        $method = Json::str(Json::get($message, 'method')) ?? '';
        $params = Messages::paramsOf($message);
        $meta = Messages::metaOf($params);
        $isNotification = $notification ?? Messages::isNotification($message);
        $traced = !$isNotification || $this->settings->traceNotifications;

        $toolName = Semconv::METHOD_TOOLS_CALL === $method ? Json::str(Json::get($params, 'name')) : null;
        $promptName = Semconv::METHOD_PROMPTS_GET === $method ? Json::str(Json::get($params, 'name')) : null;
        $session = $transport->session;

        $facts = new MessageFacts($method);
        $facts->params = $params;
        $facts->meta = $meta;
        $facts->toolName = $toolName;
        $facts->promptName = $promptName;
        $ambient ??= Ctx::current();
        $span = Span::getInvalid();
        $context = $ambient;
        if ($traced) {
            $facts->domain = $this->domain->forMessage(
                $this->domain->hasProvider()
                    ? new ProviderRequest($method, self::plain($params), self::plain($meta), $toolName, $promptName, null, null, $session->sessionId, [])
                    : null,
                $ambient,
            );
            $attrs = $facts->domain;
            foreach ($this->targetAttributes($facts, $transport) as $key => $value) {
                $attrs[$key] = $value;
            }
            self::requestIdAttr($message, $attrs);
            // The order of spec section 8: a 2026-07-28 request names its
            // version in _meta, an older client names it in initialize.
            $version = Json::get($meta, Semconv::META_PROTOCOL_VERSION);
            if (!\is_string($version)) {
                $version = Semconv::METHOD_INITIALIZE === $method ? Json::get($params, 'protocolVersion') : $session->protocolVersion;
            }
            if (\is_string($version)) {
                $attrs[Semconv::MCP_PROTOCOL_VERSION] = $version;
            }
            if (null !== $transport->http) {
                [$host, $port] = $transport->http->serverAddress();
                if (null !== $host) {
                    $attrs[Semconv::SERVER_ADDRESS] = $host;
                    if (null !== $port) {
                        $attrs[Semconv::SERVER_PORT] = $port;
                    }
                }
            }
            $facts->attributes = $attrs;
            $span = $this->tracer()->spanBuilder(self::spanName($facts))
                ->setSpanKind(SpanKind::KIND_CLIENT)
                ->setParent($ambient)
                ->setAttributes($attrs)
                ->startSpan();
            $context = $ambient->withContextValue($span);
        }

        // The configured propagator writes the keys, so a deployment that uses
        // another format gets that format here too. The keys the propagator
        // owns are overwritten: a stale traceparent that the caller copied from
        // another message would break the trace in silence. Every other key
        // the caller set stays.
        $propagator = $this->propagator();
        $carrier = [];
        $propagator->inject($carrier, null, $context);
        $owned = array_fill_keys($propagator->fields(), true);
        $newMeta = new \stdClass();
        foreach (Json::entries($meta) as $key => $value) {
            if (!isset($owned[$key])) {
                $newMeta->{$key} = $value;
            }
        }
        if (\is_array($carrier)) {
            foreach ($carrier as $key => $value) {
                $newMeta->{(string) $key} = $value;
            }
        }
        $wire = clone $message;
        if ([] !== get_object_vars($newMeta)) {
            $wireParams = clone $params;
            $wireParams->_meta = $newMeta;
            $wire->params = $wireParams;
        }
        $outbound = new OutboundMessage($this, $facts, $span, $context, $transport, $wire, $traced, $started);
        $outbound->measureRequest($wire);

        return $outbound;
    }

    /** @internal */
    public function learnFromReply(OutboundMessage $op, ?\stdClass $reply): void
    {
        if (null === $reply) {
            return;
        }
        $result = Json::obj(Json::get($reply, 'result'));
        if (null === $result) {
            return;
        }
        $session = $op->transport()->session;
        $method = $op->facts->method;
        $version = Json::str(Json::get($result, 'protocolVersion'));
        if (Semconv::METHOD_INITIALIZE === $method && null !== $version) {
            $session->protocolVersion = $version;
        } elseif (Semconv::METHOD_TOOLS_LIST === $method) {
            $tools = Json::lst(Json::get($result, 'tools'));
            if (null !== $tools) {
                $session->knownTools = Messages::namesIn($tools);
            }
        } elseif (Semconv::METHOD_PROMPTS_LIST === $method) {
            $prompts = Json::lst(Json::get($result, 'prompts'));
            if (null !== $prompts) {
                $session->knownPrompts = Messages::namesIn($prompts);
            }
        }
    }

    /** @internal */
    public function recordMetrics(Operation $op, float $seconds): void
    {
        $session = $op->transport()->session;
        $attrs = Instruments::metricAttributes(
            $op->facts->attributes,
            $session->knownTools,
            $session->knownPrompts,
            $this->domain->forMetrics($op->facts->domain),
        );
        $instruments = $this->instruments();
        $instruments->recordClientDuration($seconds, $attrs);
        if (null !== $op->requestSize) {
            $instruments->recordClientRequestSize($op->requestSize, $attrs);
        }
        if (null !== $op->responseSize) {
            $instruments->recordClientResponseSize($op->responseSize, $attrs);
        }
    }

    /** Record the end of a client session. `$error` is the exception that ended it, or null. */
    public function recordSessionEnd(TransportInfo $transport, float $seconds, ?\Throwable $error = null): void
    {
        $attrs = ServerCore::sessionAttributes($transport, $error);
        if (null !== $transport->http) {
            [$host, $port] = $transport->http->serverAddress();
            if (null !== $host) {
                $attrs[Semconv::SERVER_ADDRESS] = $host;
                if (null !== $port) {
                    $attrs[Semconv::SERVER_PORT] = $port;
                }
            }
        }
        $this->instruments()->recordClientSession($seconds, $attrs);
    }
}
