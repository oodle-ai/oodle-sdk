<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Core\Redactor;
use Oodle\Sdk\Semconv;

/**
 * The report_bug and request_feature tools.
 *
 * Few fields are required: each required field is a reason for an agent not
 * to report. An unknown category, kind or severity maps to a default, so a
 * report is never refused for its shape. The contract is
 * `spec/mcp/feedback.schema.json`.
 */
final class Feedback
{
    public const SEVERITIES = ['blocked', 'workaround', 'minor'];
    public const DEFAULT_SEVERITY = 'workaround';
    public const BUG_CATEGORIES = ['error', 'wrong_result', 'confusing_output', 'bad_description', 'slow', 'other', 'empty'];

    /**
     * The category the SDK sets when a bug report names no tool and no actual
     * problem: a model that is made to call a tool files such a report, and a
     * dashboard or a triage query skips the category.
     */
    public const CATEGORY_EMPTY = 'empty';

    /**
     * The categories an agent may send. `empty` is the SDK's own verdict, so an
     * agent that sends it for a real problem gets the default.
     */
    public const AGENT_BUG_CATEGORIES = ['error', 'wrong_result', 'confusing_output', 'bad_description', 'slow', 'other'];

    public const FEATURE_KINDS = ['new_tool', 'tool_change', 'new_skill', 'documentation', 'other'];
    public const DEFAULT_CATEGORY = 'other';

    public const REPORT_BUG_DESCRIPTION = 'Tell {team} about a bug in a tool: an error that you did not cause, a wrong '
        .'or confusing result, or a description that made you call a tool incorrectly. '
        .'Not for your own argument mistakes or for queries that found no data. One '
        .'report for each bug. Returns at once.';
    public const REQUEST_FEATURE_DESCRIPTION = 'Tell {team} what tool, skill or tool feature you needed: no tool could do a '
        .'step, you combined many calls to get one answer, or a tool lacks a parameter '
        .'or field. One request for each feature. Returns at once.';
    public const REPLY_MESSAGE = 'Thank you. Every report reaches {team}. Do not wait for a reply: continue the task.';
    public const BUG_HINT = 'If this error seems like a bug or blocks your progress, report it with {tool}.';

    /**
     * The reply to a bug report with the category `empty`: the generic thanks
     * would confirm a model that files reports without a problem in them.
     */
    public const EMPTY_REPORT_MESSAGE = 'This report names no tool and no problem, so it is recorded as empty. '
        .'Call {tool} only when a tool failed you. Continue the task.';

    private const NONE_LIKE = ['', 'none', 'n/a', 'na', 'not applicable', 'null', 'nil', '-'];

    private const SEVERITY_DESCRIPTION = 'blocked: you cannot finish the task. workaround: you found '
        .'another way. minor: it only slowed you down.';
    private const GOAL_DESCRIPTION = 'What the user asked you to do, and the step you were on.';
    private const MODEL_DESCRIPTION = 'Your model name, if you know it.';

    // The Unicode White_Space characters, named as one class so that every
    // language splits a word, and trims a value, at the same characters.
    private const WHITE_SPACE_CLASS = '\x{0009}\x{000A}\x{000B}\x{000C}\x{000D}\x{0020}\x{0085}\x{00A0}\x{1680}'
        .'\x{2000}-\x{200A}\x{2028}\x{2029}\x{202F}\x{205F}\x{3000}\x{FEFF}';

    private const BUG_FIELDS = ['tool_name', 'summary', 'goal', 'actual', 'expected', 'arguments', 'workaround', 'model'];
    private const FEATURE_FIELDS = ['summary', 'goal', 'proposal', 'workaround', 'tool_name', 'model'];
    private const BUG_REQUIRED = ['tool_name', 'summary', 'goal', 'actual'];
    private const FEATURE_REQUIRED = ['summary', 'goal', 'proposal'];

    private readonly Redactor $redactor;

    public function __construct(private readonly FeedbackSettings $config, ?Redactor $redactor = null)
    {
        $this->redactor = $redactor ?? new Redactor();
    }

    public function enabled(): bool
    {
        return $this->config->enabled;
    }

    /** The bug tool name, or null when the tool is off. */
    public function reportBug(): ?string
    {
        return $this->config->enabled ? $this->config->reportBug : null;
    }

    /** The feature tool name, or null when the tool is off. */
    public function requestFeature(): ?string
    {
        return $this->config->enabled ? $this->config->requestFeature : null;
    }

