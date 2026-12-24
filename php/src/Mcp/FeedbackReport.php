<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Content;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Semconv;

/**
 * One accepted report: what the `onFeedback` hook receives and what the log
 * line holds.
 *
 * Empty fields are empty strings. `attributes` holds the domain attributes of
 * the request (`spec/mcp/attributes.md`, section 9).
 */
final class FeedbackReport
{
    /**
     * The log line is cut, the span is not: one very long line is hard to read
     * and a log pipeline can drop it, while a span attribute is one record.
     */
    public const MAX_FIELD_CHARS = 8000;

    public const MAX_SHORT_CHARS = ['summary' => 500, 'tool_name' => 128, 'model' => 128];

    private const FIELD_ORDER = [
        'id',
        'type',
        'category',
        'severity',
        'tool_name',
        'summary',
        'intent',
        'actual',
        'expected',
        'arguments',
        'proposal',
        'workaround',
        'model',
        'client',
        'trace_id',
    ];

    // Report field -> span attribute. `goal` is the same concept as the intent
    // of a tool call, so it takes that name; `client` is already on the span as
    // mcp.client.name and gets no copy.
    private const FIELD_ATTRIBUTES = [
        'id' => Semconv::GEN_AI_FEEDBACK_ID,
        'type' => Semconv::GEN_AI_FEEDBACK_TYPE,
        'category' => Semconv::GEN_AI_FEEDBACK_CATEGORY,
        'severity' => Semconv::GEN_AI_FEEDBACK_SEVERITY,
        'summary' => Semconv::GEN_AI_FEEDBACK_SUMMARY,
        'intent' => Semconv::GEN_AI_TOOL_CALL_INTENT,
        'actual' => Semconv::GEN_AI_FEEDBACK_ACTUAL,
        'expected' => Semconv::GEN_AI_FEEDBACK_EXPECTED,
        'arguments' => Semconv::GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS,
        'proposal' => Semconv::GEN_AI_FEEDBACK_PROPOSAL,
        'workaround' => Semconv::GEN_AI_FEEDBACK_WORKAROUND,
        'model' => Semconv::GEN_AI_FEEDBACK_MODEL,
        'tool_name' => Semconv::GEN_AI_FEEDBACK_TOOL_NAME,
    ];

    /**
     * @param array<string, mixed> $attributes
     */
    public function __construct(
        public readonly string $id,
        public readonly string $type,
        public readonly string $category,
        public readonly string $severity,
        public readonly string $summary,
        public readonly string $intent,
        public readonly string $toolName,
        public readonly string $actual,
        public readonly string $expected,
        public readonly string $arguments,
        public readonly string $proposal,
        public readonly string $workaround,
        public readonly string $model,
        public readonly string $client,
        public readonly string $traceId,
        public readonly array $attributes = [],
    ) {
    }

    private function field(string $key): string
    {
        return match ($key) {
            'id' => $this->id,
            'type' => $this->type,
            'category' => $this->category,
            'severity' => $this->severity,
            'tool_name' => $this->toolName,
            'summary' => $this->summary,
            'intent' => $this->intent,
            'actual' => $this->actual,
            'expected' => $this->expected,
            'arguments' => $this->arguments,
            'proposal' => $this->proposal,
            'workaround' => $this->workaround,
            'model' => $this->model,
            'client' => $this->client,
            'trace_id' => $this->traceId,
            default => '',
        };
    }

    /**
     * The set fields, in schema order, without the empty ones (`trace_id` stays).
     *
     * @return array<string, mixed>
     */
    public function fields(): array
    {
        $out = [];
        foreach (self::FIELD_ORDER as $key) {
            $value = $this->field($key);
            if ('' !== $value || 'trace_id' === $key) {
                $out[$key] = $value;
            }
        }
        if ([] !== $this->attributes) {
            $out['attributes'] = $this->attributes;
        }

        return $out;
    }

    /**
     * The span and event attributes of the report: every set field, then the
     * domain attributes.
     *
     * @return array<string, mixed>
     */
    public function spanAttributes(): array
    {
        $out = [];
        foreach (self::FIELD_ATTRIBUTES as $field => $attribute) {
            $value = $this->field($field);
            if ('' !== $value) {
                $out[$attribute] = $value;
            }
        }
        foreach ($this->attributes as $key => $value) {
            $out[$key] = $value;
        }

        return $out;
    }

    /** The log line: one compact JSON object, each text field cut to its limit. */
    public function logLine(): string
    {
        $cut = new \stdClass();
        foreach ($this->fields() as $key => $value) {
            if ('attributes' === $key) {
                $cut->attributes = (object) $this->attributes;
                continue;
            }
            $text = \is_string($value) ? $value : Json::dumps($value);
            $limit = self::MAX_SHORT_CHARS[$key] ?? self::MAX_FIELD_CHARS;
            $length = Content::charCount($text);
            if ($length > $limit) {
                $text = Content::take($text, $limit).'... [cut from '.$length.' chars]';
            }
            $cut->{$key} = $text;
        }

        return 'MCP agent feedback: '.Json::dumps($cut);
    }
}
