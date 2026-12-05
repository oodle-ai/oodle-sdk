// SPDX-License-Identifier: Apache-2.0
/**
 * MCP observability: traces, metrics, agent intent and agent feedback.
 *
 * `instrumentMcpServer(server)` traces one server, `instrumentMcpClient(client)`
 * one client, and `OodleMcpInstrumentation` every server and client of the
 * process. The pure core (`ServerCore`, `ClientCore`) is what the library
 * hooks feed.
 */

export * as semconv from "../core/semconv.js";
export {
  type AttributesProvider,
  type FeedbackConfig,
  type FeedbackHook,
  type HintHook,
  type IntentConfig,
  type McpConfig,
  resolve,
  type Settings,
} from "./config.js";
export {
  ClientCore,
  type CoreOptions,
  InboundMessage,
  type Names,
  OutboundMessage,
  type SendOptions,
  ServerCore,
  ServerRegistry,
  type ServerRegistryInit,
  ToolRun,
} from "./core.js";
export { FeedbackReport, type FeedbackResult, Refusal } from "./feedback.js";
export {
  type InstrumentClientOptions,
  type InstrumentOptions,
  instrumentMcpClient,
  instrumentMcpServer,
  uninstrumentMcp,
} from "./instrument.js";
export {
  INSTRUMENTATION_NAME,
  LOWEST_SDK_V1,
  type McpInstrumentationConfig,
  OodleMcpInstrumentation,
} from "./instrumentation.js";
export {
  HttpInfo,
  type HttpInfoInit,
  type ProviderRequest,
  SessionState,
  TransportInfo,
  type TransportInfoInit,
  type TransportKind,
} from "./message.js";
