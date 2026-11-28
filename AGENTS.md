# Oodle SDK

Open-source observability SDK for AI systems. MCP is the first module;
agent observability comes later as a sibling module in the same packages.

> **Living documentation:** when you finish a task, update the nearest
> `AGENTS.md` with what a future session needs. Keep entries short and
> delete stale ones. Every `AGENTS.md` has a `CLAUDE.md` symlink beside it.

## Where the truth is

- `docs/design/mcp.md` is the design record. A change to a decision needs
  a reason in the PR and an edit there.
- `spec/` is the contract both languages implement. Change a fixture
  before you change code. `uv run spec/tools/validate_fixtures.py` checks
  the fixtures, the attribute list and the rule ids against each other.
- Names: an existing semantic-convention name when one fits, else a name
  proposed upstream in the `gen_ai` namespace, listed in
  `spec/mcp/attributes.md` section 11 and kept in ONE constants module per
  language, marked proposed. **No vendor-prefixed name in the SDK**: vendor
  attributes come from the host application through domain attributes
  (section 9). The validator refuses a vendor-prefixed key in a fixture. The
  span name `execute_tool report_bug` stays: readers query it by name.
- `spec/upstream/semconv-proposal.md` is a draft. Do not file it; a
  maintainer does, or approves it first.

## Rules that are easy to break

- Runtime dependencies are the OpenTelemetry API and the instrumentation
  base only. The MCP libraries are optional peers. Never create a tracer
  or meter provider in library code.
- Content capture is **on by default**. Any new captured value goes
  through the redaction and limit rules first.
- Metrics attributes use the cardinality guard (`_OTHER`); span
  attributes keep the real value. Do not swap these.
- Fixtures run through the pure message-processing core, not through a
  live MCP library, so they stay deterministic across library versions.
  Library-specific behaviour (how a library answers an unknown tool) is a
  matrix test, not a fixture.

## Python package (`python/`)

- `uv sync` then `uv run pytest`, `uv run ruff check . && uv run ruff format
  --check .`, `uv run mypy`, `uv run pyright`. All four must be clean.
- `tests/harness.py` is `spec/fixtures/README.md` as code. A fixture
  failure means the core or the fixture is wrong, never the harness first.
- The core (`oodle_sdk/mcp/core.py`) never imports an MCP library. Library
  hooks live beside it and only build `TransportInfo` and call
  `receive`/`send`.
- JSON values are `Any`; read them through `oodle_sdk/_core/jsonvalue.py`
  (`as_object`, `as_list`, `as_str`) so pyright strict stays clean. mypy's
  redundant-cast warning is off for that reason.
- `python/LICENSE` and `python/NOTICE` are copies of the root files, because
  the wheel must carry them. Change the root files and copy.

## Public repository

This repository is public. Nothing in it names an internal service, host,
region, deployment, dashboard, ticket, automation or tool of the company:
not in code, docs, fixtures, comments, commit messages, PR text or review
replies. Write every rule as a general one ("a host that runs tools behind a
wrapper tool"), never as the case of one internal host. The company name,
`oodle.ai`, `docs.oodle.ai`, the package names and public standards and
projects are fine. `spec/tools/check_public.py` fails CI on the terms it
knows; check commit messages and PR text by hand before each push.

## Language

Write comments, docs, test names and commit messages in ASD-STE100
Simplified Technical English. Comments give the intent and what breaks
without the rule, not the evidence that found it.