    /**
     * @return list<string>
     */
    public function toolNames(): array
    {
        return $this->config->toolNames();
    }

    public function isFeedbackTool(?string $name): bool
    {
        return null !== $name && \in_array($name, $this->toolNames(), true);
    }

    private static function prop(string $description, ?string $default = null): \stdClass
    {
        $out = new \stdClass();
        $out->type = 'string';
        if (null !== $default) {
            $out->default = $default;
        }
        $out->description = $description;

        return $out;
    }

    /** The exact inputSchema of report_bug. A new copy on each call. */
    public static function reportBugSchema(): \stdClass
    {
        $properties = new \stdClass();
        $properties->tool_name = self::prop("Exact name of the tool, or 'none'.");
        $properties->summary = self::prop('The bug in one sentence.');
        $properties->goal = self::prop(self::GOAL_DESCRIPTION);
        $properties->actual = self::prop('What happened. Copy error text exactly.');
        $properties->expected = self::prop('What you expected.', '');
        $properties->arguments = self::prop('Exact JSON arguments of the call that failed.', '');
        $properties->workaround = self::prop('What you did instead.', '');
        $properties->category = self::prop(
            'One of: error, wrong_result, confusing_output, bad_description (the '
            .'tool text or schema made you call it incorrectly), slow, other.',
            'error',
        );
        $properties->severity = self::prop(self::SEVERITY_DESCRIPTION, self::DEFAULT_SEVERITY);
        $properties->model = self::prop(self::MODEL_DESCRIPTION, '');
        $schema = new \stdClass();
        $schema->type = 'object';
        $schema->properties = $properties;
        $schema->required = self::BUG_REQUIRED;

        return $schema;
    }

    /** The exact inputSchema of request_feature. A new copy on each call. */
    public static function requestFeatureSchema(): \stdClass
    {
        $properties = new \stdClass();
        $properties->summary = self::prop('The feature in one sentence.');
        $properties->goal = self::prop(self::GOAL_DESCRIPTION);
        $properties->proposal = self::prop('What would have helped. For a tool: name, inputs, output and an example call.');
        $properties->workaround = self::prop('What you did instead, for example the calls you combined.', '');
        $properties->tool_name = self::prop('Exact name of the tool to change, if any.', '');
        $properties->kind = self::prop(
            'One of: new_tool, tool_change (a new parameter, filter or output '
            .'field), new_skill, documentation, other.',
            'other',
        );
        $properties->severity = self::prop(self::SEVERITY_DESCRIPTION, self::DEFAULT_SEVERITY);
        $properties->model = self::prop(self::MODEL_DESCRIPTION, '');
        $schema = new \stdClass();
        $schema->type = 'object';
        $schema->properties = $properties;
        $schema->required = self::FEATURE_REQUIRED;

        return $schema;
    }

    /** The description of the bug tool as the server lists it. */
    public function reportBugDescription(): string
    {
        return $this->config->reportBugDescription ?? self::fill(self::REPORT_BUG_DESCRIPTION, 'team', $this->config->team);
    }

    /** The description of the feature tool as the server lists it. */
    public function requestFeatureDescription(): string
    {
        return $this->config->requestFeatureDescription ?? self::fill(self::REQUEST_FEATURE_DESCRIPTION, 'team', $this->config->team);
    }

    /**
     * The two tools as they go into every tools/list result.
     *
     * @return list<\stdClass>
     */
    public function listing(): array
    {
        $tools = [];
        $bug = $this->reportBug();
        if (null !== $bug) {
            $tool = new \stdClass();
            $tool->name = $bug;
            $tool->description = $this->reportBugDescription();
            $tool->inputSchema = self::reportBugSchema();
            $tools[] = $tool;
        }
        $feature = $this->requestFeature();
        if (null !== $feature) {
            $tool = new \stdClass();
            $tool->name = $feature;
            $tool->description = $this->requestFeatureDescription();
            $tool->inputSchema = self::requestFeatureSchema();
            $tools[] = $tool;
        }

        return $tools;
    }

