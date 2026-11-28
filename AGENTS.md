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
  language, marked proposed. **No `oodle.*` name in the SDK**: vendor
  attributes come from the host application through domain attributes
  (section 9). The validator refuses an `oodle.` key in a fixture. The span
  name `execute_tool report_bug` stays: the bug-report sweep reads it.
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

## Language

Write comments, docs, test names and commit messages in ASD-STE100
Simplified Technical English. Comments give the intent and what breaks
without the rule, not the evidence that found it.
