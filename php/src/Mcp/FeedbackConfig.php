<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/**
 * The report_bug and request_feature tools (`spec/mcp/feedback.schema.json`).
 *
 * `reportBug` and `requestFeature` hold the tool names; null or an empty
 * string turns one tool off. `team` fills the `{team}` slot of the default
 * descriptions and the reply; a per-tool description replaces the default
 * text as a whole.
 */
final class FeedbackConfig
{
    public const REPORT_BUG = 'report_bug';
    public const REQUEST_FEATURE = 'request_feature';
    public const DEFAULT_TEAM = 'the maintainers of this server';

    /** @var (\Closure(FeedbackReport): void)|null */
    public readonly ?\Closure $onFeedback;

    /** @var (\Closure(array<string, mixed>): bool)|null */
    public readonly ?\Closure $shouldHint;

    /**
     * @param bool|null                                   $enabled                   on by default
     * @param string|null                                 $reportBug                 the name of the bug tool; null turns the tool off
     * @param string|null                                 $requestFeature            the name of the feature tool; null turns the tool off
     * @param string|null                                 $team                      who gets the reports, for the tool descriptions and the reply
     * @param string|null                                 $emptyReportMessage        the reply to a bug report with the category `empty`; `{tool}` takes the report_bug name and `{team}` the team
     * @param bool|null                                   $bugHint                   add a line that names the bug tool to each failed tool result; on by default
     * @param bool|null                                   $logReports                write each report to the `oodle_sdk.mcp.feedback` logger; on by default
     * @param (callable(FeedbackReport): void)|null       $onFeedback                called once for each accepted report
     * @param (callable(array<string, mixed>): bool)|null $shouldHint                add the bug hint to a tools/call result that is not `isError`
     */
    public function __construct(
        public readonly ?bool $enabled = null,
        public readonly ?string $reportBug = self::REPORT_BUG,
        public readonly ?string $requestFeature = self::REQUEST_FEATURE,
        public readonly ?string $team = null,
        public readonly ?string $reportBugDescription = null,
        public readonly ?string $requestFeatureDescription = null,
        public readonly ?string $emptyReportMessage = null,
        public readonly ?bool $bugHint = null,
        public readonly ?bool $logReports = null,
        ?callable $onFeedback = null,
        ?callable $shouldHint = null,
    ) {
        $this->onFeedback = null === $onFeedback ? null : $onFeedback(...);
        $this->shouldHint = null === $shouldHint ? null : $shouldHint(...);
    }

    /**
     * @param \Closure(string): ?string $env
     */
    public function resolve(\Closure $env): FeedbackSettings
    {
        return new FeedbackSettings(
            enabled: McpConfig::enabledAfterEnvironment(false !== $this->enabled, $env, McpConfig::ENV_FEEDBACK),
            reportBug: '' === $this->reportBug ? null : $this->reportBug,
            requestFeature: '' === $this->requestFeature ? null : $this->requestFeature,
            team: $this->team ?? self::DEFAULT_TEAM,
            reportBugDescription: $this->reportBugDescription,
            requestFeatureDescription: $this->requestFeatureDescription,
            emptyReportMessage: $this->emptyReportMessage,
            bugHint: false !== $this->bugHint,
            logReports: false !== $this->logReports,
            onFeedback: $this->onFeedback,
            shouldHint: $this->shouldHint,
        );
    }
}
