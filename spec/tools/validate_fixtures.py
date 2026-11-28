#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# dependencies = ["jsonschema>=4.23"]
# ///
# SPDX-License-Identifier: Apache-2.0
"""Check the spec files against each other.

The fixtures, the attribute list and the propagation rules are three
views of one contract. A fixture that names an attribute the list does
not have, or a rule id that does not exist, is a contract that no
implementation can satisfy. This script fails on each such mismatch, so
CI finds it before a language package does.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

from jsonschema import Draft202012Validator

SPEC = Path(__file__).resolve().parent.parent
FIXTURES = SPEC / "fixtures"
ATTRIBUTES = SPEC / "mcp" / "attributes.md"
PROPAGATION = SPEC / "mcp" / "propagation.md"
FEEDBACK_SCHEMA = SPEC / "mcp" / "feedback.schema.json"

MATCHERS = {
    "$any",
    "$absent",
    "$regex",
    "$startsWith",
    "$contains",
    "$json",
    "$length",
    "$traceparentOf",
}

# Attribute keys that appear in fixtures but are not span or metric
# attributes. Nothing is exempt today; keep the set so a future exemption
# has one place.
EXEMPT_KEYS: set[str] = set()

# Vendor prefixes that the SDK must never record. A domain attribute with
# such a prefix belongs to the host application and is not part of the
# contract, so a fixture must not expect it either.
FORBIDDEN_PREFIXES = ("oodle.",)

# Prefixes under which every name must be in the proposed-names table of
# attributes.md, so that the constants modules of both languages stay the
# single list of what the SDK proposes upstream.
PROPOSED_PREFIXES = ("gen_ai.feedback", "gen_ai.tool.call.intent", "mcp.resource.contents")


def fail(errors: list[str]) -> None:
    for error in errors:
        print(f"error: {error}", file=sys.stderr)
    print(f"{len(errors)} error(s)", file=sys.stderr)
    sys.exit(1)


def documented_attributes() -> set[str]:
    """Every `dotted.name` in backticks in attributes.md."""
    text = ATTRIBUTES.read_text(encoding="utf-8")
    return set(re.findall(r"`([a-z_]+(?:\.[a-z_]+)+)`", text))


def proposed_names() -> set[str]:
    """The names in the `## 11. Proposed names` table of attributes.md."""
    text = ATTRIBUTES.read_text(encoding="utf-8")
    section = text.split("## 11. Proposed names", 1)[-1].split("### Names that moved", 1)[0]
    return set(re.findall(r"^\| `([a-z_.]+)` \|", section, flags=re.MULTILINE))


def documented_moved_names() -> set[str]:
    """Vendor names that attributes.md lists only as groot's old names."""
    text = ATTRIBUTES.read_text(encoding="utf-8")
    section = text.split("### Names that moved", 1)[-1]
    return set(re.findall(r"`([a-z_]+(?:\.[a-z_]+)+)`", section))


def rule_ids() -> set[str]:
    text = PROPAGATION.read_text(encoding="utf-8")
    return set(re.findall(r"^## (P[1-9])\.", text, flags=re.MULTILINE))


def fixtures_named_in_propagation() -> set[str]:
    text = PROPAGATION.read_text(encoding="utf-8")
    table = text.split("## Fixture coverage", 1)[-1]
    return set(re.findall(r"`([a-z0-9_]+)`", table))


def walk_matchers(value, path: str, errors: list[str]) -> None:
    """Refuse an unknown `$` matcher: a typo there matches nothing."""
    if isinstance(value, dict):
        dollar = [k for k in value if k.startswith("$")]
        if dollar:
            if len(value) != 1:
                errors.append(f"{path}: a matcher object has exactly one key, got {sorted(value)}")
            elif dollar[0] not in MATCHERS:
                errors.append(f"{path}: unknown matcher {dollar[0]}")
            return
        for key, child in value.items():
            walk_matchers(child, f"{path}.{key}", errors)
    elif isinstance(value, list):
        for i, child in enumerate(value):
            walk_matchers(child, f"{path}[{i}]", errors)


def attribute_keys(fixture: dict) -> set[str]:
    keys: set[str] = set()
    for span in fixture["expect"]["spans"]:
        keys.update(span.get("attributes", {}))
        keys.update(span.get("absent_attributes", []))
        for event in span.get("events", []):
            keys.update(event.get("attributes", {}))
    for metric in fixture["expect"]["metrics"]:
        keys.update(metric["attributes"])
    return keys


def signal_names(fixture: dict) -> set[str]:
    """Metric and span event names: these are part of the contract too."""
    names = {metric["name"] for metric in fixture["expect"]["metrics"]}
    for span in fixture["expect"]["spans"]:
        names.update(event["name"] for event in span.get("events", []))
    return names


def check_names(keys: set[str], proposed: set[str], errors: list[str], name: str) -> None:
    for key in sorted(keys):
        if key.startswith(FORBIDDEN_PREFIXES):
            errors.append(f"{name}: {key!r} has a vendor prefix; the SDK records no such name")
        if key.startswith(PROPOSED_PREFIXES) and key not in proposed:
            errors.append(f"{name}: {key!r} is not in the proposed-names table of spec/mcp/attributes.md")