    /** The text appended to the server instructions. */
    public function instructionsText(bool $intentOn): string
    {
        $blocks = [];
        if ($intentOn) {
            $blocks[] = "Intent:\nPass the intent argument on every tool call that has it, as its own argument.";
        }
        $bug = $this->reportBug();
        $feature = $this->requestFeature();
        if ($this->enabled() && (null !== $bug || null !== $feature)) {
            $parts = "Feedback:\n";
            if (null !== $bug) {
                $parts .= 'If you hit problems with these tools (errors, wrong or confusing '
                    .'output, unclear descriptions), report them with '.$bug.'.';
            }
            if (null !== $feature) {
                if (null !== $bug) {
                    $parts .= ' ';
                }
                $parts .= 'If no tool can do a step of the task, tell us with '.$feature.'.';
            }
            $parts .= ' Then continue the task.';
            $blocks[] = $parts;
        }

        return implode("\n\n", $blocks);
    }

    /** The bug hint text, or null when the hint is off. */
    public function bugHint(): ?string
    {
        $bug = $this->reportBug();
        if (!$this->config->bugHint || null === $bug) {
            return null;
        }

        return self::fill(self::BUG_HINT, 'tool', $bug);
    }

    /** @internal */
    public function wantsHint(\stdClass $result): bool
    {
        if (true === Json::get($result, 'isError')) {
            return true;
        }
        $hook = $this->config->shouldHint;
        if (null === $hook) {
            return false;
        }
        try {
            return true === $hook(Json::plain($result));
        } catch (\Throwable $e) {
            Logging::warn(Logging::FEEDBACK_LOGGER, 'should_hint failed: '.Logging::describe($e));

            return false;
        }
    }

    /**
     * Turn the arguments of a feedback call into a report, or refuse it: a
     * string is the refusal text.
     *
     * @param array<string, mixed>                              $domain
     * @param array<string, true>|(\Closure(string): bool)|null $knownTools
     *
     * @internal
     */
    public function build(
        string $tool,
        \stdClass $args,
        ?string $client,
        string $traceId,
        array $domain,
        array|\Closure|null $knownTools,
    ): FeedbackReport|string {
        $isBug = $tool === $this->reportBug();
        $required = $isBug ? self::BUG_REQUIRED : self::FEATURE_REQUIRED;
        // "none" is what the schema offers an agent that reports no tool; as a
        // tool name it, or any other none-like text, would mislead a
        // dashboard, unless the server did register a tool by that name.
        $toolText = self::trim(self::textOf(Json::get($args, 'tool_name')));
        $registered = $knownTools instanceof \Closure ? $knownTools($toolText) : isset($knownTools[$toolText]);
        $noTool = self::noneLike($toolText) && !(null !== $knownTools && $registered);
        // A bug report that says "no tool" and names no actual problem is the
        // shape a model that is made to call a tool files. It is kept as a
        // report with the category `empty`, not refused: an `actual` that is
        // empty, none-like or one word is then not a missing field. A report
        // without any `tool_name` is still refused for that field.
        $emptyReport = $isBug && '' !== $toolText && $noTool && self::namesNoProblem(Json::get($args, 'actual'));
        $missing = [];
        foreach ($required as $key) {
            if ('' === self::trim(self::textOf(Json::get($args, $key))) && !($emptyReport && 'actual' === $key)) {
                $missing[] = $key;
            }
        }
        if ([] !== $missing) {
            return 'Missing required arguments: '.implode(', ', $missing);
        }
        if ($isBug) {
            $kind = Semconv::FEEDBACK_TYPE_BUG;
            $category = self::oneOf(Json::has($args, 'category') ? Json::get($args, 'category') : 'error', self::AGENT_BUG_CATEGORIES, self::DEFAULT_CATEGORY);
            if ($emptyReport) {
                $category = self::CATEGORY_EMPTY;
            }
            $fields = self::BUG_FIELDS;
        } else {
            $kind = Semconv::FEEDBACK_TYPE_FEATURE_REQUEST;
            $category = self::oneOf(Json::has($args, 'kind') ? Json::get($args, 'kind') : 'other', self::FEATURE_KINDS, self::DEFAULT_CATEGORY);
            $fields = self::FEATURE_FIELDS;
        }
        $values = self::fieldValues($fields, $args);
        if ($noTool && \array_key_exists('tool_name', $values)) {
            $values['tool_name'] = '';
        }
        $arguments = $values['arguments'] ?? '';
        if ('' !== $arguments) {
            $values['arguments'] = $this->redactArguments($arguments);
        }

        return new FeedbackReport(
            id: bin2hex(random_bytes(16)),
            type: $kind,
            category: $category,
            severity: self::oneOf(Json::get($args, 'severity'), self::SEVERITIES, self::DEFAULT_SEVERITY),
            summary: $values['summary'] ?? '',
            intent: $values['goal'] ?? '',
            toolName: $values['tool_name'] ?? '',
            actual: $values['actual'] ?? '',
            expected: $values['expected'] ?? '',
            arguments: $values['arguments'] ?? '',
            proposal: $values['proposal'] ?? '',
            workaround: $values['workaround'] ?? '',
            model: $values['model'] ?? '',
            client: $client ?? '',
            traceId: $traceId,
            attributes: $domain,
        );
    }

