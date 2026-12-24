<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Content;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Trace\Span;
use OpenTelemetry\API\Trace\SpanContextInterface;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\Context;
use OpenTelemetry\Context\ContextInterface;

/**
 * The server side of the MCP module: one JSON-RPC message in, spans, metrics
 * and rewrites out.
 *
 * The core never touches an MCP library. A library hook gives it the message
 * and the transport facts, dispatches the request the core hands back, and
 * gives the core the reply. The golden fixtures in `spec/fixtures` drive the
 * core the same way, so they hold for every library version.
 *
 * ```php
 * $inbound = $core->receive($message, $transport);
 * $reply = null;
 * if (null !== $inbound->dispatch()) {
 *     $scope = $inbound->context()->activate();
 *     try {
 *         $reply = $handler($inbound->dispatch());
 *     } finally {
 *         $scope->detach();
 *     }
 * }
 * $wireReply = $inbound->complete($reply);
 * ```
 */
final class ServerCore extends CoreBase
{
    private readonly ServerRegistry $registry;

    /** @internal */
    public readonly ClientNames $clientNames;

    /** @internal */
    public readonly ToolCatalog $toolCatalog;

    private bool $catalogObserved = false;

    public function __construct(McpConfig|Settings|null $config = null, ?ServerRegistry $registry = null, ?CoreOptions $options = null)
    {
        parent::__construct($config, $options);
        $this->registry = $registry ?? new ServerRegistry();
        $this->clientNames = new ClientNames();
        $this->toolCatalog = new ToolCatalog();
    }

    public function registry(): ServerRegistry
    {
        return $this->registry;
    }

    // --- receive ---------------------------------------------------------------

    /**
     * Start the handling of one message. See the class comment.
     *
     * @param ContextInterface|null $ambient the context the message arrived in; null reads the current one
     */
    public function receive(\stdClass $message, TransportInfo $transport, ?ContextInterface $ambient = null): InboundMessage
    {
        $started = self::now();
        $method = Json::str(Json::get($message, 'method')) ?? '';
        $notification = Messages::isNotification($message);
        if ($notification && !$this->settings->traceNotifications) {
            return new InboundMessage($this, new MessageFacts($method), Span::getInvalid(), $ambient ?? Ctx::current(), $transport, clone $message, false, $started);
        }

        $params = Messages::paramsOf($message);
        $meta = Messages::metaOf($params);
        $session = $transport->session;
        self::learnFromRequest($method, $params, $session);

        $toolName = Semconv::METHOD_TOOLS_CALL === $method ? Json::str(Json::get($params, 'name')) : null;
        $promptName = Semconv::METHOD_PROMPTS_GET === $method ? Json::str(Json::get($params, 'name')) : null;

        $intentValue = null;
        $args = Json::obj(Json::get($params, 'arguments'));
        if (null !== $toolName && null !== $args) {
            $intentValue = $this->intent->take($toolName, $args);
            $params->arguments = $args;
        }

        [$clientName, $clientVersion] = self::clientIdentity($method, $params, $meta, $transport);
        [$parent, $links] = $this->parentOf($meta, $transport, $ambient);

        $facts = new MessageFacts($method);
        $facts->params = $params;
        $facts->meta = $meta;
        $facts->toolName = $toolName;
        $facts->promptName = $promptName;
        $facts->intent = $intentValue;
        $facts->clientName = $clientName;
        $facts->clientVersion = $clientVersion;
        $facts->domain = $this->domain->forMessage(
            $this->domain->hasProvider()
                ? new ProviderRequest(
                    $method,
                    self::plain($params),
                    self::plain($meta),
                    $toolName,
                    $promptName,
                    $clientName,
                    $clientVersion,
                    $session->sessionId,
                    null !== $transport->http ? $transport->http->headers : [],
                )
                : null,
            $parent,
        );

        $attrs = $facts->domain;
        foreach ($this->targetAttributes($facts, $transport) as $key => $value) {
            $attrs[$key] = $value;
        }
        self::requestIdAttr($message, $attrs);
        $version = self::protocolVersion($params, $meta, $transport);
        if (null !== $version && '' !== $version) {
            $attrs[Semconv::MCP_PROTOCOL_VERSION] = $version;
        }
        $http = $transport->http;
        if (null !== $http) {
            $address = $http->clientAddress();
            if (null !== $address && '' !== $address) {
                $attrs[Semconv::CLIENT_ADDRESS] = $address;
            }
            $userAgent = $http->header('user-agent');
            if (null !== $userAgent && '' !== $userAgent) {
                $attrs[Semconv::USER_AGENT_ORIGINAL] = $userAgent;
            }
        }
        $facts->attributes = $attrs;

        $builder = $this->tracer()->spanBuilder(self::spanName($facts))
            ->setSpanKind(SpanKind::KIND_SERVER)
            ->setParent($parent)
            ->setAttributes($attrs);
        foreach ($links as $link) {
            $builder->addLink($link);
        }
        $span = $builder->startSpan();
        $context = $parent->withContextValue($span);

        $dispatch = clone $message;
        if (Json::has($message, 'params') || [] !== get_object_vars($params)) {
            $dispatch->params = $params;
        }
        $inbound = new InboundMessage($this, $facts, $span, $context, $transport, $dispatch, true, $started);
        // The message as received: with the intent and the _meta, which the
        // handler does not see.
        $inbound->received = $message;
        $inbound->measureRequest($message);
        if (null !== $toolName && $this->feedback->isFeedbackTool($toolName)) {
            $inbound->dispatch = null;
            $inbound->answer = $this->answerFeedback($inbound, $message, $toolName, $params);
        }

        return $inbound;
    }

