# Oodle SDK

Open-source OpenTelemetry instrumentation from [Oodle](https://oodle.ai).

The first module is MCP observability: traces and metrics for MCP servers and
clients, in TypeScript (`@oodle-ai/sdk/mcp`) and Python (`oodle_sdk.mcp`). It
sends data through the OpenTelemetry API, so any OTLP backend can receive it.
A module for agent observability will follow.

Status: in development. No package is published yet.

## License

Apache License 2.0. See [LICENSE](LICENSE).
