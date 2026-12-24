# SPDX-License-Identifier: Apache-2.0
"""The golden-fixture harness: ``spec/fixtures/README.md`` as code.

It builds the providers, drives the core with each exchange item, and
matches spans, metrics, log records and hook calls structurally.
"""

from __future__ import annotations

import builtins
import json
import logging
import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from opentelemetry import baggage, propagate, trace
from opentelemetry import context as otel_context
from opentelemetry.baggage.propagation import W3CBaggagePropagator
from opentelemetry.context import Context
from opentelemetry.propagators.composite import CompositePropagator
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import InMemoryMetricReader
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import ReadableSpan, TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from opentelemetry.sdk.trace.sampling import ALWAYS_ON, ParentBased
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator

from oodle_sdk.mcp import (
    ClientCore,
    FeedbackConfig,
    FeedbackReport,
    HttpInfo,
    IntentConfig,
    McpConfig,
    ProviderRequest,
    ServerCore,
    ServerRegistry,
    SessionState,
    TransportInfo,
)

SPEC_DIR = Path(__file__).resolve().parents[2] / "spec"
FIXTURE_DIR = SPEC_DIR / "fixtures"


def fixture_paths() -> list[Path]:
    return sorted(
        p for p in FIXTURE_DIR.glob("*.json") if p.name != "fixture.schema.json"
    )


class MismatchError(AssertionError):
    pass


# --- structural matching -----------------------------------------------------


def match(
    expected: Any, actual: Any, path: str, spans: Mapping[str, ReadableSpan]
) -> None:
    if (
        isinstance(expected, dict)
        and len(expected) == 1
        and next(iter(expected)).startswith("$")
    ):
        _match_special(expected, actual, path, spans)
        return
    if isinstance(expected, dict):
        if not isinstance(actual, Mapping):
            raise MismatchError(f"{path}: expected an object, got {actual!r}")
        for key, value in expected.items():
            if value == {"$absent": True}:
                if key in actual:
                    raise MismatchError(
                        f"{path}.{key}: must be absent, got {actual[key]!r}"
                    )
                continue
            if key not in actual:
                raise MismatchError(f"{path}.{key}: missing (have {sorted(actual)})")
            match(value, actual[key], f"{path}.{key}", spans)
        return
    if isinstance(expected, list):
        if not isinstance(actual, (list, tuple)):
            raise MismatchError(f"{path}: expected a list, got {actual!r}")
        if len(expected) != len(actual):
            raise MismatchError(
                f"{path}: expected {len(expected)} items, got {len(actual)}: {actual!r}"
            )
        for i, (e, a) in enumerate(zip(expected, actual, strict=True)):
            match(e, a, f"{path}[{i}]", spans)
        return
    if isinstance(expected, bool) or isinstance(actual, bool):
        if type(expected) is not type(actual) or expected != actual:
            raise MismatchError(f"{path}: expected {expected!r}, got {actual!r}")
        return
    if expected != actual:
        raise MismatchError(f"{path}: expected {expected!r}, got {actual!r}")


def _match_special(
    expected: dict[str, Any], actual: Any, path: str, spans: Mapping[str, ReadableSpan]
) -> None:
    ((op, arg),) = expected.items()
    if op == "$any":
        return
    if op == "$absent":
        raise MismatchError(f"{path}: must be absent")
    if op == "$regex":
        if not isinstance(actual, str) or not re.search(arg, actual):
            raise MismatchError(f"{path}: {actual!r} does not match /{arg}/")
    elif op == "$startsWith":
        if not isinstance(actual, str) or not actual.startswith(arg):
            raise MismatchError(f"{path}: {actual!r} does not start with {arg!r}")
    elif op == "$contains":
        if not isinstance(actual, str) or arg not in actual:
            raise MismatchError(f"{path}: {actual!r} does not contain {arg!r}")
    elif op == "$json":
        if not isinstance(actual, str):
            raise MismatchError(f"{path}: expected a JSON string, got {actual!r}")
        match(arg, json.loads(actual), f"{path}<json>", spans)
    elif op == "$length":
        if not isinstance(actual, str) or len(actual) != arg:
            raise MismatchError(f"{path}: expected {arg} chars, got {actual!r}")
    elif op == "$traceparentOf":
        span = spans.get(arg)
        if span is None:
            raise MismatchError(f"{path}: no expected span named {arg!r}")
        ctx = span.get_span_context()
        want = f"00-{ctx.trace_id:032x}-{ctx.span_id:016x}-{int(ctx.trace_flags):02x}"
        if actual != want:
            raise MismatchError(f"{path}: expected traceparent {want}, got {actual!r}")
    else:
        raise MismatchError(f"{path}: unknown matcher {op}")


