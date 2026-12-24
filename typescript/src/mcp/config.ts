// SPDX-License-Identifier: Apache-2.0
/**
 * Options of the MCP module and their resolution against the environment.
 *
 * Code options win over environment variables, which win over defaults.
 * The names and defaults are the contract in `spec/mcp`.
 */

import type { Attributes } from "@opentelemetry/api";
import { DEFAULT_MAX_CONTENT_CHARS } from "../core/content.js";
import type { FeedbackReport } from "./feedback.js";
import type { ProviderRequest } from "./message.js";

export const ENV_INTENT = "OODLE_MCP_INTENT";
export const ENV_FEEDBACK = "OODLE_MCP_FEEDBACK";
export const ENV_CAPTURE_CONTENT = "OODLE_MCP_CAPTURE_CONTENT";
export const ENV_CAPTURE_TOOL_DEFINITIONS = "OODLE_MCP_CAPTURE_TOOL_DEFINITIONS";
export const ENV_OTEL_CAPTURE_CONTENT =
  "OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT";
export const ENV_MAX_CONTENT_CHARS = "OODLE_MCP_MAX_CONTENT_CHARS";

export const DEFAULT_INTENT_DESCRIPTION =
  "Why you call this: the user's goal. Example: 'find why checkout errors rose'.";
export const DEFAULT_TEAM = "the maintainers of this server";
export const REPORT_BUG = "report_bug";
export const REQUEST_FEATURE = "request_feature";

const FALSE = new Set(["false", "0", "no", "off"]);
const TRUE = new Set(["true", "1", "yes", "on"]);

function environment(): Record<string, string | undefined> {
  const proc = (globalThis as { process?: { env?: Record<string, string | undefined> } })
    .process;
  return proc?.env ?? {};
}

/** Read a boolean environment variable; undefined when unset or unreadable. */
export function envFlag(name: string): boolean | undefined {
  const raw = environment()[name];
  if (raw === undefined) {
    return undefined;
  }
  const value = raw.trim().toLowerCase();
  if (FALSE.has(value)) {
    return false;
  }
  if (TRUE.has(value)) {
    return true;
  }
  return undefined;
}

/** The optional intent argument on each tool (`spec/mcp/intent.md`). */
export interface IntentConfig {
  enabled?: boolean;
  property?: string;
  description?: string;
  excludeTools?: Iterable<string>;
  recoverFromJsonArgs?: Iterable<string>;
}

export interface IntentSettings {
  enabled: boolean;
  property: string;
  description: string;
  excludeTools: ReadonlySet<string>;
  recoverFromJsonArgs: readonly string[];
}

/** Synchronous: the attributes go on the span before the handler runs. */
export type AttributesProvider = (request: ProviderRequest) => Record<string, unknown>;
export type FeedbackHook = (report: FeedbackReport) => void;
export type HintHook = (result: Record<string, unknown>) => boolean;

/**
 * The report_bug and request_feature tools (`spec/mcp/feedback.schema.json`).
 *
 * `reportBug` and `requestFeature` hold the tool names; `null` turns one
 * tool off. `team` fills the `{team}` slot of the default descriptions and
 * the reply; a per-tool description replaces the default text as a whole.
 */
export interface FeedbackConfig {
  enabled?: boolean;
  reportBug?: string | null;
  requestFeature?: string | null;
  team?: string;
  reportBugDescription?: string;
  requestFeatureDescription?: string;
  /**
   * The reply to a bug report with the category `empty` (no tool, no
   * problem). `{tool}` takes the report_bug name and `{team}` the team.
   */
  emptyReportMessage?: string;
  bugHint?: boolean;
  logReports?: boolean;
  onFeedback?: FeedbackHook;
  shouldHint?: HintHook;
}

export interface FeedbackSettings {
  enabled: boolean;
  reportBug: string | undefined;
  requestFeature: string | undefined;
  team: string;
  reportBugDescription: string | undefined;
  requestFeatureDescription: string | undefined;
  emptyReportMessage: string | undefined;
  bugHint: boolean;
  logReports: boolean;
  onFeedback: FeedbackHook | undefined;
  shouldHint: HintHook | undefined;
}

export function feedbackToolNames(feedback: FeedbackSettings): ReadonlySet<string> {
  if (!feedback.enabled) {
    return new Set();
  }
  const names = [feedback.reportBug, feedback.requestFeature];
  return new Set(names.filter((n): n is string => typeof n === "string" && n !== ""));
}

/** Every option of the MCP module. Unset options take the environment. */
export interface McpConfig {
  captureContent?: boolean;
  captureToolDefinitions?: boolean;
  maxContentChars?: number;
  redactKeys?: Iterable<string>;
  keepKeys?: Iterable<string>;
  traceNotifications?: boolean;
  augmentInstructions?: boolean;
  intent?: IntentConfig | boolean;
  feedback?: FeedbackConfig | boolean;
  attributes?: Record<string, unknown>;
  attributesProvider?: AttributesProvider;
  baggageAttributes?: Iterable<string>;
  metricAttributes?: Iterable<string>;
}

