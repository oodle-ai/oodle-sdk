# SPDX-License-Identifier: Apache-2.0
"""The surface a host uses when it runs tools behind a wrapper of its own.

``record_feedback`` records a report the host's code received, ``set_intent``
records an intent found inside nested arguments, ``ToolRun.set_error`` marks
a helper span failed, and ``oodle_sdk.semconv`` names every attribute.
"""

from __future__ import annotations

import json
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import replace
from typing import Any

import pytest
from opentelemetry import trace
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import ReadableSpan, TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from oodle_sdk import semconv
from oodle_sdk._core import semconv as private_semconv
from oodle_sdk.mcp import FeedbackConfig, FeedbackReport, McpConfig, ServerCore
from oodle_sdk.mcp.core import InboundMessage, ServerRegistry
from oodle_sdk.mcp.message import TransportInfo

REQUEST: dict[str, Any] = {
    "jsonrpc": "2.0",
    "id": 7,
    "method": "tools/call",
    "params": {
        "name": "call_tool",
        "arguments": {"tool": "add", "args": {"a": 1}},
        "_meta": {semconv.META_CLIENT_INFO: {"name": "agent", "version": "2"}},
    },
}
REPORT: dict[str, Any] = {
    "tool_name": "add",
    "summary": "wrong sum",
    "goal": "add two numbers",
    "actual": "3",
    "expected": "4",
}
FEATURE: dict[str, Any] = {
    "summary": "a host filter",
    "goal": "list pods of one host",
    "proposal": "add a host argument",
}


class Harness:
    def __init__(self, *, tools: list[str] | None = None, **options: Any) -> None:
        self.exporter = InMemorySpanExporter()
        provider = TracerProvider()
        provider.add_span_processor(SimpleSpanProcessor(self.exporter))
        self.reader = InMemoryMetricReader()
        self.reports: list[FeedbackReport] = []
        feedback = options.pop("feedback", FeedbackConfig())
        config = McpConfig(
            feedback=replace(feedback, on_feedback=self.reports.append), **options
        )
        self.core = ServerCore(
            config,
            ServerRegistry(tools=tools) if tools is not None else None,
            tracer_provider=provider,
            meter_provider=MeterProvider(
                metric_readers=[self.reader],
                resource=Resource.create({"service.instance.id": "host-test"}),
            ),
        )

    def span(self, name: str) -> ReadableSpan:
        return next(s for s in self.exporter.get_finished_spans() if s.name == name)

    def attrs(self, name: str) -> dict[str, Any]:
        return dict(self.span(name).attributes or {})

    def report(self) -> FeedbackReport:
        assert len(self.reports) == 1, self.reports
        return self.reports[0]

    def counter_points(self) -> list[dict[str, Any]]:
        data = self.reader.get_metrics_data()
        out: list[dict[str, Any]] = []
        for rm in data.resource_metrics:
            for sm in rm.scope_metrics:
                for metric in sm.metrics:
                    if metric.name == semconv.METRIC_GEN_AI_FEEDBACK_REPORTS:
                        out.extend(dict(p.attributes) for p in metric.data.data_points)
        return out

    @contextmanager
    def request(self) -> Iterator[InboundMessage]:
        """Run the body inside the wrapper tool's request."""
        inbound = self.core.receive(REQUEST, TransportInfo(kind="stdio"))
        try:
            yield inbound
        finally:
            inbound.complete({"jsonrpc": "2.0", "id": 7, "result": {"content": []}})


def body_of(result: dict[str, Any]) -> dict[str, Any]:
    return dict(json.loads(result["content"][0]["text"]))


def test_record_feedback_gives_the_reply_of_a_direct_call() -> None:
    h = Harness()
    with h.request():
        result = h.core.record_feedback("report_bug", REPORT)
    body = body_of(result)
    assert set(body) == {"report_id", "message"}
    assert h.report().id == body["report_id"]


def test_record_feedback_inside_a_request_names_its_client() -> None:
    h = Harness()
    with h.request():
        h.core.record_feedback("report_bug", REPORT)
    assert h.report().client == "agent"
    assert h.attrs("execute_tool report_bug")[semconv.MCP_CLIENT_NAME] == "agent"