# --- building the core from the fixture -------------------------------------


def _provider_from(spec: Mapping[str, Any]) -> Callable[[ProviderRequest], Any]:
    def provider(request: ProviderRequest) -> Any:
        if "$raise" in spec:
            raise _exception_class(spec["$raise"])("provider failed on purpose")
        if "$return" in spec:
            return spec["$return"]
        out: dict[str, Any] = {}
        for key, value in spec.items():
            if isinstance(value, dict) and "$header" in value:
                out[key] = request.headers.get(value["$header"].lower())
            elif isinstance(value, dict) and "$meta" in value:
                out[key] = request.meta.get(value["$meta"])
            elif isinstance(value, dict) and "$tool_name" in value:
                out[key] = request.tool_name
            else:
                out[key] = value
        return out

    return provider


def _exception_class(name: str) -> type[Exception]:
    cls = getattr(builtins, name, None)
    if isinstance(cls, type) and issubclass(cls, Exception):
        return cls
    return type(name, (Exception,), {})


def _config(
    fixture: Mapping[str, Any], hook: Callable[[FeedbackReport], None]
) -> McpConfig:
    raw = fixture.get("config", {})
    intent_raw = raw.get("intent", True)
    if isinstance(intent_raw, bool):
        intent: IntentConfig | bool = intent_raw
    else:
        intent = IntentConfig(
            property=intent_raw.get("property", "intent"),
            description=intent_raw.get("description", IntentConfig().description),
            exclude_tools=frozenset(intent_raw.get("exclude_tools", ())),
            recover_from_json_args=tuple(intent_raw.get("recover_from_json_args", ())),
        )
    feedback_raw = raw.get("feedback", True)
    if isinstance(feedback_raw, bool):
        feedback = FeedbackConfig(enabled=feedback_raw, on_feedback=hook)
    else:

        def tool(key: str, default: str) -> str | None:
            value = feedback_raw.get(key, True)
            if value is False:
                return None
            return default if value is True else str(value)

        feedback = FeedbackConfig(
            report_bug=tool("report_bug", "report_bug"),
            request_feature=tool("request_feature", "request_feature"),
            bug_hint=feedback_raw.get("bug_hint", True),
            team=feedback_raw.get("team", FeedbackConfig().team),
            empty_report_message=feedback_raw.get("empty_report_message"),
            log_reports=feedback_raw.get("log_reports", True),
            on_feedback=hook,
        )
    provider = raw.get("attributes_provider")
    return McpConfig(
        capture_content=raw.get("capture_content"),
        capture_tool_definitions=raw.get("capture_tool_definitions", True),
        max_content_chars=raw.get("max_content_chars"),
        redact_keys=raw.get("redact_keys", ()),
        keep_keys=raw.get("keep_keys", ()),
        trace_notifications=raw.get("trace_notifications", False),
        augment_instructions=raw.get("augment_instructions", True),
        intent=intent,
        feedback=feedback,
        attributes=raw.get("attributes", {}),
        attributes_provider=_provider_from(provider) if provider is not None else None,
        baggage_attributes=raw.get("baggage_attributes", ()),
        metric_attributes=raw.get("metric_attributes", ()),
    )


