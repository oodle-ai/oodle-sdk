<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Content;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Core\Redactor;
use Oodle\Sdk\Semconv;
use Oodle\Sdk\Version;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\API\Trace\StatusCode;
use OpenTelemetry\API\Trace\TracerInterface;
use OpenTelemetry\Context\Propagation\TextMapPropagatorInterface;

/** The parts that the server core and the client core share. */
abstract class CoreBase
{
    /** The name of the tracer and of the meter. */
    public const TRACER_NAME = 'oodle_sdk.mcp';

    /** @internal */
    public readonly Settings $settings;

    /** @internal */
    public readonly Redactor $redactor;

    /** @internal */
    public readonly DomainAttributes $domain;

    protected readonly Feedback $feedback;
    protected readonly Intent $intent;
    private readonly CoreOptions $options;

    private ?TracerInterface $tracer = null;
    private ?Instruments $instruments = null;
    private ?TextMapPropagatorInterface $propagator = null;

    protected function __construct(McpConfig|Settings|null $config, ?CoreOptions $options)
    {
        $this->settings = $config instanceof Settings ? $config : ($config ?? new McpConfig())->resolve();
        $this->options = $options ?? CoreOptions::global();
        $this->redactor = new Redactor($this->settings->redactKeys, $this->settings->keepKeys);
        $this->domain = new DomainAttributes($this->settings);
        $this->feedback = new Feedback($this->settings->feedback, $this->redactor);
        $this->intent = new Intent($this->settings->intent, $this->feedback->toolNames());
    }

    /** The resolved options. */
    public function settings(): Settings
    {
        return $this->settings;
    }

    /** The intent rules, for a wrapper tool that takes an intent out of nested arguments. */
    public function intent(): Intent
    {
        return $this->intent;
    }

    /** The feedback tools of this core. */
    public function feedback(): Feedback
    {
        return $this->feedback;
    }

    /** @internal */
    public static function now(): float
    {
        return hrtime(true) / 1e9;
    }

    /** @internal */
    public function tracer(): TracerInterface
    {
        return $this->tracer ??= $this->options->tracerProvider()->getTracer(self::TRACER_NAME, Version::VERSION);
    }

    /** @internal */
    public function instruments(): Instruments
    {
        return $this->instruments ??= new Instruments($this->options->meterProvider());
    }

    /** @internal */
    public function propagator(): TextMapPropagatorInterface
    {
        return $this->propagator ??= $this->options->propagator();
    }

    /** @internal */
    public function content(mixed $value): string
    {
        return Content::contentAttribute($value, $this->redactor, $this->settings->maxContentChars);
    }

    /**
     * Record the duration and the sizes of one finished message.
     *
     * @internal
     */
    abstract public function recordMetrics(Operation $op, float $seconds): void;

    /**
     * A JSON object as the plain PHP array a host callback reads.
     *
     * @return array<string, mixed>
     */
    protected static function plain(\stdClass $value): array
    {
        return Json::plain($value);
    }

    // --- shared attribute building -------------------------------------------