    // --- feedback --------------------------------------------------------------

    private function answerFeedback(InboundMessage $inbound, \stdClass $message, string $toolName, \stdClass $params): \stdClass
    {
        $args = Json::obj(Json::get($params, 'arguments')) ?? new \stdClass();
        // The report reads the request from the context the handler would have run in.
        $scope = $inbound->context()->activate();
        try {
            $result = $this->recordFeedback($toolName, $args);
        } finally {
            $scope->detach();
        }
        $reply = new \stdClass();
        $reply->jsonrpc = '2.0';
        if (property_exists($message, 'id')) {
            $reply->id = $message->id;
        }
        $reply->result = $result;

        return $reply;
    }

    /**
     * Record a feedback report and give the `tools/call` result for it.
     *
     * For a host that receives a feedback call through its own code: a wrapper
     * tool that dispatches to the real tools, a code runner, or an agent path
     * outside MCP. `$toolName` is the configured name of the feedback tool
     * (`report_bug` or `request_feature`). An explicit `$client` wins;
     * otherwise the report names the client of the current request. Inside a
     * request the report joins its trace and takes its domain attributes;
     * outside one the trace id is empty and the domain comes from the
     * provider, the baggage and the static attributes. The result is the reply
     * the SDK gives to a direct call: the report id and a message, or a
     * refusal with `isError` when a required argument is missing.
     *
     * @param \stdClass|array<string, mixed> $args
     *
     * @throws \InvalidArgumentException when `$toolName` is not a feedback tool of this server
     */
    public function recordFeedback(string $toolName, \stdClass|array $args, ?string $client = null): \stdClass
    {
        if (!$this->feedback->isFeedbackTool($toolName)) {
            throw new \InvalidArgumentException($toolName.' is not a feedback tool of this server');
        }
        $args = Json::obj($args) ?? new \stdClass();
        $current = Ctx::current();
        $inbound = InboundMessage::current($current);
        $span = null !== $inbound ? $inbound->span() : Span::fromContext($current);
        $spanContext = $span->getContext();
        $traceId = $spanContext->isValid() && $spanContext->isSampled() ? $spanContext->getTraceId() : '';
        $reportClient = $client ?? $inbound?->facts->clientName;
        $reportDomain = null !== $inbound
            ? $inbound->facts->domain
            : $this->domain->forMessage(
                $this->domain->hasProvider()
                    ? new ProviderRequest(Semconv::METHOD_TOOLS_CALL, self::plain($args), [], $toolName, null, $reportClient, null, null, [])
                    : null,
                $current,
            );
        $built = $this->feedback->build($toolName, $args, $reportClient, $traceId, $reportDomain, $this->registry->toolGuard());
        if (\is_string($built)) {
            return Feedback::textResult($built, true);
        }

        return $this->publishFeedback($toolName, $args, $built);
    }