def test_an_explicit_client_wins_inside_a_request() -> None:
    h = Harness()
    with h.request():
        h.core.record_feedback("report_bug", REPORT, client="batch")
    assert h.report().client == "batch"


def test_record_feedback_inside_a_request_joins_its_trace() -> None:
    h = Harness()
    with h.request():
        h.core.record_feedback("report_bug", REPORT)
    request = h.span("tools/call call_tool")
    helper = h.span("execute_tool report_bug")
    assert h.report().trace_id == format(request.context.trace_id, "032x")
    assert helper.parent is not None
    assert helper.parent.span_id == request.context.span_id


def test_record_feedback_inside_a_request_takes_its_domain_attributes() -> None:
    h = Harness(
        attributes={"example.region": "eu"}, metric_attributes=["example.region"]
    )
    with h.request():
        h.core.record_feedback("report_bug", REPORT)
    assert h.report().attributes == {"example.region": "eu"}
    assert h.counter_points() == [
        {
            semconv.GEN_AI_FEEDBACK_TYPE: "bug",
            semconv.GEN_AI_FEEDBACK_CATEGORY: "error",
            semconv.GEN_AI_FEEDBACK_SEVERITY: "workaround",
            semconv.GEN_AI_FEEDBACK_TOOL_NAME: "add",
            "example.region": "eu",
        }
    ]


def test_the_feedback_helper_span_carries_the_report_and_the_reply() -> None:
    h = Harness()
    with h.request():
        result = h.core.record_feedback("report_bug", REPORT)
    attrs = h.attrs("execute_tool report_bug")
    assert attrs[semconv.GEN_AI_FEEDBACK_TOOL_NAME] == "add"
    assert json.loads(str(attrs[semconv.GEN_AI_TOOL_CALL_RESULT])) == result


def test_record_feedback_outside_a_request_names_the_client_it_is_given() -> None:
    h = Harness()
    result = h.core.record_feedback("request_feature", FEATURE, client="batch")
    assert "isError" not in result
    assert h.report().type == "feature_request"
    assert h.report().client == "batch"
    assert h.report().trace_id == ""
    assert h.span("execute_tool request_feature").parent is None


def test_record_feedback_outside_a_request_runs_the_provider() -> None:
    seen: list[str | None] = []

    def provider(request: Any) -> dict[str, str]:
        seen.append(request.tool_name)
        return {"example.tenant": "acme"}

    h = Harness(attributes_provider=provider, metric_attributes=["example.tenant"])
    h.core.record_feedback("report_bug", REPORT, client="batch")
    assert seen == ["report_bug"]
    assert h.report().attributes == {"example.tenant": "acme"}
    assert h.attrs("execute_tool report_bug")["example.tenant"] == "acme"
    assert h.counter_points()[0]["example.tenant"] == "acme"


def test_an_empty_bug_report_is_accepted_not_refused() -> None:
    h = Harness()
    result = h.core.record_feedback(
        "report_bug", {"tool_name": "none", "summary": "nothing", "goal": "g"}
    )
    assert "isError" not in result
    assert h.report().category == "empty"
    assert h.report().tool_name == ""
    assert h.report().actual == ""


@pytest.mark.parametrize("actual", ["placeholder", "noop", "tbd", "ECONNREFUSED"])
def test_a_one_word_actual_with_no_tool_is_empty(actual: str) -> None:
    h = Harness()
    h.core.record_feedback(
        "report_bug",
        {"tool_name": "none", "summary": "nothing", "goal": "g", "actual": actual},
    )
    assert h.report().category == "empty"


def test_not_applicable_is_none_like() -> None:
    h = Harness()
    h.core.record_feedback(
        "report_bug",
        {"tool_name": "none", "summary": "s", "goal": "g", "actual": "Not applicable"},
    )
    assert h.report().category == "empty"


def test_a_sentence_in_actual_with_no_tool_is_a_real_report() -> None:
    h = Harness()
    h.core.record_feedback(
        "report_bug",
        {
            "tool_name": "none",
            "summary": "no tool lists hosts",
            "goal": "g",
            "actual": "no tool could list the hosts",
        },
    )
    assert h.report().category == "error"


def test_a_one_word_actual_with_a_named_tool_is_a_real_report() -> None:
    h = Harness(tools=["add"])
    h.core.record_feedback("report_bug", {**REPORT, "actual": "timeout"})
    assert h.report().category == "error"
    assert h.report().tool_name == "add"