    /**
     * @return array<string, mixed>
     */
    protected function targetAttributes(MessageFacts $facts, TransportInfo $transport): array
    {
        $attrs = [Semconv::MCP_METHOD_NAME => $facts->method];
        if (null !== $facts->toolName) {
            $attrs[Semconv::GEN_AI_TOOL_NAME] = $facts->toolName;
            $attrs[Semconv::GEN_AI_OPERATION_NAME] = Semconv::OPERATION_EXECUTE_TOOL;
        }
        if (null !== $facts->promptName) {
            $attrs[Semconv::GEN_AI_PROMPT_NAME] = $facts->promptName;
        }
        $uri = Json::get($facts->params, 'uri');
        if (\in_array($facts->method, Semconv::RESOURCE_URI_METHODS, true) && \is_string($uri)) {
            $attrs[Semconv::MCP_RESOURCE_URI] = $uri;
        }
        if (null !== $facts->intent) {
            $attrs[Semconv::GEN_AI_TOOL_CALL_INTENT] = Content::take($facts->intent, $this->settings->maxContentChars);
        }
        if ($this->settings->captureContent) {
            $args = Json::get($facts->params, 'arguments');
            if (Semconv::METHOD_TOOLS_CALL === $facts->method && null !== $args) {
                $attrs[Semconv::GEN_AI_TOOL_CALL_ARGUMENTS] = $this->content($args);
            }
            if (Semconv::METHOD_PROMPTS_GET === $facts->method && null !== $args) {
                $attrs[Semconv::GEN_AI_PROMPT_VARIABLES] = $this->content($args);
            }
        }
        $attrs[Semconv::NETWORK_TRANSPORT] = $transport->networkTransport();
        if ($transport->isHttp()) {
            $attrs[Semconv::NETWORK_PROTOCOL_NAME] = Semconv::PROTOCOL_HTTP;
            $version = $transport->http?->httpVersion;
            if (null !== $version && '' !== $version) {
                $attrs[Semconv::NETWORK_PROTOCOL_VERSION] = $version;
            }
        }
        $sessionId = $transport->session->sessionId;
        if (null !== $sessionId && '' !== $sessionId) {
            $attrs[Semconv::MCP_SESSION_ID] = $sessionId;
        }
        if (null !== $facts->clientName && '' !== $facts->clientName) {
            $attrs[Semconv::MCP_CLIENT_NAME] = $facts->clientName;
        }
        if (null !== $facts->clientVersion && '' !== $facts->clientVersion) {
            $attrs[Semconv::MCP_CLIENT_VERSION] = $facts->clientVersion;
        }

        return $attrs;
    }

    /**
     * @return non-empty-string
     */
    protected static function spanName(MessageFacts $facts): string
    {
        $target = $facts->toolName ?? $facts->promptName;
        $name = null !== $target && '' !== $target ? $facts->method.' '.$target : $facts->method;

        return '' === $name ? Semconv::OTHER : $name;
    }

    /**
     * @param array<string, mixed> $attrs
     */
    protected static function requestIdAttr(\stdClass $message, array &$attrs): void
    {
        $rid = Messages::requestId($message);
        if (null !== $rid) {
            $attrs[Semconv::JSONRPC_REQUEST_ID] = $rid;
        }
    }

    // --- the execute_tool helper ----------------------------------------------

    /**
     * Run `$fn` inside an `execute_tool {tool}` span under the current context.
     *
     * A host that runs tools behind a wrapper tool uses this for each real tool
     * run. The span copies the intent, the client identity and the domain
     * attributes of the enclosing request, so a query on the tool span finds
     * them. An exception sets `error.type` to its class name and the status to
     * ERROR, and goes on to the caller.
     *
     * @template T
     *
     * @param \stdClass|array<string, mixed>|null $args
     * @param callable(ToolRun): T                $fn
     *
     * @return T
     */
    public function toolSpan(string $toolName, \stdClass|array|null $args, callable $fn): mixed
    {
        $attrs = [];
        $current = Ctx::current();
        $inbound = InboundMessage::current($current);
        if (null !== $inbound) {
            $attrs = $inbound->facts->domain;
            foreach ([Semconv::GEN_AI_TOOL_CALL_INTENT, Semconv::MCP_CLIENT_NAME, Semconv::MCP_CLIENT_VERSION] as $key) {
                if (isset($inbound->facts->attributes[$key])) {
                    $attrs[$key] = $inbound->facts->attributes[$key];
                }
            }
        }
        $attrs[Semconv::GEN_AI_OPERATION_NAME] = Semconv::OPERATION_EXECUTE_TOOL;
        $attrs[Semconv::GEN_AI_TOOL_NAME] = $toolName;
        if (null !== $args && $this->settings->captureContent) {
            $attrs[Semconv::GEN_AI_TOOL_CALL_ARGUMENTS] = $this->content($args);
        }
        $span = $this->tracer()->spanBuilder(Semconv::OPERATION_EXECUTE_TOOL.' '.$toolName)
            ->setSpanKind(SpanKind::KIND_INTERNAL)
            ->setParent($current)
            ->setAttributes($attrs)
            ->startSpan();
        $run = new ToolRun($span, $this);
        $scope = $current->withContextValue($span)->activate();
        try {
            return $fn($run);
        } catch (\Throwable $e) {
            $span->setAttribute(Semconv::ERROR_TYPE, Logging::errorType($e));
            $span->setStatus(StatusCode::STATUS_ERROR, Logging::errorMessage($e));

            throw $e;
        } finally {
            $scope->detach();
            $span->end();
        }
    }
}