    /**
     * Record the intent of the current request after the fact.
     *
     * A wrapper tool that finds the intent inside its nested arguments
     * (through `$core->intent()->take()`) calls this, so the request span and
     * every `execute_tool` span opened after it carry the value. False when no
     * request is active.
     */
    public function setIntent(string $value): bool
    {
        $inbound = InboundMessage::current();
        if (null === $inbound) {
            return false;
        }
        $cut = Content::take($value, $this->settings->maxContentChars);
        $inbound->facts->intent = $cut;
        $inbound->facts->attributes[Semconv::GEN_AI_TOOL_CALL_INTENT] = $cut;
        $inbound->span()->setAttribute(Semconv::GEN_AI_TOOL_CALL_INTENT, $cut);

        return true;
    }

    private function publishFeedback(string $toolName, \stdClass $args, FeedbackReport $report): \stdClass
    {
        $attrs = $report->spanAttributes();
        $result = $this->feedback->reply($report);
        $this->toolSpan($toolName, $args, static function (ToolRun $run) use ($attrs, $result): void {
            $run->span()->setAttributes(Attrs::otel($attrs));
            $run->span()->addEvent(Semconv::EVENT_GEN_AI_FEEDBACK, Attrs::otel($attrs));
            $run->setResult($result);
        });
        $counterAttrs = [
            Semconv::GEN_AI_FEEDBACK_TYPE => $report->type,
            Semconv::GEN_AI_FEEDBACK_CATEGORY => $report->category,
            Semconv::GEN_AI_FEEDBACK_SEVERITY => $report->severity,
        ];
        if ('' !== $report->toolName) {
            $counterAttrs[Semconv::GEN_AI_FEEDBACK_TOOL_NAME] = Instruments::guard($report->toolName, $this->knownToolsWithFeedback());
        }
        foreach ($this->domain->forMetrics($report->attributes) as $key => $value) {
            $counterAttrs[$key] = $value;
        }
        $this->instruments()->addFeedbackReport($counterAttrs);
        $this->feedback->publish($report);

        return $result;
    }

    /**
     * The tool guard with the feedback tools in it: they are tools of the
     * server too, though the server's own registry does not list them.
     *
     * @return array<string, true>|(\Closure(string): bool)|null
     */
    private function knownToolsWithFeedback(): array|\Closure|null
    {
        $known = $this->registry->toolGuard();
        if (null === $known) {
            return null;
        }
        $feedback = $this->feedback;
        if ($known instanceof \Closure) {
            return static fn (string $name): bool => $feedback->isFeedbackTool($name) || $known($name);
        }
        foreach ($feedback->toolNames() as $name) {
            $known[$name] = true;
        }

        return $known;
    }

    // --- replies ---------------------------------------------------------------

    /**
     * Give the reply the client must see: listing, instructions, hint.
     *
     * @internal
     */
    public function rewriteReply(InboundMessage $inbound, ?\stdClass $reply): ?\stdClass
    {
        if (null === $reply) {
            return null;
        }
        $out = clone $reply;
        $result = Json::obj(Json::get($out, 'result'));
        if (null === $result) {
            return $out;
        }
        $method = $inbound->facts->method;
        $listed = Json::lst(Json::get($result, 'tools'));
        if (Semconv::METHOD_TOOLS_LIST === $method && null !== $listed) {
            $tools = $this->intent->addToListing($listed);
            $present = Messages::namesIn($tools);
            foreach ($this->feedback->listing() as $tool) {
                if (!isset($present[Json::str($tool->name) ?? ''])) {
                    $tools[] = $tool;
                }
            }
            $result->tools = $tools;
            $out->result = $result;
            $this->registry->learnTools(Messages::namesIn($tools));
            $this->recordListing($inbound, $tools);
        } elseif (Semconv::METHOD_PROMPTS_LIST === $method) {
            $prompts = Json::lst(Json::get($result, 'prompts'));
            if (null !== $prompts) {
                $this->registry->learnPrompts(Messages::namesIn($prompts));
            }
        } elseif (Semconv::METHOD_INITIALIZE === $method && $this->settings->augmentInstructions) {
            $extra = $this->feedback->instructionsText($this->intent->enabled());
            if ('' !== $extra) {
                $own = Json::str(Json::get($result, 'instructions'));
                $result->instructions = null !== $own && '' !== $own ? $own."\n\n".$extra : $extra;
                $out->result = $result;
            }
        } elseif (Semconv::METHOD_TOOLS_CALL === $method && null !== $inbound->dispatch && $this->feedback->wantsHint($result)) {
            $hint = $this->feedback->bugHint();
            $content = Json::lst(Json::get($result, 'content'));
            if (null !== $hint && null !== $content && !self::hasText($content, $hint)) {
                $item = new \stdClass();
                $item->type = 'text';
                $item->text = $hint;
                $content[] = $item;
                $result->content = $content;
                $out->result = $result;
            }
        }

        return $out;
    }

