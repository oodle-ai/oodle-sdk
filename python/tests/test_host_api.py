# SPDX-License-Identifier: Apache-2.0
"""The surface a host uses when it runs tools behind a wrapper of its own.

``record_feedback`` records a report the host's code received, ``set_intent``
records an intent found inside nested arguments, ``ToolRun.set_error`` marks
a helper span failed, and ``oodle_sdk.semconv`` names every attribute.
"""

from __future__ import annotations

import json
from typing import Any

import pytest
from opentelemetry import trace
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.trace import ReadableSpan, TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from oodle_sdk import semconv
from oodle_sdk._core import semconv as private_semconv
from oodle_sdk.mcp import FeedbackConfig, FeedbackReport, McpConfig, ServerCore
from oodle_sdk.mcp.core import InboundMessage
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


class Harness:
    def __init__(self, **options: Any) -> None:
        self.exporter = InMemorySpanExporter()
        provider = TracerProvider()
        provider.add_span_processor(SimpleSpanProcessor(self.exporter))
        self.reader = InMemoryMetricReader()
        self.reports: list[FeedbackReport] = []
        config = McpConfig(
            feedback=FeedbackConfig(on_feedback=self.reports.append), **options
        )
        self.core = ServerCore(
            config,
            None,
            tracer_provider=provider,
            meter_provider=MeterProvider(metric_readers=[self.reader]),
        )

    def span(self, name: str) -> ReadableSpan:
        return next(s for s in self.exporter.get_finished_spans() if s.name == name)

    def counter_points(self) -> list[dict[str, Any]]:
        data = self.reader.get_metrics_data()
        out: list[dict[str, Any]] = []
        for rm in data.resource_metrics:
            for sm in rm.scope_metrics:
                for metric in sm.metrics:
                    if metric.name == semconv.METRIC_GEN_AI_FEEDBACK_REPORTS:
                        out.extend(dict(p.attributes) for p in metric.data.data_points)
        return out


def test_record_feedback_inside_a_request_takes_the_request_facts() -> None:
    h = Harness(
        attributes={"example.region": "eu"}, metric_attributes=["example.region"]
    )
    inbound = h.core.receive(REQUEST, TransportInfo(kind="stdio"))
    try:
        result = h.core.record_feedback("report_bug", REPORT)
    finally:
        inbound.complete({"jsonrpc": "2.0", "id": 7, "result": {"content": []}})

    body = json.loads(result["content"][0]["text"])
    assert set(body) == {"report_id", "message"}
    report = h.reports[0]
    assert report.id == body["report_id"]
    assert report.client == "agent"
    assert report.trace_id == format(
        h.span("tools/call call_tool").context.trace_id, "032x"
    )
    assert report.attributes == {"example.region": "eu"}
    helper = h.span("execute_tool report_bug")
    attrs = dict(helper.attributes or {})
    assert attrs[semconv.GEN_AI_FEEDBACK_TOOL_NAME] == "add"
    assert attrs[semconv.MCP_CLIENT_NAME] == "agent"
    assert json.loads(str(attrs[semconv.GEN_AI_TOOL_CALL_RESULT])) == result
    assert helper.parent is not None
    assert helper.parent.span_id == h.span("tools/call call_tool").context.span_id
    assert h.counter_points() == [
        {
            semconv.GEN_AI_FEEDBACK_TYPE: "bug",
            semconv.GEN_AI_FEEDBACK_CATEGORY: "error",
            semconv.GEN_AI_FEEDBACK_SEVERITY: "workaround",
            semconv.GEN_AI_FEEDBACK_TOOL_NAME: "add",
            "example.region": "eu",
        }
    ]


def test_record_feedback_outside_a_request_names_the_client_it_is_given() -> None:
    h = Harness()
    result = h.core.record_feedback(
        "request_feature",
        {
            "summary": "a host filter",
            "goal": "list pods of one host",
            "proposal": "add a host argument",
        },
        client="batch",
    )

    assert "isError" not in result
    report = h.reports[0]
    assert report.type == "feature_request"
    assert report.client == "batch"
    assert report.trace_id == ""
    helper = h.span("execute_tool request_feature")
    assert helper.parent is None


def test_record_feedback_outside_a_request_runs_the_provider() -> None:
    seen: list[str | None] = []

    def provider(request: Any) -> dict[str, str]:
        seen.append(request.tool_name)
        return {"example.tenant": "acme"}

    h = Harness(attributes_provider=provider, metric_attributes=["example.tenant"])
    h.core.record_feedback("report_bug", REPORT, client="batch")

    assert seen == ["report_bug"]
    assert h.reports[0].attributes == {"example.tenant": "acme"}
    assert h.counter_points()[0]["example.tenant"] == "acme"


def test_an_empty_bug_report_is_accepted_not_refused() -> None:
    h = Harness()
    result = h.core.record_feedback(
        "report_bug", {"tool_name": "none", "summary": "nothing", "goal": "g"}
    )
    assert "isError" not in result
    assert h.reports[0].category == "empty"
    assert h.reports[0].tool_name == ""
    assert h.reports[0].actual == ""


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
    inbound = h.core.receive(REQUEST, TransportInfo(kind="stdio"))
    try:
        assert InboundMessage.current() is inbound
        assert h.core.set_intent("sum the invoice lines") is True
        with h.core.tool_span("add", {"a": 1}):
            pass
    finally:
        inbound.complete({"jsonrpc": "2.0", "id": 7, "result": {"content": []}})

    for name in ("tools/call call_tool", "execute_tool add"):
        attrs = dict(h.span(name).attributes or {})
        assert attrs[semconv.GEN_AI_TOOL_CALL_INTENT] == "sum the invoice lines", name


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
    assert "TOOL_ERROR" in semconv.__all__
