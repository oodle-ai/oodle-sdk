# SPDX-License-Identifier: Apache-2.0
"""The report_bug and request_feature tools.

Few fields are required: each required field is a reason for an agent not
to report. An unknown category, kind or severity maps to a default, so a
report is never refused for its shape. The contract is
``spec/mcp/feedback.schema.json``.
"""

from __future__ import annotations

import json
import logging
import re
import uuid
from collections.abc import Container, Mapping
from dataclasses import dataclass, field
from typing import Any, Final

from oodle_sdk._core import semconv
from oodle_sdk._core.content import Redactor, dumps
from oodle_sdk.mcp.config import REPORT_BUG, FeedbackConfig

logger = logging.getLogger("oodle_sdk.mcp.feedback")

SEVERITIES: Final = ("blocked", "workaround", "minor")
DEFAULT_SEVERITY: Final = "workaround"
BUG_CATEGORIES: Final = (
    "error",
    "wrong_result",
    "confusing_output",
    "bad_description",
    "slow",
    "other",
    "empty",
)
# The category the SDK sets when a bug report names no tool and no actual
# problem: a model that is made to call a tool files such a report, and a
# dashboard or a triage query skips the category.
CATEGORY_EMPTY: Final = "empty"
_NONE_LIKE: Final = frozenset(
    {"", "none", "n/a", "na", "not applicable", "null", "nil", "-"}
)
# The categories an agent may send. ``empty`` is the SDK's own verdict, so an
# agent that sends it for a real problem gets the default.
AGENT_BUG_CATEGORIES: Final = tuple(c for c in BUG_CATEGORIES if c != CATEGORY_EMPTY)
FEATURE_KINDS: Final = (
    "new_tool",
    "tool_change",
    "new_skill",
    "documentation",
    "other",
)
DEFAULT_CATEGORY: Final = "other"

# The log line is cut, the span is not: one very long line is hard to read
# and a log pipeline can drop it, while a span attribute is one record.
MAX_FIELD_CHARS: Final = 8000
MAX_SHORT_CHARS: Final = {"summary": 500, "tool_name": 128, "model": 128}

SEVERITY_DESCRIPTION: Final = (
    "blocked: you cannot finish the task. workaround: you found another way. "
    "minor: it only slowed you down."
)
GOAL_DESCRIPTION: Final = "What the user asked you to do, and the step you were on."
MODEL_DESCRIPTION: Final = "Your model name, if you know it."

REPORT_BUG_DESCRIPTION: Final = (
    "Tell {team} about a bug in a tool: an error that you did not cause, a wrong "
    "or confusing result, or a description that made you call a tool incorrectly. "
    "Not for your own argument mistakes or for queries that found no data. One "
    "report for each bug. Returns at once."
)
REQUEST_FEATURE_DESCRIPTION: Final = (
    "Tell {team} what tool, skill or tool feature you needed: no tool could do a "
    "step, you combined many calls to get one answer, or a tool lacks a parameter "
    "or field. One request for each feature. Returns at once."
)
REPLY_MESSAGE: Final = (
    "Thank you. Every report reaches {team}. "
    "Do not wait for a reply: continue the task."
)
BUG_HINT: Final = (
    "If this error seems like a bug or blocks your progress, report it with {tool}."
)
# The reply to a bug report with the category ``empty``: the generic thanks
# would confirm a model that files reports without a problem in them.
EMPTY_REPORT_MESSAGE: Final = (
    "This report names no tool and no problem, so it is recorded as empty. "
    "Call {tool} only when a tool failed you. Continue the task."
)