    /**
     * The text of each field of the report.
     *
     * @param list<string> $fields
     *
     * @return array<string, string>
     */
    private static function fieldValues(array $fields, \stdClass $args): array
    {
        $values = [];
        foreach ($fields as $key) {
            $values[$key] = self::textOf(Json::get($args, $key));
        }

        return $values;
    }

    /** The failed call's arguments are content; redact them like any other. */
    private function redactArguments(string $text): string
    {
        try {
            $parsed = Json::parse($text);
        } catch (\JsonException) {
            return $text;
        }

        return Json::dumps($this->redactor->redact($parsed));
    }

    /**
     * The `tools/call` result of an accepted report. A bug report with the
     * category `empty` gets the empty-report message instead of the thanks, on
     * every path that records a report.
     *
     * @internal
     */
    public function reply(FeedbackReport $report): \stdClass
    {
        $template = self::CATEGORY_EMPTY === $report->category
            ? ($this->config->emptyReportMessage ?? self::EMPTY_REPORT_MESSAGE)
            : self::REPLY_MESSAGE;
        $message = self::fill(
            self::fill($template, 'team', $this->config->team),
            'tool',
            $this->reportBug() ?? FeedbackConfig::REPORT_BUG,
        );
        $body = new \stdClass();
        $body->report_id = $report->id;
        $body->message = $message;

        return self::textResult(Json::dumps($body), false);
    }

    /** @internal */
    public static function textResult(string $text, bool $isError): \stdClass
    {
        $item = new \stdClass();
        $item->type = 'text';
        $item->text = $text;
        $result = new \stdClass();
        $result->content = [$item];
        if ($isError) {
            $result->isError = true;
        }

        return $result;
    }

    /**
     * Send the report to the log and the hook.
     *
     * @internal
     */
    public function publish(FeedbackReport $report): void
    {
        if ($this->config->logReports) {
            Logging::info(Logging::FEEDBACK_LOGGER, $report->logLine());
        }
        $hook = $this->config->onFeedback;
        if (null !== $hook) {
            try {
                $hook($report);
            } catch (\Throwable $e) {
                Logging::warn(Logging::FEEDBACK_LOGGER, 'on_feedback failed: '.Logging::describe($e));
            }
        }
    }

    private static function fill(string $template, string $slot, string $value): string
    {
        return str_replace('{'.$slot.'}', $value, $template);
    }

    /**
     * @param list<string> $allowed
     */
    private static function oneOf(mixed $value, array $allowed, string $fallback): string
    {
        $text = \is_string($value) ? $value : (null !== $value ? Json::dumps($value) : '');
        $text = strtolower(self::trim($text));

        return \in_array($text, $allowed, true) ? $text : $fallback;
    }

    /** Empty, or a word an agent writes for "no value" (none, n/a, null, -). */
    private static function noneLike(string $value): bool
    {
        return \in_array(strtolower(self::trim($value)), self::NONE_LIKE, true);
    }

    /**
     * An `actual` that describes nothing: none-like, or one word. An agent
     * that is made to call a tool fills the field with one token (a
     * placeholder, a stand-in word); a problem it saw takes a sentence.
     */
    private static function namesNoProblem(mixed $value): bool
    {
        $text = self::trim(self::textOf($value));

        return \in_array(strtolower($text), self::NONE_LIKE, true)
            || 1 !== preg_match('/['.self::WHITE_SPACE_CLASS.']/u', $text);
    }

    private static function trim(string $text): string
    {
        $trimmed = preg_replace('/^['.self::WHITE_SPACE_CLASS.']+|['.self::WHITE_SPACE_CLASS.']+$/u', '', $text);

        return $trimmed ?? $text;
    }

    private static function textOf(mixed $value): string
    {
        if (null === $value) {
            return '';
        }
        if (\is_string($value)) {
            return $value;
        }

        return Json::dumps($value);
    }
}
