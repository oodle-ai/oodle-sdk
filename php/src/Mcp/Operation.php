<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Content;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Trace\SpanInterface;
use OpenTelemetry\API\Trace\StatusCode;
use OpenTelemetry\Context\ContextInterface;

/** The span, timing and context handling of one message, shared by both sides. */
abstract class Operation
{
    /** @internal */
    public ?string $errorType = null;

    /**
     * The sizes of the request and of the reply in bytes, as they are on the
     * wire. Null until measured; a notification has no reply.
     *
     * @internal
     */
    public ?int $requestSize = null;

    /** @internal */
    public ?int $responseSize = null;

    protected ContextInterface $runContext;
    private bool $done = false;

    /**
     * @param float $started              the moment the SDK saw the message, in seconds; the duration runs from it, before the provider ran and the span started
     * @param bool  $callerCodesAreErrors the five caller-error codes are not failures of a server, but a client did send a request that failed, so the client counts them
     *
     * @internal
     */
    public function __construct(
        protected readonly CoreBase $core,
        public readonly MessageFacts $facts,
        protected readonly SpanInterface $span,
        ContextInterface $context,
        protected readonly TransportInfo $transport,
        protected readonly bool $traced,
        private readonly float $started,
        private readonly bool $callerCodesAreErrors,
    ) {
        $this->runContext = $context;
    }

    /** The context the handler (or the transport call) must run in. */
    public function context(): ContextInterface
    {
        return $this->runContext;
    }

    /** The span of the message; an invalid span when the message is not traced. */
    public function span(): SpanInterface
    {
        return $this->span;
    }

    /** The transport the message came on or goes out on. */
    public function transport(): TransportInfo
    {
        return $this->transport;
    }

    /** The MCP method of the message. */
    public function method(): string
    {
        return $this->facts->method;
    }

    /** The tool name of a tools/call, else null. */
    public function toolName(): ?string
    {
        return $this->facts->toolName;
    }

    /** True once the span has ended. */
    public function isDone(): bool
    {
        return $this->done;
    }

    /** An exception reached the SDK: name its class and end the span. */
    public function fail(\Throwable $error): void
    {
        if (!$this->begin()) {
            return;
        }
        $this->setError(Logging::errorType($error), Logging::errorMessage($error));
        $this->finish();
    }

    protected function setError(string $type, string $description): void
    {
        $this->errorType = $type;
        $this->facts->attributes[Semconv::ERROR_TYPE] = $type;
        $this->span->setAttribute(Semconv::ERROR_TYPE, $type);
        $this->span->setStatus(StatusCode::STATUS_ERROR, $description);
    }

    /**
     * Measure the request as it is on the wire and put the size on the span.
     *
     * @internal
     */
    public function measureRequest(\stdClass $message): void
    {
        if (!$this->traced) {
            return;
        }
        $size = Json::byteSize($message);
        $this->requestSize = $size;
        $this->span->setAttribute(Semconv::MCP_REQUEST_SIZE, $size);
    }

    /** Measure the reply as the client sees it. A notification has none. */
    protected function recordResponseSize(?\stdClass $reply): void
    {
        if (null === $reply) {
            return;
        }
        $size = Json::byteSize($reply);
        $this->responseSize = $size;
        $this->span->setAttribute(Semconv::MCP_RESPONSE_SIZE, $size);
    }

    /** Put the error of a JSON-RPC reply on the span, if it holds one. */
    protected function recordReply(?\stdClass $reply): void
    {
        if (null === $reply) {
            return;
        }
        $error = Json::obj(Json::get($reply, 'error'));
        $code = null === $error ? null : self::integerCode(Json::get($error, 'code'));
        if (null !== $error && null !== $code) {
            $text = (string) $code;
            $this->facts->attributes[Semconv::RPC_STATUS_CODE] = $text;
            $this->span->setAttribute(Semconv::RPC_STATUS_CODE, $text);
            if (!\in_array($code, Semconv::NOT_SERVER_ERROR_CODES, true) || $this->callerCodesAreErrors) {
                $this->setError($text, Json::str(Json::get($error, 'message')) ?? '');
            }

            return;
        }
        $result = Json::obj(Json::get($reply, 'result'));
        if (null !== $result && true === Json::get($result, 'isError')) {
            $text = Content::firstText(Json::get($result, 'content'));
            $this->setError(Semconv::TOOL_ERROR, Content::take($text, Content::STATUS_DESCRIPTION_CHARS));
        }
    }

    private static function integerCode(mixed $code): ?int
    {
        if (\is_int($code)) {
            return $code;
        }
        if (\is_float($code) && is_finite($code) && floor($code) === $code) {
            return (int) $code;
        }

        return null;
    }

    protected function recordResultContent(?\stdClass $reply): void
    {
        if (null === $reply || !$this->core->settings->captureContent) {
            return;
        }
        $result = Json::obj(Json::get($reply, 'result'));
        if (null === $result) {
            return;
        }
        if (Semconv::METHOD_TOOLS_CALL === $this->facts->method) {
            $this->span->setAttribute(Semconv::GEN_AI_TOOL_CALL_RESULT, $this->core->content($result));
        } elseif (Semconv::METHOD_RESOURCES_READ === $this->facts->method && property_exists($result, 'contents')) {
            $this->span->setAttribute(Semconv::MCP_RESOURCE_CONTENTS, $this->core->content($result->contents));
        }
    }

    /**
     * Claim the end of the operation; false when it is not traced or another
     * call already ended it. A reply and a transport failure can both reach
     * the SDK; only one of them ends the span.
     */
    protected function begin(): bool
    {
        if (!$this->traced || $this->done) {
            return false;
        }
        $this->done = true;

        return true;
    }

    /** Record the metrics and end the span. Call after {@see self::begin()} returned true. */
    protected function finish(): void
    {
        $duration = CoreBase::now() - $this->started;
        $this->core->recordMetrics($this, $duration);
        $this->span->end();
    }
}