    /** @internal */
    /**
     * Measure the tools the client sees and put them on the span.
     *
     * @param list<mixed> $tools
     */
    private function recordListing(InboundMessage $inbound, array $tools): void
    {
        $this->toolCatalog->update($tools);
        if (!$this->catalogObserved) {
            $this->instruments()->observeCatalog($this->toolCatalog);
            $this->catalogObserved = true;
        }
        if ($this->settings->captureToolDefinitions) {
            $inbound->span()->setAttribute(Semconv::GEN_AI_TOOL_DEFINITIONS, ToolCatalog::definitions($tools));
        }
    }

    public function recordMetrics(Operation $op, float $seconds): void
    {
        $attrs = Instruments::metricAttributes(
            $op->facts->attributes,
            $this->knownToolsWithFeedback(),
            $this->registry->promptGuard(),
            $this->domain->forMetrics($op->facts->domain),
        );
        unset($attrs[Semconv::SERVER_ADDRESS], $attrs[Semconv::SERVER_PORT]);
        $client = $op->facts->attributes[Semconv::MCP_CLIENT_NAME] ?? null;
        if (\is_string($client) && '' !== $client) {
            $attrs[Semconv::MCP_CLIENT_NAME] = $this->clientNames->admit($client);
        }
        $instruments = $this->instruments();
        $instruments->recordServerDuration($seconds, $attrs);
        if (null !== $op->requestSize) {
            $instruments->recordServerRequestSize($op->requestSize, $attrs);
        }
        if (null !== $op->responseSize) {
            $instruments->recordServerResponseSize($op->responseSize, $attrs);
        }
    }

    /**
     * Record the end of a session: stdio, or a streamable HTTP session with an
     * id. `$error` is the exception that ended it, or null.
     */
    public function recordSessionEnd(TransportInfo $transport, float $seconds, ?\Throwable $error = null): void
    {
        $this->instruments()->recordServerSession($seconds, self::sessionAttributes($transport, $error));
    }

    /**
     * @return array<string, mixed>
     *
     * @internal
     */
    public static function sessionAttributes(TransportInfo $transport, ?\Throwable $error): array
    {
        $attrs = [];
        $version = $transport->session->protocolVersion;
        if (null !== $version) {
            $attrs[Semconv::MCP_PROTOCOL_VERSION] = $version;
        }
        if ($transport->isHttp()) {
            $attrs[Semconv::NETWORK_PROTOCOL_NAME] = Semconv::PROTOCOL_HTTP;
        }
        if (null !== $error) {
            $attrs[Semconv::ERROR_TYPE] = Logging::errorType($error);
        }

        return $attrs;
    }

    // --- helpers ---------------------------------------------------------------

    /**
     * @param list<mixed> $content
     */
    private static function hasText(array $content, string $text): bool
    {
        foreach ($content as $item) {
            if ($text === Json::get($item, 'text')) {
                return true;
            }
        }

        return false;
    }

    private static function learnFromRequest(string $method, \stdClass $params, SessionState $session): void
    {
        if (Semconv::METHOD_INITIALIZE !== $method) {
            return;
        }
        $version = Json::str(Json::get($params, 'protocolVersion'));
        if (null !== $version) {
            $session->protocolVersion = $version;
        }
        $clientInfo = Json::get($params, 'clientInfo');
        $name = Json::str(Json::get($clientInfo, 'name'));
        if (null !== $name) {
            $session->clientName = $name;
            $session->clientVersion = Json::str(Json::get($clientInfo, 'version'));
        }
    }