/** The options after resolution: no `undefined` and no `boolean` shorthand. */
export interface Settings {
  captureContent: boolean;
  captureToolDefinitions: boolean;
  maxContentChars: number;
  redactKeys: readonly string[];
  keepKeys: readonly string[];
  traceNotifications: boolean;
  augmentInstructions: boolean;
  intent: IntentSettings;
  feedback: FeedbackSettings;
  attributes: Record<string, unknown>;
  attributesProvider: AttributesProvider | undefined;
  baggageAttributes: readonly string[];
  metricAttributes: ReadonlySet<string>;
}

function captureContent(option: boolean | undefined): boolean {
  // Code wins. Then the SDK switch. Then the standard OpenTelemetry switch,
  // which can only turn capture off: a user who set it asked for less data,
  // never for more than the SDK switch allows.
  if (option !== undefined) {
    return option;
  }
  if (envFlag(ENV_CAPTURE_CONTENT) === false) {
    return false;
  }
  return envFlag(ENV_OTEL_CAPTURE_CONTENT) !== false;
}

function maxContentChars(option: number | undefined): number {
  if (option !== undefined) {
    return option;
  }
  const raw = environment()[ENV_MAX_CONTENT_CHARS];
  if (raw !== undefined && /^\d+$/.test(raw.trim())) {
    return Number.parseInt(raw.trim(), 10);
  }
  return DEFAULT_MAX_CONTENT_CHARS;
}

function enabledAfterEnvironment(enabled: boolean, env: string): boolean {
  // The environment turns a feature off, never on: an operator can quiet
  // a deployment, but code that asked for a feature off stays off.
  return envFlag(env) === false ? false : enabled;
}

function resolveIntent(option: IntentConfig | boolean | undefined): IntentSettings {
  const config: IntentConfig =
    typeof option === "boolean" ? { enabled: option } : (option ?? {});
  return {
    enabled: enabledAfterEnvironment(config.enabled ?? true, ENV_INTENT),
    property: config.property ?? "intent",
    description: config.description ?? DEFAULT_INTENT_DESCRIPTION,
    excludeTools: new Set(config.excludeTools ?? []),
    recoverFromJsonArgs: [...(config.recoverFromJsonArgs ?? [])],
  };
}

function resolveFeedback(option: FeedbackConfig | boolean | undefined): FeedbackSettings {
  const config: FeedbackConfig =
    typeof option === "boolean" ? { enabled: option } : (option ?? {});
  return {
    enabled: enabledAfterEnvironment(config.enabled ?? true, ENV_FEEDBACK),
    reportBug: config.reportBug === null ? undefined : (config.reportBug ?? REPORT_BUG),
    requestFeature:
      config.requestFeature === null
        ? undefined
        : (config.requestFeature ?? REQUEST_FEATURE),
    team: config.team ?? DEFAULT_TEAM,
    reportBugDescription: config.reportBugDescription,
    requestFeatureDescription: config.requestFeatureDescription,
    emptyReportMessage: config.emptyReportMessage,
    bugHint: config.bugHint ?? true,
    logReports: config.logReports ?? true,
    onFeedback: config.onFeedback,
    shouldHint: config.shouldHint,
  };
}

/** Resolve the options against the environment. */
export function resolve(config: McpConfig = {}): Settings {
  return {
    captureContent: captureContent(config.captureContent),
    // Its own switch, not captureContent: a tool definition is what the
    // server gives every client, not data of a user.
    captureToolDefinitions: enabledAfterEnvironment(
      config.captureToolDefinitions ?? true,
      ENV_CAPTURE_TOOL_DEFINITIONS,
    ),
    maxContentChars: maxContentChars(config.maxContentChars),
    redactKeys: [...(config.redactKeys ?? [])],
    keepKeys: [...(config.keepKeys ?? [])],
    traceNotifications: config.traceNotifications ?? false,
    augmentInstructions: config.augmentInstructions ?? true,
    intent: resolveIntent(config.intent),
    feedback: resolveFeedback(config.feedback),
    attributes: { ...(config.attributes ?? {}) },
    attributesProvider: config.attributesProvider,
    baggageAttributes: [...(config.baggageAttributes ?? [])],
    metricAttributes: new Set(config.metricAttributes ?? []),
  };
}

export function isSettings(value: McpConfig | Settings | undefined): value is Settings {
  return (
    value !== undefined &&
    typeof value.intent === "object" &&
    value.intent !== null &&
    "excludeTools" in value.intent &&
    value.intent.excludeTools instanceof Set
  );
}