def _item_http(fixture: Mapping[str, Any], item: Mapping[str, Any]) -> dict[str, Any]:
    """The HTTP facts of one exchange item: the fixture's, with the item's on top."""
    base = fixture["transport"].get("http")
    if base is None:
        return {}
    over = item.get("http", {})
    headers = {k.lower(): v for k, v in base.get("headers", {}).items()}
    headers.update({k.lower(): v for k, v in over.get("headers", {}).items()})
    return {
        "headers": headers,
        "http_version": base.get("http_version"),
        "url": base.get("url"),
        "peer_address": over.get("peer_address", base.get("peer_address")),
    }


def _transport(
    fixture: Mapping[str, Any], item: Mapping[str, Any], session: SessionState
) -> TransportInfo:
    raw = fixture["transport"]
    http = None
    if raw.get("http") is not None:
        http = HttpInfo(**_item_http(fixture, item))
    # A fixture marks a stateful session with a session id; a live adapter
    # knows the session task from the library (spec/fixtures/README.md).
    return TransportInfo(
        kind=raw["kind"],
        http=http,
        session=session,
        session_task=http is not None and session.session_id is not None,
    )


def _ambient(fixture: Mapping[str, Any]) -> Context:
    raw = fixture.get("ambient")
    if not raw:
        return Context()
    return propagate.extract(dict(raw))


class _LogCapture(logging.Handler):
    def __init__(self) -> None:
        super().__init__(level=logging.DEBUG)
        self.records: list[logging.LogRecord] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.records.append(record)


@dataclass
class Run:
    spans: list[ReadableSpan]
    by_name: dict[str, ReadableSpan]
    # Instrument name -> (attributes, count or value, histogram sum or None).
    metrics: dict[str, list[tuple[dict[str, Any], int | float, float | None]]]
    logs: list[logging.LogRecord]
    hook_calls: list[dict[str, Any]]
    handler_requests: list[Any] = field(default_factory=list)
    handler_context: list[Any] = field(default_factory=list)
    sent_requests: list[Any] = field(default_factory=list)
    replies: list[Any] = field(default_factory=list)
    # Span id -> the request that opened it, for the invariants every
    # request span must satisfy without a line in the fixture.
    request_of: dict[int, Mapping[str, Any]] = field(default_factory=dict)


def run_fixture(fixture: Mapping[str, Any]) -> Run:
    exporter = InMemorySpanExporter()
    tracer_provider = TracerProvider(sampler=ParentBased(ALWAYS_ON))
    tracer_provider.add_span_processor(SimpleSpanProcessor(exporter))
    reader = InMemoryMetricReader()
    # The resource names the process, as a deployed SDK's resource
    # should, so the fixture points carry no service.instance.id.
    meter_provider = MeterProvider(
        metric_readers=[reader],
        resource=Resource.create({"service.instance.id": "fixture"}),
    )
    previous_propagator = propagate.get_global_textmap()
    propagate.set_global_textmap(
        CompositePropagator([TraceContextTextMapPropagator(), W3CBaggagePropagator()])
    )
    try:
        return _run(fixture, exporter, tracer_provider, reader, meter_provider)
    finally:
        propagate.set_global_textmap(previous_propagator)