def test_an_empty_bug_report_gets_the_empty_reply() -> None:
    h = Harness()
    result = h.core.record_feedback(
        "report_bug", {"tool_name": "none", "summary": "nothing", "goal": "g"}
    )
    message = body_of(result)["message"]
    assert message.startswith("This report names no tool and no problem")
    assert "Call report_bug only when a tool failed you" in message


def test_the_empty_reply_is_configurable_and_fills_the_tool_slot() -> None:
    h = Harness(
        feedback=FeedbackConfig(
            report_bug="file_bug",
            empty_report_message="No problem here; {tool} is for failures.",
        )
    )
    empty = h.core.record_feedback(
        "file_bug", {"tool_name": "none", "summary": "nothing", "goal": "g"}
    )
    real = h.core.record_feedback("file_bug", REPORT)
    assert body_of(empty)["message"] == "No problem here; file_bug is for failures."
    assert body_of(real)["message"].startswith("Thank you.")


def test_an_agent_cannot_set_the_empty_category_on_a_real_problem() -> None:
    h = Harness()
    h.core.record_feedback("report_bug", {**REPORT, "category": "empty"})
    assert h.report().category == "other"
    assert h.report().tool_name == "add"


def test_an_unregistered_none_like_tool_name_means_no_tool() -> None:
    h = Harness(tools=["add"])
    h.core.record_feedback(
        "report_bug", {**REPORT, "tool_name": "n/a", "actual": "the sum was wrong"}
    )
    assert h.report().tool_name == ""
    assert h.report().category == "error"


def test_a_registered_tool_named_like_none_keeps_its_name() -> None:
    h = Harness(tools=["na"])
    h.core.record_feedback("report_bug", {**REPORT, "tool_name": "na"})
    assert h.report().tool_name == "na"
    assert h.report().category == "error"


def test_record_feedback_refuses_a_report_without_its_required_fields() -> None:
    h = Harness()
    result = h.core.record_feedback("report_bug", {"summary": "s"})
    assert result["isError"] is True
    assert "Missing required arguments" in result["content"][0]["text"]
    assert h.reports == []
    assert h.exporter.get_finished_spans() == ()


def test_record_feedback_rejects_a_tool_that_is_not_a_feedback_tool() -> None:
    h = Harness()
    with pytest.raises(ValueError, match="not a feedback tool"):
        h.core.record_feedback("add", REPORT)


def test_set_intent_reaches_the_request_span_and_the_helper_spans() -> None:
    h = Harness()
    assert h.core.set_intent("too early") is False
    with h.request() as inbound:
        assert InboundMessage.current() is inbound
        assert h.core.set_intent("sum the invoice lines") is True
        with h.core.tool_span("add", {"a": 1}):
            pass
    for name in ("tools/call call_tool", "execute_tool add"):
        assert h.attrs(name)[semconv.GEN_AI_TOOL_CALL_INTENT] == "sum the invoice lines"


def test_set_intent_is_cut_to_the_content_limit() -> None:
    h = Harness(max_content_chars=10)
    with h.request():
        h.core.set_intent("x" * 25)
        with h.core.tool_span("add", {"a": 1}):
            pass
    for name in ("tools/call call_tool", "execute_tool add"):
        assert h.attrs(name)[semconv.GEN_AI_TOOL_CALL_INTENT] == "x" * 10, name


def test_set_error_marks_the_helper_span_failed() -> None:
    h = Harness()
    with h.core.tool_span("add", {"a": 1}) as run:
        run.set_error("ValueError", "a is not a number")
    span = h.span("execute_tool add")
    assert dict(span.attributes or {})[semconv.ERROR_TYPE] == "ValueError"
    assert span.status.status_code == trace.StatusCode.ERROR
    assert span.status.description == "a is not a number"


def test_the_public_semconv_module_has_every_name() -> None:
    private = {n for n in dir(private_semconv) if n.isupper()}
    assert private <= set(semconv.__all__)
    assert semconv.GEN_AI_TOOL_CALL_INTENT == "gen_ai.tool.call.intent"
    for name in ("TOOL_ERROR", "METHOD_CANCELLED", "PROPOSED_SIGNALS"):
        assert name in semconv.__all__, name
