# oodle-sdk (Python)

OpenTelemetry instrumentation for MCP servers and clients, with agent
intent and agent feedback. The contract is in [`../spec/`](../spec/).

> **Status: in development.** Not on PyPI yet. The pure core and the
> golden-fixture tests are here; the library hooks for `mcp` and `fastmcp`
> come next.

## Develop

```
cd python
uv sync
uv run pytest
uv run ruff check . && uv run ruff format --check .
uv run mypy && uv run pyright
```

The fixture tests read `../spec/fixtures/*.json`; change a fixture before you
change behaviour.

## Content capture is on by default

The SDK records tool arguments, tool results, prompt arguments and resource
contents on spans, cut to `max_content_chars` and with credential-like keys
redacted. `McpConfig(capture_content=False)`, `OODLE_MCP_CAPTURE_CONTENT=false`
or `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false` turns it off.