def _run(
    fixture: Mapping[str, Any],
    exporter: InMemorySpanExporter,
    tracer_provider: TracerProvider,
    reader: InMemoryMetricReader,
    meter_provider: MeterProvider,
) -> Run:

    capture = _LogCapture()
    sdk_logger = logging.getLogger("oodle_sdk.mcp")
    sdk_logger.addHandler(capture)
    sdk_logger.setLevel(logging.DEBUG)
    hook_calls: list[dict[str, Any]] = []

    def hook(report: FeedbackReport) -> None:
        hook_calls.append(report.fields())

    config = _config(fixture, hook)
    server_raw = fixture.get("server", {})
    registry = ServerRegistry(
        tools=[t["name"] for t in server_raw.get("tools", [])],
        prompts=[p["name"] for p in server_raw.get("prompts", [])],
        instructions=server_raw.get("instructions"),
    )
    session = SessionState(
        session_id=(fixture["transport"].get("http") or {}).get("session_id")
    )
    run = Run(
        spans=[], by_name={}, metrics={}, logs=capture.records, hook_calls=hook_calls
    )

    token = otel_context.attach(_ambient(fixture))
    try:
        if fixture["side"] == "server":
            core = ServerCore(
                config,
                registry,
                tracer_provider=tracer_provider,
                meter_provider=meter_provider,
            )
            for item in fixture["exchange"]:
                transport = _transport(fixture, item, session)
                inbound = core.receive(item["request"], transport)
                run.request_of[inbound.span.get_span_context().span_id] = item[
                    "request"
                ]
                with inbound:
                    run.handler_requests.append(inbound.dispatch)
                    if inbound.dispatch is not None:
                        current = trace.get_current_span()
                        trace_id = current.get_span_context().trace_id
                        run.handler_context.append(
                            {
                                "baggage": dict(baggage.get_all()),
                                "current_span": getattr(current, "name", None),
                                "trace_id": f"{trace_id:032x}",
                            }
                        )
                    else:
                        run.handler_context.append(None)
                    run.replies.append(inbound.complete(item.get("reply")))
        else:
            client = ClientCore(
                config, tracer_provider=tracer_provider, meter_provider=meter_provider
            )
            for item in fixture["exchange"]:
                transport = _transport(fixture, item, session)
                outbound = client.send(item["request"], transport)
                run.request_of[outbound.span.get_span_context().span_id] = item[
                    "request"
                ]
                with outbound:
                    run.sent_requests.append(outbound.wire)
                    reply = item.get("reply")
                    if isinstance(reply, dict) and "http_status" in reply:
                        outbound.fail_http(int(reply["http_status"]))
                        run.replies.append(None)
                    elif isinstance(reply, dict) and "transport_error" in reply:
                        err = reply["transport_error"]
                        outbound.fail(
                            _exception_class(err["type"])(err.get("message", ""))
                        )
                        run.replies.append(None)
                    else:
                        run.replies.append(outbound.complete(reply))
    finally:
        otel_context.detach(token)
        sdk_logger.removeHandler(capture)

    run.spans = sorted(exporter.get_finished_spans(), key=lambda s: s.start_time or 0)
    run.by_name = {s.name: s for s in run.spans}
    run.metrics = _collect_metrics(reader)
    return run


def _collect_metrics(
    reader: InMemoryMetricReader,
) -> dict[str, list[tuple[dict[str, Any], int | float, float | None]]]:
    out: dict[str, list[tuple[dict[str, Any], int | float, float | None]]] = {}
    data = reader.get_metrics_data()
    if data is None:
        return out
    for resource_metrics in data.resource_metrics:
        for scope_metrics in resource_metrics.scope_metrics:
            for metric in scope_metrics.metrics:
                for point in metric.data.data_points:
                    value = getattr(point, "count", None)
                    total: float | None = getattr(point, "sum", None)
                    if value is None:
                        value = point.value
                    out.setdefault(metric.name, []).append(
                        (dict(point.attributes or {}), value, total)
                    )
    return out


# --- checking the expectations ---------------------------------------------------


def check(fixture: Mapping[str, Any], run: Run) -> None:
    expect = fixture["expect"]
    spans = run.by_name
    for key in ("handler_requests", "sent_requests", "replies", "handler_context"):
        if key in expect:
            match(expect[key], getattr(run, key), key, spans)
    _check_spans(fixture, expect["spans"], run)
    _check_invariants(fixture, run)
    _check_metrics(expect["metrics"], run.metrics)
    _check_absent_metrics(expect.get("absent_metrics", []), run.metrics)
    if "log" in expect:
        _check_logs(expect["log"], run.logs)
    if "feedback_hook" in expect:
        match(expect["feedback_hook"], run.hook_calls, "feedback_hook", spans)