REPORT_BUG_SCHEMA: Final[dict[str, Any]] = {
    "type": "object",
    "properties": {
        "tool_name": {
            "type": "string",
            "description": "Exact name of the tool, or 'none'.",
        },
        "summary": {"type": "string", "description": "The bug in one sentence."},
        "goal": {"type": "string", "description": GOAL_DESCRIPTION},
        "actual": {
            "type": "string",
            "description": "What happened. Copy error text exactly.",
        },
        "expected": {
            "type": "string",
            "default": "",
            "description": "What you expected.",
        },
        "arguments": {
            "type": "string",
            "default": "",
            "description": "Exact JSON arguments of the call that failed.",
        },
        "workaround": {
            "type": "string",
            "default": "",
            "description": "What you did instead.",
        },
        "category": {
            "type": "string",
            "default": "error",
            "description": (
                "One of: error, wrong_result, confusing_output, bad_description (the "
                "tool text or schema made you call it incorrectly), slow, other."
            ),
        },
        "severity": {
            "type": "string",
            "default": DEFAULT_SEVERITY,
            "description": SEVERITY_DESCRIPTION,
        },
        "model": {"type": "string", "default": "", "description": MODEL_DESCRIPTION},
    },
    "required": ["tool_name", "summary", "goal", "actual"],
}
REQUEST_FEATURE_SCHEMA: Final[dict[str, Any]] = {
    "type": "object",
    "properties": {
        "summary": {"type": "string", "description": "The feature in one sentence."},
        "goal": {"type": "string", "description": GOAL_DESCRIPTION},
        "proposal": {
            "type": "string",
            "description": (
                "What would have helped. For a tool: name, inputs, output and an "
                "example call."
            ),
        },
        "workaround": {
            "type": "string",
            "default": "",
            "description": "What you did instead, for example the calls you combined.",
        },
        "tool_name": {
            "type": "string",
            "default": "",
            "description": "Exact name of the tool to change, if any.",
        },
        "kind": {
            "type": "string",
            "default": "other",
            "description": (
                "One of: new_tool, tool_change (a new parameter, filter or output "
                "field), new_skill, documentation, other."
            ),
        },
        "severity": {
            "type": "string",
            "default": DEFAULT_SEVERITY,
            "description": SEVERITY_DESCRIPTION,
        },
        "model": {"type": "string", "default": "", "description": MODEL_DESCRIPTION},
    },
    "required": ["summary", "goal", "proposal"],
}

# Report field -> span attribute. `goal` is the same concept as the intent of
# a tool call, so it takes that name; `client` is already on the span as
# mcp.client.name and gets no copy.
FIELD_ATTRIBUTES: Final = {
    "id": semconv.GEN_AI_FEEDBACK_ID,
    "type": semconv.GEN_AI_FEEDBACK_TYPE,
    "category": semconv.GEN_AI_FEEDBACK_CATEGORY,
    "severity": semconv.GEN_AI_FEEDBACK_SEVERITY,
    "summary": semconv.GEN_AI_FEEDBACK_SUMMARY,
    "intent": semconv.GEN_AI_TOOL_CALL_INTENT,
    "actual": semconv.GEN_AI_FEEDBACK_ACTUAL,
    "expected": semconv.GEN_AI_FEEDBACK_EXPECTED,
    "arguments": semconv.GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS,
    "proposal": semconv.GEN_AI_FEEDBACK_PROPOSAL,
    "workaround": semconv.GEN_AI_FEEDBACK_WORKAROUND,
    "model": semconv.GEN_AI_FEEDBACK_MODEL,
    "tool_name": semconv.GEN_AI_FEEDBACK_TOOL_NAME,
}
_BUG_FIELDS: Final = (
    "tool_name",
    "summary",
    "goal",
    "actual",
    "expected",
    "arguments",
    "workaround",
    "model",
)
_FEATURE_FIELDS: Final = (
    "summary",
    "goal",
    "proposal",
    "workaround",
    "tool_name",
    "model",
)


@dataclass
class FeedbackReport:
    """One accepted report: what the hook receives and what the log line holds."""

    id: str
    type: str
    category: str
    severity: str
    summary: str
    intent: str
    tool_name: str = ""
    actual: str = ""
    expected: str = ""
    arguments: str = ""
    proposal: str = ""
    workaround: str = ""
    model: str = ""
    client: str = ""
    trace_id: str = ""
    attributes: dict[str, Any] = field(default_factory=dict[str, Any])

    def fields(self) -> dict[str, Any]:
        """The set fields, in schema order, without the empty ones."""
        out: dict[str, Any] = {}
        for key in (
            "id",
            "type",
            "category",
            "severity",
            "tool_name",
            "summary",
            "intent",
            "actual",
            "expected",
            "arguments",
            "proposal",
            "workaround",
            "model",
            "client",
            "trace_id",
        ):
            value = getattr(self, key)
            if value != "" or key == "trace_id":
                out[key] = value
        if self.attributes:
            out["attributes"] = dict(self.attributes)
        return out

    def span_attributes(self) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for key, attr in FIELD_ATTRIBUTES.items():
            value = getattr(self, key)
            if value:
                out[attr] = value
        out.update(self.attributes)
        return out

    def log_line(self) -> str:
        cut: dict[str, Any] = {}
        for key, value in self.fields().items():
            if key == "attributes":
                cut[key] = value
                continue
            text = value if isinstance(value, str) else str(value)
            limit = MAX_SHORT_CHARS.get(key, MAX_FIELD_CHARS)
            if len(text) > limit:
                text = text[:limit] + f"... [cut from {len(text)} chars]"
            cut[key] = text
        return "MCP agent feedback: " + json.dumps(
            cut, separators=(",", ":"), ensure_ascii=False
        )


