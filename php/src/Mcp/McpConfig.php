<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Content;

/**
 * Options of the MCP module.
 *
 * Code options win over environment variables, which win over defaults. An
 * option left at null takes the environment, then the default. The names and
 * defaults are the contract in `spec/mcp`; they are the names of the other
 * languages in camel case.
 *
 * ```php
 * $config = new McpConfig(
 *     metricAttributes: ['example.tenant'],
 *     attributesProvider: fn (ProviderRequest $r) => ['example.tenant' => $r->header('x-tenant')],
 * );
 * ```
 */
final class McpConfig
{
    public const ENV_INTENT = 'OODLE_MCP_INTENT';
    public const ENV_FEEDBACK = 'OODLE_MCP_FEEDBACK';
    public const ENV_CAPTURE_CONTENT = 'OODLE_MCP_CAPTURE_CONTENT';
    public const ENV_OTEL_CAPTURE_CONTENT = 'OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT';
    public const ENV_MAX_CONTENT_CHARS = 'OODLE_MCP_MAX_CONTENT_CHARS';
    public const ENV_CAPTURE_TOOL_DEFINITIONS = 'OODLE_MCP_CAPTURE_TOOL_DEFINITIONS';

    private const FALSE = ['false', '0', 'no', 'off'];
    private const TRUE = ['true', '1', 'yes', 'on'];

    /** @var (\Closure(ProviderRequest): mixed)|null */
    public readonly ?\Closure $attributesProvider;

    /**
     * @param bool|null                               $captureContent         record tool arguments, results, prompt arguments and resource contents; on by default
     * @param int|null                                $maxContentChars        the limit of each content attribute, in Unicode code points; default 4000
     * @param list<string>                            $redactKeys             more credential-like keys to redact
     * @param list<string>                            $keepKeys               keys the credential rule must keep, such as pagination tokens
     * @param bool|null                               $traceNotifications     give notifications a span; off by default, to keep traces small
     * @param bool|null                               $augmentInstructions    append the intent and feedback text to the server instructions; on by default
     * @param bool|IntentConfig|null                  $intent                 the intent argument: a bool turns it on or off
     * @param bool|FeedbackConfig|null                $feedback               the feedback tools: a bool turns them on or off
     * @param array<string, mixed>                    $attributes             static domain attributes, added to every span the SDK opens
     * @param (callable(ProviderRequest): mixed)|null $attributesProvider     domain attributes for each message: returns a map of attribute values; it runs before the span starts, so it must be fast. Null, an exception or a value that is not an attribute type leaves the attributes out; the call still runs.
     * @param list<string>                            $baggageAttributes      baggage keys to copy onto each span
     * @param list<string>                            $metricAttributes       domain keys that also go on the metrics; each value is a new series
     * @param bool|null                               $captureToolDefinitions record the tools of each tools/list reply as gen_ai.tool.definitions; on by default, and not turned off by $captureContent
     */
    public function __construct(
        public readonly ?bool $captureContent = null,
        public readonly ?int $maxContentChars = null,
        public readonly array $redactKeys = [],
        public readonly array $keepKeys = [],
        public readonly ?bool $traceNotifications = null,
        public readonly ?bool $augmentInstructions = null,
        public readonly bool|IntentConfig|null $intent = null,
        public readonly bool|FeedbackConfig|null $feedback = null,
        public readonly array $attributes = [],
        ?callable $attributesProvider = null,
        public readonly array $baggageAttributes = [],
        public readonly array $metricAttributes = [],
        public readonly ?bool $captureToolDefinitions = null,
    ) {
        $this->attributesProvider = null === $attributesProvider ? null : $attributesProvider(...);
    }

    /**
     * Resolve the options against an environment: the process environment by
     * default, or a map of variable names.
     *
     * @param array<string, string>|null $environment
     */
    public function resolve(?array $environment = null): Settings
    {
        $env = null === $environment
            ? static fn (string $name): ?string => false === ($value = getenv($name)) ? null : $value
            : static fn (string $name): ?string => $environment[$name] ?? null;

        $intent = $this->intent instanceof IntentConfig ? $this->intent : new IntentConfig(enabled: $this->intent);
        $feedback = $this->feedback instanceof FeedbackConfig ? $this->feedback : new FeedbackConfig(enabled: $this->feedback);

        return new Settings(
            captureContent: $this->resolveCaptureContent($env),
            maxContentChars: $this->resolveMaxContentChars($env),
            redactKeys: $this->redactKeys,
            keepKeys: $this->keepKeys,
            traceNotifications: true === $this->traceNotifications,
            augmentInstructions: false !== $this->augmentInstructions,
            intent: $intent->resolve($env),
            feedback: $feedback->resolve($env),
            attributes: $this->attributes,
            attributesProvider: $this->attributesProvider,
            baggageAttributes: $this->baggageAttributes,
            metricAttributes: $this->metricAttributes,
            // Its own switch, not captureContent: a tool definition is what
            // the server gives every client, not data of a user.
            captureToolDefinitions: self::enabledAfterEnvironment(false !== $this->captureToolDefinitions, $env, self::ENV_CAPTURE_TOOL_DEFINITIONS),
        );
    }

    /**
     * @param \Closure(string): ?string $env
     */
    private function resolveCaptureContent(\Closure $env): bool
    {
        // Code wins. Then the SDK switch. Then the standard OpenTelemetry
        // switch, which can only turn capture off: a user who set it asked for
        // less data, never for more than the SDK switch allows.
        if (null !== $this->captureContent) {
            return $this->captureContent;
        }
        if (false === self::envFlag($env, self::ENV_CAPTURE_CONTENT)) {
            return false;
        }

        return false !== self::envFlag($env, self::ENV_OTEL_CAPTURE_CONTENT);
    }

    /**
     * @param \Closure(string): ?string $env
     */
    private function resolveMaxContentChars(\Closure $env): int
    {
        if (null !== $this->maxContentChars) {
            return $this->maxContentChars;
        }
        $raw = trim($env(self::ENV_MAX_CONTENT_CHARS) ?? '');
        if (1 === preg_match('/^\d+$/', $raw) && \strlen($raw) < 10) {
            return (int) $raw;
        }

        return Content::DEFAULT_MAX_CONTENT_CHARS;
    }

    /**
     * Read a boolean environment variable; null when unset or unreadable.
     *
     * @param \Closure(string): ?string $env
     */
    public static function envFlag(\Closure $env, string $name): ?bool
    {
        $raw = $env($name);
        if (null === $raw) {
            return null;
        }
        $value = strtolower(trim($raw));
        if (\in_array($value, self::FALSE, true)) {
            return false;
        }
        if (\in_array($value, self::TRUE, true)) {
            return true;
        }

        return null;
    }

    /**
     * The environment turns a feature off, never on: an operator can quiet a
     * deployment, but code that asked for a feature off stays off.
     *
     * @param \Closure(string): ?string $env
     */
    public static function enabledAfterEnvironment(bool $enabled, \Closure $env, string $name): bool
    {
        return false === self::envFlag($env, $name) ? false : $enabled;
    }
}