@dataclass
class ContextIds:
    """The span ids of the three contexts a fixture can name."""

    ambient: int | None
    meta: set[int]
    http: set[int]

    def accepts(self, kind: str, span_id: int) -> bool:
        if kind == "ambient":
            return span_id == self.ambient
        if kind == "meta":
            return span_id in self.meta
        return span_id in self.http


def _traceparent_span_id(value: Any) -> int | None:
    if not isinstance(value, str):
        return None
    parts = value.split("-")
    if len(parts) == 4 and len(parts[2]) == 16 and parts[2] != "0" * 16:
        return int(parts[2], 16)
    return None


def _context_ids(fixture: Mapping[str, Any]) -> ContextIds:
    ids = ContextIds(
        ambient=_traceparent_span_id(fixture.get("ambient", {}).get("traceparent")),
        meta=set(),
        http=set(),
    )
    for item in fixture["exchange"]:
        meta = _traceparent_span_id(
            item["request"].get("params", {}).get("_meta", {}).get("traceparent")
        )
        if meta is not None:
            ids.meta.add(meta)
        http = _traceparent_span_id(
            _item_http(fixture, item).get("headers", {}).get("traceparent")
        )
        if http is not None:
            ids.http.add(http)
    return ids


def _check_invariants(fixture: Mapping[str, Any], run: Run) -> None:
    """What every request span records, so fixtures do not repeat it."""
    transport = "tcp" if fixture["transport"]["kind"] == "streamable_http" else "pipe"
    for span in run.spans:
        if span.kind.name not in ("SERVER", "CLIENT"):
            continue
        request = run.request_of.get(span.context.span_id)
        if request is None:
            raise MismatchError(f"span {span.name!r} belongs to no request")
        attributes = dict(span.attributes or {})
        want: dict[str, Any] = {
            "mcp.method.name": request["method"],
            "network.transport": transport,
        }
        if request.get("id") is not None:
            want["jsonrpc.request.id"] = str(request["id"])
        elif "jsonrpc.request.id" in attributes:
            raise MismatchError(
                f"span {span.name!r}: jsonrpc.request.id on a request without an id"
            )
        for key, value in want.items():
            if attributes.get(key) != value:
                raise MismatchError(
                    f"span {span.name!r}: invariant {key} expected {value!r}, "
                    f"got {attributes.get(key)!r}"
                )


def _check_spans(
    fixture: Mapping[str, Any], expected: list[dict[str, Any]], run: Run
) -> None:
    if len(expected) != len(run.spans):
        raise MismatchError(
            f"spans: expected {len(expected)}, got {len(run.spans)}: "
            f"{[s.name for s in run.spans]}"
        )
    ids = _context_ids(fixture)
    for i, (want, span) in enumerate(zip(expected, run.spans, strict=True)):
        path = f"spans[{i}]"
        if span.name != want["name"]:
            raise MismatchError(
                f"{path}.name: expected {want['name']!r}, got {span.name!r}"
            )
        if span.kind.name != want["kind"]:
            raise MismatchError(
                f"{path}.kind: expected {want['kind']}, got {span.kind.name}"
            )
        if span.status.status_code.name != want["status"]["code"]:
            raise MismatchError(
                f"{path}.status: expected {want['status']['code']}, "
                f"got {span.status.status_code.name} ({span.status.description!r})"
            )
        if "description" in want["status"]:
            match(
                want["status"]["description"],
                span.status.description or "",
                f"{path}.status.description",
                run.by_name,
            )
        if "parent" in want:
            _check_parent(want["parent"], span, run, ids, path)
        if "trace_id" in want:
            match(
                want["trace_id"],
                f"{span.context.trace_id:032x}",
                f"{path}.trace_id",
                run.by_name,
            )
        if "links" in want:
            got = [link.context.span_id for link in span.links]
            if len(got) != len(want["links"]):
                raise MismatchError(
                    f"{path}.links: expected {want['links']}, got {len(got)} links"
                )
            for kind, span_id in zip(want["links"], got, strict=True):
                if not ids.accepts(kind, span_id):
                    raise MismatchError(
                        f"{path}.links: expected the {kind} span, got {span_id:016x}"
                    )
        attributes = dict(span.attributes or {})
        match(want["attributes"], attributes, f"{path}.attributes", run.by_name)
        for key in want.get("absent_attributes", []):
            if key in attributes:
                raise MismatchError(
                    f"{path}.attributes.{key}: must be absent, got {attributes[key]!r}"
                )
        if "events" in want:
            events = [
                {"name": e.name, "attributes": dict(e.attributes or {})}
                for e in span.events
            ]
            match(want["events"], events, f"{path}.events", run.by_name)