def check_alignment(fixture: dict, errors: list[str], name: str) -> None:
    """Index-aligned arrays must have one entry per exchange item."""
    n = len(fixture["exchange"])
    for field in ("handler_requests", "sent_requests", "replies", "handler_context"):
        values = fixture["expect"].get(field)
        if values is not None and len(values) != n:
            errors.append(f"{name}: expect.{field} has {len(values)} entries, exchange has {n}")
    side = fixture["side"]
    if side == "client" and "handler_requests" in fixture["expect"]:
        errors.append(f"{name}: a client fixture has no handler_requests")
    if side == "server" and "sent_requests" in fixture["expect"]:
        errors.append(f"{name}: a server fixture has no sent_requests")


def check_span_references(fixture: dict, errors: list[str], name: str) -> None:
    """A parent or traceparentOf reference must name an expected span."""
    names = {span["name"] for span in fixture["expect"]["spans"]}
    for i, span in enumerate(fixture["expect"]["spans"]):
        parent = span.get("parent")
        if isinstance(parent, dict) and parent["span"] not in names:
            errors.append(f"{name}: spans[{i}].parent names unknown span {parent['span']!r}")
        if parent == "meta":
            metas = [
                item["request"].get("params", {}).get("_meta", {}).get("traceparent")
                for item in fixture["exchange"]
            ]
            if not any(metas):
                errors.append(f"{name}: spans[{i}] has parent meta but no request carries _meta.traceparent")
        if parent == "ambient" or "ambient" in span.get("links", []):
            if "traceparent" not in fixture.get("ambient", {}):
                errors.append(f"{name}: spans[{i}] refers to the ambient context but the fixture has none")

    def find_refs(value):
        if isinstance(value, dict):
            if "$traceparentOf" in value:
                yield value["$traceparentOf"]
            for child in value.values():
                yield from find_refs(child)
        elif isinstance(value, list):
            for child in value:
                yield from find_refs(child)

    for ref in find_refs(fixture["expect"]):
        if ref not in names:
            errors.append(f"{name}: $traceparentOf names unknown span {ref!r}")


def main() -> None:
    errors: list[str] = []
    schema = json.loads((FIXTURES / "fixture.schema.json").read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(schema)
    validator = Draft202012Validator(schema)

    feedback = json.loads(FEEDBACK_SCHEMA.read_text(encoding="utf-8"))
    Draft202012Validator.check_schema(feedback)

    known_attributes = documented_attributes() | EXEMPT_KEYS
    proposed = proposed_names()
    if not proposed:
        errors.append("attributes.md has no proposed-names table")
    moved = documented_moved_names()
    for key in sorted(known_attributes):
        if key.startswith(FORBIDDEN_PREFIXES) and key not in moved:
            errors.append(f"attributes.md documents {key!r}, a vendor name, outside the migration table")
    known_rules = rule_ids()
    named = fixtures_named_in_propagation()

    files = sorted(p for p in FIXTURES.glob("*.json") if p.name != "fixture.schema.json")
    if not files:
        errors.append("no fixtures found")
    seen_names: set[str] = set()
    for path in files:
        name = path.stem
        try:
            fixture = json.loads(path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            errors.append(f"{path.name}: invalid JSON: {exc}")
            continue
        for problem in sorted(validator.iter_errors(fixture), key=lambda e: list(e.path)):
            where = "/".join(str(p) for p in problem.path) or "<root>"
            errors.append(f"{path.name}: {where}: {problem.message}")
            continue
        if fixture.get("name") != name:
            errors.append(f"{path.name}: name {fixture.get('name')!r} differs from the file name")
        if name in seen_names:
            errors.append(f"{path.name}: duplicate fixture name")
        seen_names.add(name)
        if "expect" not in fixture or "exchange" not in fixture:
            continue
        walk_matchers(fixture["expect"], f"{path.name}:expect", errors)
        keys = attribute_keys(fixture)
        for key in sorted(keys - known_attributes):
            errors.append(f"{path.name}: attribute {key!r} is not documented in spec/mcp/attributes.md")
        check_names(keys | signal_names(fixture), proposed, errors, path.name)
        for rule in fixture.get("rules", []):
            if rule not in known_rules:
                errors.append(f"{path.name}: rule {rule} is not in spec/mcp/propagation.md")
        check_alignment(fixture, errors, path.name)
        check_span_references(fixture, errors, path.name)

    for name in sorted(named - seen_names):
        errors.append(f"propagation.md names fixture {name!r}, which does not exist")

    if errors:
        fail(errors)
    print(
        f"ok: {len(files)} fixtures, {len(known_attributes)} documented attributes, "
        f"{len(proposed)} proposed names, rules {', '.join(sorted(known_rules))}"
    )


if __name__ == "__main__":
    main()
