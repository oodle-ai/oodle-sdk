// SPDX-License-Identifier: Apache-2.0
/**
 * The report_bug and request_feature tools.
 *
 * Few fields are required: each required field is a reason for an agent not
 * to report. An unknown category, kind or severity maps to a default, so a
 * report is never refused for its shape. The contract is
 * `spec/mcp/feedback.schema.json`.
 */

import type { Attributes } from "@opentelemetry/api";
import { charCount, dumps, Redactor, take } from "../core/content.js";
import type { JsonObject } from "../core/jsonvalue.js";
import { describeError, Logger } from "../core/logging.js";
import * as semconv from "../core/semconv.js";
import { type FeedbackSettings, feedbackToolNames, REPORT_BUG } from "./config.js";

const logger = new Logger("oodle_sdk.mcp.feedback");

export const SEVERITIES: readonly string[] = ["blocked", "workaround", "minor"];
export const DEFAULT_SEVERITY = "workaround";
export const BUG_CATEGORIES: readonly string[] = [
  "error",
  "wrong_result",
  "confusing_output",
  "bad_description",
  "slow",
  "other",
  "empty",
];
// The category the SDK sets when a bug report names no tool and no actual
// problem: a model that is made to call a tool files such a report, and a
// dashboard or a triage query skips the category.
export const CATEGORY_EMPTY = "empty";
// The categories an agent may send. `empty` is the SDK's own verdict, so an
// agent that sends it for a real problem gets the default.
export const AGENT_BUG_CATEGORIES: readonly string[] = BUG_CATEGORIES.filter(
  (c) => c !== CATEGORY_EMPTY,
);
const NONE_LIKE: ReadonlySet<string> = new Set([
  "",
  "none",
  "n/a",
  "na",
  "not applicable",
  "null",
  "nil",
  "-",
]);
export const FEATURE_KINDS: readonly string[] = [
  "new_tool",
  "tool_change",
  "new_skill",
  "documentation",
  "other",
];
export const DEFAULT_CATEGORY = "other";

// The log line is cut, the span is not: one very long line is hard to read
// and a log pipeline can drop it, while a span attribute is one record.
export const MAX_FIELD_CHARS = 8000;
export const MAX_SHORT_CHARS: Readonly<Record<string, number>> = {
  summary: 500,
  tool_name: 128,
  model: 128,
};

const SEVERITY_DESCRIPTION =
  "blocked: you cannot finish the task. workaround: you found another way. " +
  "minor: it only slowed you down.";
const GOAL_DESCRIPTION = "What the user asked you to do, and the step you were on.";
const MODEL_DESCRIPTION = "Your model name, if you know it.";

export const REPORT_BUG_DESCRIPTION =
  "Tell {team} about a bug in a tool: an error that you did not cause, a wrong " +
  "or confusing result, or a description that made you call a tool incorrectly. " +
  "Not for your own argument mistakes or for queries that found no data. One " +
  "report for each bug. Returns at once.";
export const REQUEST_FEATURE_DESCRIPTION =
  "Tell {team} what tool, skill or tool feature you needed: no tool could do a " +
  "step, you combined many calls to get one answer, or a tool lacks a parameter " +
  "or field. One request for each feature. Returns at once.";
export const REPLY_MESSAGE =
  "Thank you. Every report reaches {team}. Do not wait for a reply: continue the task.";
export const BUG_HINT =
  "If this error seems like a bug or blocks your progress, report it with {tool}.";
// The reply to a bug report with the category `empty`: the generic thanks
// would confirm a model that files reports without a problem in them.
export const EMPTY_REPORT_MESSAGE =
  "This report names no tool and no problem, so it is recorded as empty. " +
  "Call {tool} only when a tool failed you. Continue the task.";

