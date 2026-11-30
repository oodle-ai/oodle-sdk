# oodle-sdk (Python)

OpenTelemetry instrumentation for MCP servers and clients, with agent
intent and agent feedback. The contract is in [`../spec/`](../spec/).

> **Status: in development.** Not on PyPI yet.

## Use

One server, by hand:

```python
from oodle_sdk.mcp import instrument, FeedbackConfig

mcp = FastMCP("weather")  # mcp 1.x FastMCP, mcp 2.x MCPServer, or fastmcp
instrument(mcp, feedback=FeedbackConfig(team="the weather team"))
```

Every server and client in the process, with `opentelemetry-instrument`:

```
opentelemetry-instrument python server.py
```

The entry point is `oodle_mcp`; `OTEL_PYTHON_DISABLED_INSTRUMENTATIONS=oodle_mcp`
turns it off. In code, `McpInstrumentor().instrument(tracer_provider=...,
meter_provider=..., config=McpConfig(...))` does the same.

A client session: `instrument_client(session, server_url="http://host/mcp")`.
When the session is built through `streamablehttp_client`, the SDK learns the
URL itself.

The SDK runs with `mcp` 1.21.1 and later and `mcp` 2.x, and with standalone
`fastmcp` 2.x and 4.x. Each gives one SERVER span per request and one CLIENT
span per call: the SDK replaces the span middleware of `mcp` 2.x, turns the
client span of its dispatcher into a no-op, and sets `fastmcp` 4's
`telemetry_mode` to `off`.

## Develop

```
cd python
uv sync
uv run pytest
uv run ruff check . && uv run ruff format --check .
uv run mypy && uv run pyright
```

The fixture tests read `../spec/fixtures/*.json`; change a fixture before you
change behaviour. The live tests in `tests/live` need an MCP library and skip
without one: `uv run --with "mcp>=2" pytest tests/live`, or `--with "mcp<2"`,
or `--with "fastmcp>=2,<3"`. `uv run --with "mcp<2" python
benchmarks/overhead.py` measures the latency the SDK adds to one tool call.

## Content capture is on by default

The SDK records tool arguments, tool results, prompt arguments and resource
contents on spans, cut to `max_content_chars` and with credential-like keys
redacted. `McpConfig(capture_content=False)`, `OODLE_MCP_CAPTURE_CONTENT=false`
or `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false` turns it off.
