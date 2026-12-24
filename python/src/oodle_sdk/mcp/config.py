# SPDX-License-Identifier: Apache-2.0
"""Options of the MCP module and their resolution against the environment.

Code options win over environment variables, which win over defaults.
The names and defaults are the contract in ``spec/mcp``.
"""

from __future__ import annotations

import os
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field, replace
from typing import TYPE_CHECKING, Any, Final

from oodle_sdk._core.content import DEFAULT_MAX_CONTENT_CHARS

if TYPE_CHECKING:
    from oodle_sdk.mcp.feedback import FeedbackReport
    from oodle_sdk.mcp.message import ProviderRequest

ENV_INTENT: Final = "OODLE_MCP_INTENT"
ENV_FEEDBACK: Final = "OODLE_MCP_FEEDBACK"
ENV_CAPTURE_CONTENT: Final = "OODLE_MCP_CAPTURE_CONTENT"
ENV_OTEL_CAPTURE_CONTENT: Final = "OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT"
ENV_MAX_CONTENT_CHARS: Final = "OODLE_MCP_MAX_CONTENT_CHARS"
ENV_CAPTURE_TOOL_DEFINITIONS: Final = "OODLE_MCP_CAPTURE_TOOL_DEFINITIONS"

DEFAULT_INTENT_DESCRIPTION: Final = (
    "Why you call this: the user's goal. Example: 'find why checkout errors rose'."
)
DEFAULT_TEAM: Final = "the maintainers of this server"
REPORT_BUG: Final = "report_bug"
REQUEST_FEATURE: Final = "request_feature"

_FALSE: Final = frozenset({"false", "0", "no", "off"})
_TRUE: Final = frozenset({"true", "1", "yes", "on"})


def env_flag(name: str) -> bool | None:
    """Read a boolean environment variable; None when unset or unreadable."""
    raw = os.environ.get(name)
    if raw is None:
        return None
    value = raw.strip().lower()
    if value in _FALSE:
        return False
    if value in _TRUE:
        return True
    return None


@dataclass(frozen=True)
class IntentConfig:
    """The optional intent argument on each tool (``spec/mcp/intent.md``)."""

    enabled: bool = True
    property: str = "intent"
    description: str = DEFAULT_INTENT_DESCRIPTION
    exclude_tools: frozenset[str] = frozenset()
    recover_from_json_args: tuple[str, ...] = ()


@dataclass(frozen=True)
class FeedbackConfig:
    """The report_bug and request_feature tools (``spec/mcp/feedback.schema.json``).

    ``report_bug`` and ``request_feature`` hold the tool names; ``None``
    turns one tool off. ``team`` fills the ``{team}`` slot of the default
    descriptions and the reply; a per-tool description replaces the default
    text as a whole. ``empty_report_message`` replaces the reply to a bug
    report with the category ``empty`` (no tool, no problem); its ``{tool}``
    slot takes the report_bug name and ``{team}`` the team.
    """

    enabled: bool = True
    report_bug: str | None = REPORT_BUG
    request_feature: str | None = REQUEST_FEATURE
    team: str = DEFAULT_TEAM
    report_bug_description: str | None = None
    request_feature_description: str | None = None
    empty_report_message: str | None = None
    bug_hint: bool = True
    log_reports: bool = True
    on_feedback: Callable[[FeedbackReport], None] | None = None
    should_hint: Callable[[Mapping[str, Any]], bool] | None = None

    def tool_names(self) -> frozenset[str]:
        if not self.enabled:
            return frozenset()
        return frozenset(n for n in (self.report_bug, self.request_feature) if n)


@dataclass(frozen=True)
class McpConfig:
    """Every option of the MCP module. Unset options take the environment."""

    capture_content: bool | None = None
    capture_tool_definitions: bool = True
    max_content_chars: int | None = None
    redact_keys: Sequence[str] = ()
    keep_keys: Sequence[str] = ()
    trace_notifications: bool = False
    augment_instructions: bool = True
    intent: IntentConfig | bool = True
    feedback: FeedbackConfig | bool = True
    attributes: Mapping[str, Any] = field(default_factory=dict[str, Any])
    attributes_provider: Callable[[ProviderRequest], Mapping[str, Any]] | None = None
    baggage_attributes: Sequence[str] = ()
    metric_attributes: Sequence[str] = ()


@dataclass(frozen=True)
class Settings:
    """The options after resolution: no ``None`` and no ``bool`` shorthand."""

    capture_content: bool
    capture_tool_definitions: bool
    max_content_chars: int
    redact_keys: tuple[str, ...]
    keep_keys: tuple[str, ...]
    trace_notifications: bool
    augment_instructions: bool
    intent: IntentConfig
    feedback: FeedbackConfig
    attributes: Mapping[str, Any]
    attributes_provider: Callable[[ProviderRequest], Mapping[str, Any]] | None
    baggage_attributes: tuple[str, ...]
    metric_attributes: frozenset[str]

    @property
    def intent_on(self) -> bool:
        return self.intent.enabled

    @property
    def feedback_on(self) -> bool:
        return self.feedback.enabled and bool(self.feedback.tool_names())


def _capture_content(option: bool | None) -> bool:
    # Code wins. Then the SDK switch. Then the standard OpenTelemetry switch,
    # which can only turn capture off: a user who set it asked for less data,
    # never for more than the SDK switch allows.
    if option is not None:
        return option
    if env_flag(ENV_CAPTURE_CONTENT) is False:
        return False
    return env_flag(ENV_OTEL_CAPTURE_CONTENT) is not False


def _capture_tool_definitions(option: bool) -> bool:
    # Its own switch, not capture_content: a tool definition is what the
    # server gives every client, not data of a user. The environment turns
    # it off, never on, as for the other features.
    return option and env_flag(ENV_CAPTURE_TOOL_DEFINITIONS) is not False


def _max_content_chars(option: int | None) -> int:
    if option is not None:
        return option
    raw = os.environ.get(ENV_MAX_CONTENT_CHARS)
    if raw and raw.strip().isdigit():
        return int(raw)
    return DEFAULT_MAX_CONTENT_CHARS


def _feature(option: Any, env: str, default_cls: Any) -> Any:
    if isinstance(option, bool):
        enabled = option
        value = default_cls()
    else:
        value = option
        enabled = value.enabled
    env_value = env_flag(env)
    # The environment turns a feature off, never on: an operator can quiet
    # a deployment, but code that asked for a feature off stays off.
    if env_value is False:
        enabled = False
    if value.enabled != enabled:
        value = replace(value, enabled=enabled)
    return value


def resolve(config: McpConfig | None = None) -> Settings:
    """Resolve the options against the environment."""
    config = config or McpConfig()
    return Settings(
        capture_content=_capture_content(config.capture_content),
        capture_tool_definitions=_capture_tool_definitions(
            config.capture_tool_definitions
        ),
        max_content_chars=_max_content_chars(config.max_content_chars),
        redact_keys=tuple(config.redact_keys),
        keep_keys=tuple(config.keep_keys),
        trace_notifications=config.trace_notifications,
        augment_instructions=config.augment_instructions,
        intent=_feature(config.intent, ENV_INTENT, IntentConfig),
        feedback=_feature(config.feedback, ENV_FEEDBACK, FeedbackConfig),
        attributes=dict(config.attributes),
        attributes_provider=config.attributes_provider,
        baggage_attributes=tuple(config.baggage_attributes),
        metric_attributes=frozenset(config.metric_attributes),
    )