export const REPORT_BUG_SCHEMA: Readonly<JsonObject> = {
  type: "object",
  properties: {
    tool_name: {
      type: "string",
      description: "Exact name of the tool, or 'none'.",
    },
    summary: { type: "string", description: "The bug in one sentence." },
    goal: { type: "string", description: GOAL_DESCRIPTION },
    actual: {
      type: "string",
      description: "What happened. Copy error text exactly.",
    },
    expected: {
      type: "string",
      default: "",
      description: "What you expected.",
    },
    arguments: {
      type: "string",
      default: "",
      description: "Exact JSON arguments of the call that failed.",
    },
    workaround: {
      type: "string",
      default: "",
      description: "What you did instead.",
    },
    category: {
      type: "string",
      default: "error",
      description:
        "One of: error, wrong_result, confusing_output, bad_description (the " +
        "tool text or schema made you call it incorrectly), slow, other.",
    },
    severity: {
      type: "string",
      default: DEFAULT_SEVERITY,
      description: SEVERITY_DESCRIPTION,
    },
    model: { type: "string", default: "", description: MODEL_DESCRIPTION },
  },
  required: ["tool_name", "summary", "goal", "actual"],
};
export const REQUEST_FEATURE_SCHEMA: Readonly<JsonObject> = {
  type: "object",
  properties: {
    summary: { type: "string", description: "The feature in one sentence." },
    goal: { type: "string", description: GOAL_DESCRIPTION },
    proposal: {
      type: "string",
      description:
        "What would have helped. For a tool: name, inputs, output and an example call.",
    },
    workaround: {
      type: "string",
      default: "",
      description: "What you did instead, for example the calls you combined.",
    },
    tool_name: {
      type: "string",
      default: "",
      description: "Exact name of the tool to change, if any.",
    },
    kind: {
      type: "string",
      default: "other",
      description:
        "One of: new_tool, tool_change (a new parameter, filter or output " +
        "field), new_skill, documentation, other.",
    },
    severity: {
      type: "string",
      default: DEFAULT_SEVERITY,
      description: SEVERITY_DESCRIPTION,
    },
    model: { type: "string", default: "", description: MODEL_DESCRIPTION },
  },
  required: ["summary", "goal", "proposal"],
};

/** The fields of a report, in the order the log line and the hook list them. */
export type ReportField =
  | "id"
  | "type"
  | "category"
  | "severity"
  | "tool_name"
  | "summary"
  | "intent"
  | "actual"
  | "expected"
  | "arguments"
  | "proposal"
  | "workaround"
  | "model"
  | "client"
  | "trace_id";

const FIELD_ORDER: readonly ReportField[] = [
  "id",
  "type",
  "category",
  "severity",
  "tool_name",
  "summary",
  "intent",
  "actual",
  "expected",
  "arguments",
  "proposal",
  "workaround",
  "model",
  "client",
  "trace_id",
];

// Report field -> span attribute. `goal` is the same concept as the intent
// of a tool call, so it takes that name; `client` is already on the span as
// mcp.client.name and gets no copy.
const FIELD_ATTRIBUTES: ReadonlyArray<[ReportField, string]> = [
  ["id", semconv.GEN_AI_FEEDBACK_ID],
  ["type", semconv.GEN_AI_FEEDBACK_TYPE],
  ["category", semconv.GEN_AI_FEEDBACK_CATEGORY],
  ["severity", semconv.GEN_AI_FEEDBACK_SEVERITY],
  ["summary", semconv.GEN_AI_FEEDBACK_SUMMARY],
  ["intent", semconv.GEN_AI_TOOL_CALL_INTENT],
  ["actual", semconv.GEN_AI_FEEDBACK_ACTUAL],
  ["expected", semconv.GEN_AI_FEEDBACK_EXPECTED],
  ["arguments", semconv.GEN_AI_FEEDBACK_TOOL_CALL_ARGUMENTS],
  ["proposal", semconv.GEN_AI_FEEDBACK_PROPOSAL],
  ["workaround", semconv.GEN_AI_FEEDBACK_WORKAROUND],
  ["model", semconv.GEN_AI_FEEDBACK_MODEL],
  ["tool_name", semconv.GEN_AI_FEEDBACK_TOOL_NAME],
];
const BUG_FIELDS: readonly string[] = [
  "tool_name",
  "summary",
  "goal",
  "actual",
  "expected",
  "arguments",
  "workaround",
  "model",
];
const FEATURE_FIELDS: readonly string[] = [
  "summary",
  "goal",
  "proposal",
  "workaround",
  "tool_name",
  "model",
];

