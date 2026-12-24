<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Trace\SpanInterface;
use OpenTelemetry\API\Trace\StatusCode;

/** The `execute_tool` helper span and a way to record its result. */
final class ToolRun
{
    /** @internal */
    public function __construct(private readonly SpanInterface $span, private readonly CoreBase $core)
    {
    }

    public function span(): SpanInterface
    {
        return $this->span;
    }

    /** Record the value the tool gave back, redacted and cut, when content capture is on. */
    public function setResult(mixed $value): void
    {
        if ($this->core->settings->captureContent) {
            $this->span->setAttribute(Semconv::GEN_AI_TOOL_CALL_RESULT, $this->core->content($value));
        }
    }

    /**
     * Mark the run as failed without an exception.
     *
     * For a wrapper that catches the tool's exception and returns an error
     * payload: the span still needs `error.type` and the error status.
     */
    public function setError(string $errorType, ?string $description = null): void
    {
        $this->span->setAttribute(Semconv::ERROR_TYPE, $errorType);
        $this->span->setStatus(StatusCode::STATUS_ERROR, $description ?? '');
    }
}
