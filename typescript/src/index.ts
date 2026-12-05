// SPDX-License-Identifier: Apache-2.0
/**
 * Oodle SDK: OpenTelemetry instrumentation for AI systems.
 *
 * The MCP module is `@oodle-ai/sdk/mcp`. Agent observability follows as a
 * sibling module.
 */

export { type LogRecord, type LogSink, setLogSink } from "./core/logging.js";
export * as semconv from "./core/semconv.js";
export { VERSION } from "./version.js";