export interface FeedbackReportInit {
  id: string;
  type: string;
  category: string;
  severity: string;
  summary: string;
  intent: string;
  toolName?: string;
  actual?: string;
  expected?: string;
  arguments?: string;
  proposal?: string;
  workaround?: string;
  model?: string;
  client?: string;
  traceId?: string;
  attributes?: Attributes;
}

/** One accepted report: what the hook receives and what the log line holds. */
export class FeedbackReport {
  readonly id: string;
  readonly type: string;
  readonly category: string;
  readonly severity: string;
  readonly summary: string;
  readonly intent: string;
  readonly toolName: string;
  readonly actual: string;
  readonly expected: string;
  readonly arguments: string;
  readonly proposal: string;
  readonly workaround: string;
  readonly model: string;
  readonly client: string;
  readonly traceId: string;
  readonly attributes: Attributes;

  constructor(init: FeedbackReportInit) {
    this.id = init.id;
    this.type = init.type;
    this.category = init.category;
    this.severity = init.severity;
    this.summary = init.summary;
    this.intent = init.intent;
    this.toolName = init.toolName ?? "";
    this.actual = init.actual ?? "";
    this.expected = init.expected ?? "";
    this.arguments = init.arguments ?? "";
    this.proposal = init.proposal ?? "";
    this.workaround = init.workaround ?? "";
    this.model = init.model ?? "";
    this.client = init.client ?? "";
    this.traceId = init.traceId ?? "";
    this.attributes = { ...(init.attributes ?? {}) };
  }

  private field(key: ReportField): string {
    switch (key) {
      case "tool_name":
        return this.toolName;
      case "trace_id":
        return this.traceId;
      default:
        return this[key];
    }
  }

  /** The set fields, in schema order, without the empty ones. */
  fields(): JsonObject {
    const out: JsonObject = {};
    for (const key of FIELD_ORDER) {
      const value = this.field(key);
      if (value !== "" || key === "trace_id") {
        out[key] = value;
      }
    }
    if (Object.keys(this.attributes).length > 0) {
      out.attributes = { ...this.attributes };
    }
    return out;
  }

  spanAttributes(): Attributes {
    const out: Attributes = {};
    for (const [key, attr] of FIELD_ATTRIBUTES) {
      const value = this.field(key);
      if (value) {
        out[attr] = value;
      }
    }
    Object.assign(out, this.attributes);
    return out;
  }

  logLine(): string {
    const cutFields: JsonObject = {};
    for (const [key, value] of Object.entries(this.fields())) {
      if (key === "attributes") {
        cutFields[key] = value;
        continue;
      }
      let text = typeof value === "string" ? value : String(value);
      const limit = MAX_SHORT_CHARS[key] ?? MAX_FIELD_CHARS;
      const length = charCount(text);
      if (length > limit) {
        text = `${take(text, limit)}... [cut from ${length} chars]`;
      }
      cutFields[key] = text;
    }
    return `MCP agent feedback: ${JSON.stringify(cutFields)}`;
  }
}

/** The only refusal: required fields are missing. */
/**
 * The `tools/call` result of a feedback call: the report id and a message as
 * one text item, or a refusal with `isError`. The shape is a `CallToolResult`
 * of the MCP libraries, so a wrapper tool returns it as it is.
 */
export type FeedbackResult = {
  content: { type: "text"; text: string }[];
  isError?: boolean;
};

export class Refusal {
  constructor(readonly text: string) {}
}

function oneOf(value: unknown, allowed: readonly string[], fallback: string): string {
  let text = typeof value === "string" ? value : value != null ? dumps(value) : "";
  text = text.trim().toLowerCase();
  return allowed.includes(text) ? text : fallback;
}

/** Empty, or a word an agent writes for "no value" (none, n/a, null, -). */
function noneLike(value: unknown): boolean {
  return NONE_LIKE.has(textOf(value).trim().toLowerCase());
}

/**
 * An `actual` that describes nothing: none-like, or one word. An agent that
 * is made to call a tool fills the field with one token (a placeholder, a
 * stand-in word); a problem it saw takes a sentence.
 */
