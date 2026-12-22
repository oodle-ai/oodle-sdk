<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/** The resolved feedback options. A tool name of null means the tool is off. */
final class FeedbackSettings
{
    /**
     * @param (\Closure(FeedbackReport): void)|null       $onFeedback
     * @param (\Closure(array<string, mixed>): bool)|null $shouldHint
     */
    public function __construct(
        public readonly bool $enabled,
        public readonly ?string $reportBug,
        public readonly ?string $requestFeature,
        public readonly string $team,
        public readonly ?string $reportBugDescription,
        public readonly ?string $requestFeatureDescription,
        public readonly ?string $emptyReportMessage,
        public readonly bool $bugHint,
        public readonly bool $logReports,
        public readonly ?\Closure $onFeedback,
        public readonly ?\Closure $shouldHint,
    ) {
    }

    /**
     * The names of the feedback tools that are on.
     *
     * @return list<string>
     */
    public function toolNames(): array
    {
        if (!$this->enabled) {
            return [];
        }
        $names = [];
        if (null !== $this->reportBug) {
            $names[] = $this->reportBug;
        }
        if (null !== $this->requestFeature && !\in_array($this->requestFeature, $names, true)) {
            $names[] = $this->requestFeature;
        }

        return $names;
    }
}