    /**
     * @return array{0: ?string, 1: ?string}
     */
    private static function clientIdentity(string $method, \stdClass $params, \stdClass $meta, TransportInfo $transport): array
    {
        $candidates = [Json::get($meta, Semconv::META_CLIENT_INFO)];
        if (Semconv::METHOD_INITIALIZE === $method) {
            $candidates[] = Json::get($params, 'clientInfo');
        }
        foreach ($candidates as $candidate) {
            $name = Json::str(Json::get($candidate, 'name'));
            if (null !== $name) {
                return [$name, Json::str(Json::get($candidate, 'version'))];
            }
        }
        $session = $transport->session;
        if (null !== $session->clientName && '' !== $session->clientName) {
            return [$session->clientName, $session->clientVersion];
        }
        $userAgent = $transport->http?->header('user-agent');
        if (null !== $userAgent && '' !== $userAgent) {
            // The first product token names the client on every request, also
            // on a protocol revision that sends clientInfo only once.
            $product = explode(' ', $userAgent, 2)[0];
            $slash = strpos($product, '/');
            $name = false === $slash ? $product : substr($product, 0, $slash);
            $version = false === $slash ? null : substr($product, $slash + 1);
            if ('' !== $name) {
                return [$name, null === $version || '' === $version ? null : $version];
            }
        }

        return [null, null];
    }

    private static function protocolVersion(\stdClass $params, \stdClass $meta, TransportInfo $transport): ?string
    {
        $fromMeta = Json::get($meta, Semconv::META_PROTOCOL_VERSION);
        if (\is_string($fromMeta)) {
            return $fromMeta;
        }
        $header = $transport->http?->header('mcp-protocol-version');
        if (null !== $header && '' !== $header) {
            return $header;
        }
        $fromParams = Json::get($params, 'protocolVersion');
        if (\is_string($fromParams)) {
            return $fromParams;
        }

        return $transport->session->protocolVersion;
    }

    private static function hasValidSpan(ContextInterface $context): bool
    {
        return Span::fromContext($context)->getContext()->isValid();
    }

    /**
     * Choose the parent: _meta, then the HTTP headers, then the ambient context.
     *
     * When _meta is the parent, the span links the transport context: the MCP
     * trace and the HTTP trace are different traces, and the link is the way
     * back.
     *
     * When the session runs in a task that a request started, the ambient
     * context is not used at all: it is the span of that first request, and
     * every later message would hang under it.
     *
     * The configured propagator reads `_meta`, whatever its keys: a deployment
     * with another propagation format must still join the client's trace.
     *
     * @return array{0: ContextInterface, 1: list<SpanContextInterface>}
     */
    private function parentOf(\stdClass $meta, TransportInfo $transport, ?ContextInterface $ambient): array
    {
        $ambient = $transport->sessionTask ? Context::getRoot() : ($ambient ?? Ctx::current());
        $httpContext = null;
        $http = $transport->http;
        if (null !== $http && [] !== $http->headers) {
            $candidate = $this->propagator()->extract($http->headers, null, Context::getRoot());
            if (self::hasValidSpan($candidate)) {
                $httpContext = $candidate;
            }
        }
        $metaContext = null;
        $carrier = [];
        foreach (Json::entries($meta) as $key => $value) {
            if (\is_string($value)) {
                $carrier[$key] = $value;
            }
        }
        if ([] !== $carrier) {
            $candidate = $this->propagator()->extract($carrier, null, Context::getRoot());
            if (self::hasValidSpan($candidate)) {
                $metaContext = $candidate;
            }
        }
        if (null !== $metaContext) {
            $links = [];
            foreach ([$httpContext, $ambient] as $context) {
                if (null === $context) {
                    continue;
                }
                $spanContext = Span::fromContext($context)->getContext();
                if ($spanContext->isValid()) {
                    $links[] = $spanContext;
                    break;
                }
            }

            return [$metaContext, $links];
        }
        if (null !== $httpContext) {
            return [$httpContext, []];
        }

        return [$ambient, []];
    }
}