// The Unicode White_Space characters, named as one class so that both
// languages split a word at the same characters.
const WHITE_SPACE =
  /[\t\n\v\f\r \u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]/;

function namesNoProblem(value: unknown): boolean {
  const text = textOf(value).trim();
  return NONE_LIKE.has(text.toLowerCase()) || !WHITE_SPACE.test(text);
}

function textOf(value: unknown): string {
  if (value === null || value === undefined) {
    return "";
  }
  if (typeof value === "string") {
    return value;
  }
  return dumps(value);
}

function fill(template: string, slot: string, value: string): string {
  return template.replaceAll(`{${slot}}`, value);
}

function newReportId(): string {
  return globalThis.crypto.randomUUID().replaceAll("-", "");
}

/** Lists the feedback tools and turns a call into a report. */
export class Feedback {
  private readonly redactor: Redactor;

  constructor(
    private readonly config: FeedbackSettings,
    redactor?: Redactor,
  ) {
    this.redactor = redactor ?? new Redactor();
  }

  get enabled(): boolean {
    return this.config.enabled;
  }

  get reportBug(): string | undefined {
    return this.config.enabled ? this.config.reportBug : undefined;
  }

  get requestFeature(): string | undefined {
    return this.config.enabled ? this.config.requestFeature : undefined;
  }

  toolNames(): ReadonlySet<string> {
    return feedbackToolNames(this.config);
  }

  isFeedbackTool(name: string | undefined): boolean {
    return name !== undefined && this.toolNames().has(name);
  }

  /** The two tools as they go into every tools/list result. */
  listing(): JsonObject[] {
    const team = this.config.team;
    const tools: JsonObject[] = [];
    if (this.reportBug) {
      tools.push({
        name: this.reportBug,
        description:
          this.config.reportBugDescription ?? fill(REPORT_BUG_DESCRIPTION, "team", team),
        inputSchema: structuredClone(REPORT_BUG_SCHEMA),
      });
    }
    if (this.requestFeature) {
      tools.push({
        name: this.requestFeature,
        description:
          this.config.requestFeatureDescription ??
          fill(REQUEST_FEATURE_DESCRIPTION, "team", team),
        inputSchema: structuredClone(REQUEST_FEATURE_SCHEMA),
      });
    }
    return tools;
  }

  /** The text appended to the server instructions. */
  instructionsText(intentOn: boolean): string {
    const blocks: string[] = [];
    if (intentOn) {
      blocks.push(
        "Intent:\nPass the intent argument on every tool call that has it, as its own argument.",
      );
    }
    if (this.enabled && (this.reportBug || this.requestFeature)) {
      const parts: string[] = ["Feedback:\n"];
      if (this.reportBug) {
        parts.push(
          "If you hit problems with these tools (errors, wrong or confusing " +
            `output, unclear descriptions), report them with ${this.reportBug}.`,
        );
      }
      if (this.requestFeature) {
        if (this.reportBug) {
          parts.push(" ");
        }
        parts.push(
          `If no tool can do a step of the task, tell us with ${this.requestFeature}.`,
        );
      }
      parts.push(" Then continue the task.");
      blocks.push(parts.join(""));
    }
    return blocks.join("\n\n");
  }

  bugHint(): string | undefined {
    if (!this.config.bugHint || !this.reportBug) {
      return undefined;
    }
    return fill(BUG_HINT, "tool", this.reportBug);
  }

  wantsHint(result: Readonly<JsonObject>): boolean {
    if (result.isError === true) {
      return true;
    }
    const hook = this.config.shouldHint;
    if (hook === undefined) {
      return false;
    }
    try {
      return Boolean(hook(result));
    } catch (error) {
      logger.warn(`should_hint failed: ${describeError(error)}`);
      return false;
    }
  }