def _check_parent(
    want: Any,
    span: ReadableSpan,
    run: Run,
    ids: ContextIds,
    path: str,
) -> None:
    parent = span.parent
    if want == "none":
        if parent is not None:
            raise MismatchError(
                f"{path}.parent: expected none, got {parent.span_id:016x}"
            )
    elif isinstance(want, str):
        if parent is None or not ids.accepts(want, parent.span_id):
            raise MismatchError(
                f"{path}.parent: expected the {want} span, got {parent}"
            )
    else:
        # Two spans can share a name; the parent is any one of them.
        candidates = {s.context.span_id for s in run.spans if s.name == want["span"]}
        if parent is None or parent.span_id not in candidates:
            raise MismatchError(
                f"{path}.parent: expected span {want['span']!r}, got {parent}"
            )


def _check_metrics(
    expected: list[dict[str, Any]],
    actual: Mapping[str, list[tuple[dict[str, Any], int | float, float | None]]],
) -> None:
    named = {e["name"] for e in expected}
    for name in named:
        points = actual.get(name, [])
        wanted = [e for e in expected if e["name"] == name]
        if len(points) != len(wanted):
            raise MismatchError(
                f"metrics.{name}: expected {len(wanted)} points, "
                f"got {len(points)}: {points}"
            )
    for i, want in enumerate(expected):
        points = actual.get(want["name"], [])
        value_key = "count" if "count" in want else "value"
        hit = [
            p
            for p in points
            if p[0] == want["attributes"]
            and p[1] == want[value_key]
            and ("sum" not in want or p[2] == want["sum"])
        ]
        if not hit:
            wanted_sum = f" and sum {want['sum']}" if "sum" in want else ""
            raise MismatchError(
                f"metrics[{i}] {want['name']}: no point with attributes "
                f"{want['attributes']} and {value_key} {want[value_key]}"
                f"{wanted_sum}; have {points}"
            )


def _check_absent_metrics(
    names: list[str],
    actual: Mapping[str, list[tuple[dict[str, Any], int | float, float | None]]],
) -> None:
    for name in names:
        points = actual.get(name, [])
        if points:
            raise MismatchError(
                f"absent_metrics.{name}: expected no point, got {points}"
            )


def _check_logs(
    expected: list[dict[str, Any]], records: list[logging.LogRecord]
) -> None:
    if len(expected) != len(records):
        raise MismatchError(
            f"log: expected {len(expected)} records, got {len(records)}: "
            f"{[(r.name, r.levelname, r.getMessage()[:80]) for r in records]}"
        )
    for i, (want, record) in enumerate(zip(expected, records, strict=True)):
        if record.name != want["logger"]:
            raise MismatchError(
                f"log[{i}]: expected logger {want['logger']}, got {record.name}"
            )
        if "level" in want and record.levelname != want["level"]:
            raise MismatchError(
                f"log[{i}]: expected level {want['level']}, got {record.levelname}"
            )
        text = record.getMessage()
        for needle in want["contains"]:
            if needle not in text:
                raise MismatchError(f"log[{i}]: {needle!r} not in {text!r}")
