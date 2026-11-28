# Changelog

All notable changes to this repository are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Each package has its
own version; a line names the package it affects.

## Unreleased

### Added

- spec: the language-neutral MCP contract: `spec/mcp/attributes.md` (every
  attribute with its source, `semconv` or `proposed`, and the domain
  attribute options), `spec/mcp/intent.md`, `spec/mcp/feedback.schema.json`,
  `spec/mcp/propagation.md`, the fixture format and the golden fixtures in
  `spec/fixtures/`.
- spec: the draft upstream proposal `spec/upstream/semconv-proposal.md` for
  `gen_ai.tool.call.intent` and the `gen_ai.feedback.*` group.
- docs: the design record `docs/design/mcp.md`.
- typescript: the pure core of `@oodle-ai/sdk/mcp` (`ServerCore`, `ClientCore`,
  the `toolSpan` helper), the constants module with the proposed names,
  configuration, content redaction and limits, domain attributes, intent,
  feedback and metrics, and the golden-fixture harness that runs every
  fixture in `spec/fixtures`. The package needs Node 22.15 or later.