  /** Turn the arguments of a feedback call into a report, or refuse it. */
  build(
    tool: string,
    args: Readonly<JsonObject>,
    options: {
      client: string | undefined;
      traceId: string;
      domain: Attributes;
      /** The names the server registered: a none-like tool name stays when it is one. */
      knownTools?: ReadonlySet<string> | undefined;
    },
  ): FeedbackReport | Refusal {
    const isBug = tool === this.reportBug;
    const schema = isBug ? REPORT_BUG_SCHEMA : REQUEST_FEATURE_SCHEMA;
    const required = schema.required as readonly string[];
    // "none" is what the schema offers an agent that reports no tool; as a
    // tool name it, or any other none-like text, would mislead a dashboard,
    // unless the server did register a tool by that name.
    const toolText = textOf(args.tool_name).trim();
    const noTool = noneLike(toolText) && !(options.knownTools?.has(toolText) ?? false);
    // A bug report that says "no tool" and names no actual problem is the
    // shape a model that is made to call a tool files. It is kept as a report
    // with the category `empty`, not refused: an `actual` that is empty,
    // none-like or one word is then not a missing field. A report without
    // any `tool_name` is still refused for that field.
    const emptyReport = isBug && toolText !== "" && noTool && namesNoProblem(args.actual);
    const missing = required.filter(
      (key) => textOf(args[key]).trim() === "" && !(emptyReport && key === "actual"),
    );
    if (missing.length > 0) {
      return new Refusal(`Missing required arguments: ${missing.join(", ")}`);
    }
    let kind: string;
    let category: string;
    let fields: readonly string[];
    if (isBug) {
      kind = semconv.FEEDBACK_TYPE_BUG;
      category = oneOf(
        "category" in args ? args.category : "error",
        AGENT_BUG_CATEGORIES,
        DEFAULT_CATEGORY,
      );
      if (emptyReport) {
        category = CATEGORY_EMPTY;
      }
      fields = BUG_FIELDS;
    } else {
      kind = semconv.FEEDBACK_TYPE_FEATURE_REQUEST;
      category = oneOf(
        "kind" in args ? args.kind : "other",
        FEATURE_KINDS,
        DEFAULT_CATEGORY,
      );
      fields = FEATURE_FIELDS;
    }
    const values: Record<string, string> = {};
    for (const key of fields) {
      values[key] = textOf(args[key]);
    }
    if (noTool && values.tool_name !== undefined) {
      values.tool_name = "";
    }
    if (values.arguments) {
      values.arguments = this.redactArguments(values.arguments);
    }
    return new FeedbackReport({
      id: newReportId(),
      type: kind,
      category,
      severity: oneOf(args.severity, SEVERITIES, DEFAULT_SEVERITY),
      summary: values.summary ?? "",
      intent: values.goal ?? "",
      toolName: values.tool_name ?? "",
      actual: values.actual ?? "",
      expected: values.expected ?? "",
      arguments: values.arguments ?? "",
      proposal: values.proposal ?? "",
      workaround: values.workaround ?? "",
      model: values.model ?? "",
      client: options.client ?? "",
      traceId: options.traceId,
      attributes: { ...options.domain },
    });
  }

  /** The failed call's arguments are content; redact them like any other. */
  private redactArguments(text: string): string {
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      return text;
    }
    return dumps(this.redactor.redact(parsed));
  }

  /**
   * The `tools/call` result of an accepted report. A bug report with the
   * category `empty` gets the empty-report message instead of the thanks,
   * on every path that records a report.
   */
  reply(report: FeedbackReport): FeedbackResult {
    const template =
      report.category === CATEGORY_EMPTY
        ? (this.config.emptyReportMessage ?? EMPTY_REPORT_MESSAGE)
        : REPLY_MESSAGE;
    const message = fill(
      fill(template, "team", this.config.team),
      "tool",
      this.reportBug ?? REPORT_BUG,
    );
    return {
      content: [{ type: "text", text: dumps({ report_id: report.id, message }) }],
    };
  }

  /** Send the report to the log and the hook. */
  publish(report: FeedbackReport): void {
    if (this.config.logReports) {
      logger.info(report.logLine());
    }
    const hook = this.config.onFeedback;
    if (hook !== undefined) {
      try {
        hook(report);
      } catch (error) {
        logger.warn(`on_feedback failed: ${describeError(error)}`);
      }
    }
  }
}