@dataclass(frozen=True)
class Refusal:
    """The only refusal: required fields are missing."""

    text: str


def _one_of(value: Any, allowed: tuple[str, ...], default: str) -> str:
    text = (
        value if isinstance(value, str) else dumps(value) if value is not None else ""
    )
    text = text.strip().lower()
    return text if text in allowed else default


def _none_like(value: Any) -> bool:
    """Empty, or a word an agent writes for "no value" (none, n/a, null, -)."""
    return _text(value).strip().lower() in _NONE_LIKE


# The Unicode White_Space characters, named as one class so that both
# languages split a word at the same characters.
_WHITE_SPACE: Final = re.compile(
    r"[\t\n\v\f\r \u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]"
)


def _names_no_problem(value: Any) -> bool:
    """An ``actual`` that describes nothing: none-like, or one word.

    An agent that is made to call a tool fills the field with one token
    (a placeholder, a stand-in word); a problem it saw takes a sentence.
    """
    text = _text(value).strip()
    return text.lower() in _NONE_LIKE or _WHITE_SPACE.search(text) is None


def _text(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    return dumps(value)


class Feedback:
    """Lists the feedback tools and turns a call into a report."""

    def __init__(
        self, config: FeedbackConfig, redactor: Redactor | None = None
    ) -> None:
        self._config = config
        self._redactor = redactor or Redactor()
        # Read on every message; the configuration does not change.
        self._names = config.tool_names()

    @property
    def enabled(self) -> bool:
        return self._config.enabled

    @property
    def report_bug(self) -> str | None:
        return self._config.report_bug if self._config.enabled else None

    @property
    def request_feature(self) -> str | None:
        return self._config.request_feature if self._config.enabled else None

    def tool_names(self) -> frozenset[str]:
        return self._names

    def is_feedback_tool(self, name: str | None) -> bool:
        return name is not None and name in self._names

    def listing(self) -> list[dict[str, Any]]:
        """The two tools as they go into every tools/list result."""
        team = self._config.team
        tools: list[dict[str, Any]] = []
        if self.report_bug:
            tools.append(
                {
                    "name": self.report_bug,
                    "description": self._config.report_bug_description
                    or REPORT_BUG_DESCRIPTION.format(team=team),
                    "inputSchema": json.loads(json.dumps(REPORT_BUG_SCHEMA)),
                }
            )
        if self.request_feature:
            tools.append(
                {
                    "name": self.request_feature,
                    "description": self._config.request_feature_description
                    or REQUEST_FEATURE_DESCRIPTION.format(team=team),
                    "inputSchema": json.loads(json.dumps(REQUEST_FEATURE_SCHEMA)),
                }
            )
        return tools

    def instructions_text(self, intent_on: bool) -> str:
        """The text appended to the server instructions."""
        blocks: list[str] = []
        if intent_on:
            blocks.append(
                "Intent:\nPass the intent argument on every tool call that has it, "
                "as its own argument."
            )
        if self.enabled and (self.report_bug or self.request_feature):
            parts = ["Feedback:\n"]
            if self.report_bug:
                parts.append(
                    "If you hit problems with these tools (errors, wrong or confusing "
                    "output, unclear descriptions), report them with "
                    f"{self.report_bug}."
                )
            if self.request_feature:
                if self.report_bug:
                    parts.append(" ")
                parts.append(
                    f"If no tool can do a step of the task, tell us with "
                    f"{self.request_feature}."
                )
            parts.append(" Then continue the task.")
            blocks.append("".join(parts))
        return "\n\n".join(blocks)

    def bug_hint(self) -> str | None:
        if not self._config.bug_hint or not self.report_bug:
            return None
        return BUG_HINT.format(tool=self.report_bug)

    def wants_hint(self, result: Mapping[str, Any]) -> bool:
        if result.get("isError") is True:
            return True
        hook = self._config.should_hint
        if hook is None:
            return False
        try:
            return bool(hook(result))
        except Exception:
            logger.warning("should_hint failed", exc_info=True)
            return False

    def build(
        self,
        tool: str,
        arguments: Mapping[str, Any],
        *,
        client: str | None,
        trace_id: str,
        domain: Mapping[str, Any],
        known_tools: Container[str] | None = None,
    ) -> FeedbackReport | Refusal:
        """Turn the arguments of a feedback call into a report, or refuse it.

        ``known_tools`` are the names the server registered: a none-like
        tool name stays a tool name when it is one of them.
        """
        is_bug = tool == self.report_bug
        schema = REPORT_BUG_SCHEMA if is_bug else REQUEST_FEATURE_SCHEMA
        # "none" is what the schema offers an agent that reports no tool; as a
        # tool name it, or any other none-like text, would mislead a dashboard,
        # unless the server did register a tool by that name.
        tool_text = _text(arguments.get("tool_name")).strip()
        no_tool = _none_like(tool_text) and not (
            known_tools is not None and tool_text in known_tools
        )
        # A bug report that says "no tool" and names no actual problem is the
        # shape a model that is made to call a tool files. It is kept as a
        # report with the category ``empty``, not refused: an ``actual`` that
        # is empty, none-like or one word is then not a missing field. A
        # report without any ``tool_name`` is still refused for that field.
        empty_report = (
            is_bug
            and tool_text != ""
            and no_tool
            and _names_no_problem(arguments.get("actual"))
        )
        missing = [
            key
            for key in schema["required"]
            if _text(arguments.get(key)).strip() == ""
            and not (empty_report and key == "actual")
        ]
        if missing:
            return Refusal("Missing required arguments: " + ", ".join(missing))
        if is_bug:
            kind = semconv.FEEDBACK_TYPE_BUG
            category = _one_of(
                arguments.get("category", "error"),
                AGENT_BUG_CATEGORIES,
                DEFAULT_CATEGORY,
            )
            if empty_report:
                category = CATEGORY_EMPTY
            fields: tuple[str, ...] = _BUG_FIELDS
        else:
            kind = semconv.FEEDBACK_TYPE_FEATURE_REQUEST
            category = _one_of(
                arguments.get("kind", "other"), FEATURE_KINDS, DEFAULT_CATEGORY
            )
            fields = _FEATURE_FIELDS
        values = {key: _text(arguments.get(key)) for key in fields}
        if no_tool and "tool_name" in values:
            values["tool_name"] = ""
        if values.get("arguments"):
            values["arguments"] = self._redact_arguments(values["arguments"])
        return FeedbackReport(
            id=uuid.uuid4().hex,
            type=kind,
            category=category,
            severity=_one_of(arguments.get("severity"), SEVERITIES, DEFAULT_SEVERITY),
            summary=values["summary"],
            intent=values["goal"],
            tool_name=values.get("tool_name", ""),
            actual=values.get("actual", ""),
            expected=values.get("expected", ""),
            arguments=values.get("arguments", ""),
            proposal=values.get("proposal", ""),
            workaround=values.get("workaround", ""),
            model=values.get("model", ""),
            client=client or "",
            trace_id=trace_id,
            attributes=dict(domain),
        )

    def _redact_arguments(self, text: str) -> str:
        """The failed call's arguments are content; redact them like any other."""
        try:
            parsed = json.loads(text)
        except ValueError:
            return text
        return dumps(self._redactor.redact(parsed))

    def reply(self, report: FeedbackReport) -> dict[str, Any]:
        """The ``tools/call`` result of an accepted report.

        A bug report with the category ``empty`` gets the empty-report
        message instead of the thanks, on every path that records a report.
        """
        if report.category == CATEGORY_EMPTY:
            template = self._config.empty_report_message or EMPTY_REPORT_MESSAGE
        else:
            template = REPLY_MESSAGE
        body = {"report_id": report.id, "message": self._fill(template)}
        return {"content": [{"type": "text", "text": dumps(body)}]}

    def _fill(self, template: str) -> str:
        # Plain replacement, not str.format: a host's own text may hold braces.
        return template.replace("{team}", self._config.team).replace(
            "{tool}", self.report_bug or REPORT_BUG
        )

    def publish(self, report: FeedbackReport) -> None:
        """Send the report to the log and the hook."""
        if self._config.log_reports:
            logger.info("%s", report.log_line())
        hook = self._config.on_feedback
        if hook is not None:
            try:
                hook(report)
            except Exception:
                logger.warning("on_feedback failed", exc_info=True)
