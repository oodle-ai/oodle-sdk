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
- python: the pure core of `oodle_sdk.mcp` (`ServerCore`, `ClientCore`, the
  `execute_tool` helper span), the constants module with the proposed names,
  configuration, content redaction and limits, domain attributes, intent,
  feedback and metrics, and the golden-fixture harness that runs every
  fixture in `spec/fixtures`.
- python: the library hooks: `instrument(server)`, `instrument_client(session)`
  and `McpInstrumentor` (entry point `oodle_mcp`) for `mcp` 1.21.1 and later,
  `mcp` 2.x, and standalone `fastmcp` 2.x and 4.x, with one SERVER span per
  request and one CLIENT span per call; the session duration metrics; live
  tests against each library generation, a stateful streamable HTTP session
  driven over the library's ASGI app (rule P3), and the `oodle_mcp` entry
  point under `opentelemetry-instrument`.
