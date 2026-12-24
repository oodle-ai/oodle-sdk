// SPDX-License-Identifier: Apache-2.0
/**
 * The pure core: one JSON-RPC message in, spans, metrics and rewrites out.
 *
 * The core never touches an MCP library. A library hook gives it the message
 * and the transport facts, dispatches the request the core hands back, and
 * gives the core the reply. The golden fixtures in `spec/fixtures` drive the
 * core the same way, so they hold for every library version.
 *
 * Server side:
 *
 *     const inbound = core.receive(message, transport);
 *     const reply = await context.with(inbound.context, () =>
 *       inbound.dispatch ? handler(inbound.dispatch) : undefined);
 *     const wireReply = inbound.complete(reply);
 *
 * Client side:
 *
 *     const outbound = core.send(message, transport);
 *     const reply = await context.with(outbound.context, () => transport.post(outbound.wire));
 *     outbound.complete(reply);
 */

import {
  type Attributes,
  type Context,
  context,
  createContextKey,
  INVALID_SPAN_CONTEXT,
  isSpanContextValid,
  type Link,
  type MeterProvider,
  propagation,
  ROOT_CONTEXT,
  type Span,
  SpanKind,
  SpanStatusCode,
  type Tracer,
  type TracerProvider,
  trace,
} from "@opentelemetry/api";
import {
  byteSize,
  contentAttribute,
  firstText,
  Redactor,
  STATUS_DESCRIPTION_CHARS,
  take,
} from "../core/content.js";
import { asList, asObject, asStr, isObject, type JsonObject } from "../core/jsonvalue.js";
import { errorMessage, errorType } from "../core/logging.js";
import * as semconv from "../core/semconv.js";
import { VERSION } from "../version.js";
import { ToolCatalog, toolDefinitions } from "./catalog.js";
import { isSettings, type McpConfig, resolve, type Settings } from "./config.js";
import { DomainAttributes } from "./domain.js";
import {
  Feedback,
  type FeedbackReport,
  type FeedbackResult,
  Refusal,
} from "./feedback.js";
import { Intent } from "./intent.js";
import {
  isNotification,
  metaOf,
  type ProviderRequest,
  paramsOf,
  requestId,
  type SessionState,
  type TransportInfo,
} from "./message.js";
import { ClientNames, guard, Instruments, metricAttributes } from "./metrics.js";

export const TRACER_NAME = "oodle_sdk.mcp";

export type Names = Iterable<string> | (() => Iterable<string>);

function namesOf(source: Names | undefined): Set<string> | undefined {
  if (source === undefined) {
    return undefined;
  }
  return new Set(typeof source === "function" ? source() : source);
}

function now(): number {
  return performance.now() / 1000;
}

function invalidSpan(): Span {
  return trace.wrapSpanContext(INVALID_SPAN_CONTEXT);
}

function hasValidSpan(ctx: Context): boolean {
  const spanContext = trace.getSpan(ctx)?.spanContext();
  return spanContext !== undefined && isSpanContextValid(spanContext);
}

function namesIn(items: unknown[]): Set<string> {
  const names = new Set<string>();
  for (const item of items) {
    const obj = asObject(item);
    const name = obj !== undefined ? asStr(obj.name) : undefined;
    if (name !== undefined) {
      names.add(name);
    }
  }
  return names;
}

function union(
  known: ReadonlySet<string> | undefined,
  more: ReadonlySet<string>,
): Set<string> | undefined {
  return known === undefined ? undefined : new Set([...known, ...more]);
}

export interface ServerRegistryInit {
  tools?: Names | undefined;
  prompts?: Names | undefined;
  instructions?: string | undefined;
}

/**
 * What the server has registered. It feeds the cardinality guard.
 *
 * `tools` and `prompts` can be functions, so a server that registers tools
 * after start is read at call time. When they are not given (a server whose
 * list cannot be read synchronously), the registry learns the names from
 * the server's own listings, as the client side does: before the first
 * listing every name passes the guard.
 */
export class ServerRegistry {
  private readonly tools: Names | undefined;
  private readonly prompts: Names | undefined;
  readonly instructions: string | undefined;
  private learnedTools: Set<string> | undefined;
  private learnedPrompts: Set<string> | undefined;

  constructor(init: ServerRegistryInit = {}) {
    this.tools = init.tools;
    this.prompts = init.prompts;
    this.instructions = init.instructions;
  }

  knownTools(): Set<string> | undefined {
    return this.tools === undefined ? this.learnedTools : namesOf(this.tools);
  }

  knownPrompts(): Set<string> | undefined {
    return this.prompts === undefined ? this.learnedPrompts : namesOf(this.prompts);
  }

  learnTools(names: Iterable<string>): void {
    this.learnedTools = new Set(names);
  }

  learnPrompts(names: Iterable<string>): void {
    this.learnedPrompts = new Set(names);
  }
}

/** What the core learned about one message before the span started. */
interface MessageFacts {
  method: string;
  params: JsonObject;
  meta: JsonObject;
  toolName: string | undefined;
  promptName: string | undefined;
  intent: string | undefined;
  clientName: string | undefined;
  clientVersion: string | undefined;
  domain: Attributes;
  attributes: Attributes;
}

function emptyFacts(method: string): MessageFacts {
  return {
    method,
    params: {},
    meta: {},
    toolName: undefined,
    promptName: undefined,
    intent: undefined,
    clientName: undefined,
    clientVersion: undefined,
    domain: {},
    attributes: {},
  };
}

// The inbound message of the current request, for the execute_tool helper.
const INBOUND_KEY = createContextKey("oodle_sdk.mcp.inbound");

interface OperationInit {
  started: number;
  traced: boolean;
}

/** The span, timing and context handling shared by both sides. */
abstract class Operation {
  readonly span: Span;
  protected runContext: Context;
  readonly facts: MessageFacts;
  readonly transport: TransportInfo;
  readonly traced: boolean;
  errorType: string | undefined;
  // The sizes of the request and of the reply in bytes, as they are on the
  // wire. Undefined until measured; a notification has no reply.
  requestSize: number | undefined;
  responseSize: number | undefined;
  protected done = false;
  // The duration runs from the moment the SDK saw the message, before the
  // provider ran and the span started.
  private readonly start: number;

  protected constructor(
    private readonly core: CoreBase,
    facts: MessageFacts,
    span: Span,
    ctx: Context,
    transport: TransportInfo,
    init: OperationInit,
    // The five caller-error codes are not failures of a server, but a
    // client did send a request that failed, so the client counts them.
    private readonly callerCodesAreErrors: boolean,
  ) {
    this.facts = facts;
    this.span = span;
    this.runContext = ctx;
    this.transport = transport;
    this.traced = init.traced;
    this.start = init.started;
  }

  /** The context the handler (or the transport call) must run in. */
  get context(): Context {
    return this.runContext;
  }

  /** An exception reached the SDK: name its class and end the span. */
  fail(error: unknown): void {
    if (!this.traced || this.done) {
      return;
    }
    this.setError(errorType(error), errorMessage(error));
    this.finish();
  }

  protected setError(type: string, description: string): void {
    this.errorType = type;
    this.facts.attributes[semconv.ERROR_TYPE] = type;
    this.span.setAttribute(semconv.ERROR_TYPE, type);
    this.span.setStatus({ code: SpanStatusCode.ERROR, message: description });
  }

  /** Measure the request as it is on the wire and put the size on the span. */
  setRequestSize(message: Readonly<JsonObject>): void {
    if (!this.traced) {
      return;
    }
    const size = byteSize(message);
    this.requestSize = size;
    this.span.setAttribute(semconv.MCP_REQUEST_SIZE, size);
  }

  /** Measure the reply as the client sees it. A notification has none. */
  protected recordResponseSize(reply: Readonly<JsonObject> | undefined): void {
    if (reply === undefined) {
      return;
    }
    const size = byteSize(reply);
    this.responseSize = size;
    this.span.setAttribute(semconv.MCP_RESPONSE_SIZE, size);
  }

  /** Put the error of a JSON-RPC reply on the span, if it holds one. */
  protected recordReply(reply: Readonly<JsonObject> | undefined): void {
    if (reply === undefined) {
      return;
    }
    const error = asObject(reply.error);
    const code = error?.code;
    if (error !== undefined && typeof code === "number" && Number.isInteger(code)) {
      this.facts.attributes[semconv.RPC_STATUS_CODE] = String(code);
      this.span.setAttribute(semconv.RPC_STATUS_CODE, String(code));
      if (!semconv.NOT_SERVER_ERROR_CODES.has(code) || this.callerCodesAreErrors) {
        this.setError(String(code), asStr(error.message) ?? "");
      }
      return;
    }
    const result = asObject(reply.result);
    if (result !== undefined && result.isError === true) {
      const text = firstText(result.content);
      this.setError(semconv.TOOL_ERROR, take(text, STATUS_DESCRIPTION_CHARS));
    }
  }

  protected recordResultContent(reply: Readonly<JsonObject> | undefined): void {
    if (reply === undefined || !this.core.settings.captureContent) {
      return;
    }
    const result = asObject(reply.result);
    if (result === undefined) {
      return;
    }
    const method = this.facts.method;
    if (method === semconv.METHOD_TOOLS_CALL) {
      this.span.setAttribute(semconv.GEN_AI_TOOL_CALL_RESULT, this.core.content(result));
    } else if (method === semconv.METHOD_RESOURCES_READ && "contents" in result) {
      this.span.setAttribute(
        semconv.MCP_RESOURCE_CONTENTS,
        this.core.content(result.contents),
      );
    }
  }

  protected finish(): void {
    this.done = true;
    const duration = now() - this.start;
    this.core.recordMetrics(this, duration);
    this.span.end();
  }
}

export type { Operation };

interface InboundInit extends OperationInit {
  dispatch: JsonObject | undefined;
  answer: JsonObject | undefined;
}

/**
 * One message the server received.
 *
 * `dispatch` is the request the handler must see, or `undefined` when the
 * core answered it itself (a feedback tool) and `answer` holds the reply.
 */
export class InboundMessage extends Operation {
  dispatch: JsonObject | undefined;
  answer: JsonObject | undefined;

  constructor(
    private readonly server: ServerCore,
    facts: MessageFacts,
    span: Span,
    ctx: Context,
    transport: TransportInfo,
    init: InboundInit,
  ) {
    super(server, facts, span, ctx, transport, init, false);
    this.dispatch = init.dispatch;
    this.answer = init.answer;
    if (init.traced) {
      // The execute_tool helper finds the request it runs under here.
      this.runContext = ctx.setValue(INBOUND_KEY, this);
    }
  }

  /** The message whose handler runs in the active context, if any. */
  static current(): InboundMessage | undefined {
    return context.active().getValue(INBOUND_KEY) as InboundMessage | undefined;
  }

  /** Record the reply and give the reply the client must see. */
  complete(reply?: Readonly<JsonObject> | null): JsonObject | undefined {
    const given = reply ?? undefined;
    if (!this.traced || this.done) {
      return given === undefined ? undefined : { ...given };
    }
    const seen = given ?? this.answer;
    this.recordReply(seen);
    this.recordResultContent(seen);
    const out = this.server.rewriteReply(this, seen);
    this.recordResponseSize(out);
    this.finish();
    return out;
  }
}

interface OutboundInit extends OperationInit {
  wire: JsonObject;
}

/** One message the client sends. `wire` is the message to put on the wire. */
export class OutboundMessage extends Operation {
  readonly wire: JsonObject;

  constructor(
    private readonly client: ClientCore,
    facts: MessageFacts,
    span: Span,
    ctx: Context,
    transport: TransportInfo,
    init: OutboundInit,
  ) {
    super(client, facts, span, ctx, transport, init, true);
    this.wire = init.wire;
  }

  complete(reply?: Readonly<JsonObject> | null): JsonObject | undefined {
    const given = reply ?? undefined;
    if (!this.traced || this.done) {
      return given === undefined ? undefined : { ...given };
    }
    this.client.learnFromReply(this, given);
    this.recordReply(given);
    this.recordResultContent(given);
    this.recordResponseSize(given);
    this.finish();
    return given === undefined ? undefined : { ...given };
  }

  /** The HTTP response ended the request without a JSON-RPC message. */
  failHttp(status: number, reason = ""): void {
    if (!this.traced || this.done) {
      return;
    }
    this.setError(String(status), reason || `HTTP ${status}`);
    this.finish();
  }
}

/** The `execute_tool` helper span and a way to record its result. */
export class ToolRun {
  constructor(
    readonly span: Span,
    private readonly core: CoreBase,
  ) {}

  setResult(value: unknown): void {
    if (this.core.settings.captureContent) {
      this.span.setAttribute(semconv.GEN_AI_TOOL_CALL_RESULT, this.core.content(value));
    }
  }

  /**
   * Mark the run as failed without an exception.
   *
   * For a wrapper that catches the tool's exception and returns an error
   * payload: the span still needs `error.type` and the error status.
   */
  setError(errorType: string, description = ""): void {
    this.span.setAttribute(semconv.ERROR_TYPE, errorType);
    this.span.setStatus({ code: SpanStatusCode.ERROR, message: description });
  }
}

export interface CoreOptions {
  tracerProvider?: TracerProvider | undefined;
  meterProvider?: MeterProvider | undefined;
}

function isPromiseLike(value: unknown): value is PromiseLike<unknown> {
  return (
    typeof value === "object" &&
    value !== null &&
    typeof (value as { then?: unknown }).then === "function"
  );
}

abstract class CoreBase {
  readonly settings: Settings;
  readonly tracer: Tracer;
  readonly instruments: Instruments;
  readonly redactor: Redactor;
  readonly domain: DomainAttributes;
  readonly feedback: Feedback;
  readonly intent: Intent;

  protected constructor(config: McpConfig | Settings | undefined, options: CoreOptions) {
    this.settings = isSettings(config) ? config : resolve(config);
    this.tracer = (options.tracerProvider ?? trace.getTracerProvider()).getTracer(
      TRACER_NAME,
      VERSION,
    );
    this.instruments = new Instruments(options.meterProvider);
    this.redactor = new Redactor(this.settings.redactKeys, this.settings.keepKeys);
    this.domain = new DomainAttributes(this.settings);
    this.feedback = new Feedback(this.settings.feedback, this.redactor);
    this.intent = new Intent(this.settings.intent, this.feedback.toolNames());
  }

  content(value: unknown): string {
    return contentAttribute(value, this.redactor, this.settings.maxContentChars);
  }

  /** Record the duration and the sizes of one finished message. */
  abstract recordMetrics(op: Operation, seconds: number): void;

  // -- shared attribute building -------------------------------------------

  protected targetAttributes(facts: MessageFacts, transport: TransportInfo): Attributes {
    const attrs: Attributes = { [semconv.MCP_METHOD_NAME]: facts.method };
    if (facts.toolName !== undefined) {
      attrs[semconv.GEN_AI_TOOL_NAME] = facts.toolName;
      attrs[semconv.GEN_AI_OPERATION_NAME] = semconv.OPERATION_EXECUTE_TOOL;
    }
    if (facts.promptName !== undefined) {
      attrs[semconv.GEN_AI_PROMPT_NAME] = facts.promptName;
    }
    const uri = facts.params.uri;
    if (semconv.RESOURCE_URI_METHODS.has(facts.method) && typeof uri === "string") {
      attrs[semconv.MCP_RESOURCE_URI] = uri;
    }
    if (facts.intent !== undefined) {
      attrs[semconv.GEN_AI_TOOL_CALL_INTENT] = take(
        facts.intent,
        this.settings.maxContentChars,
      );
    }
    if (this.settings.captureContent) {
      const args = facts.params.arguments;
      if (
        facts.method === semconv.METHOD_TOOLS_CALL &&
        args !== undefined &&
        args !== null
      ) {
        attrs[semconv.GEN_AI_TOOL_CALL_ARGUMENTS] = this.content(args);
      }
      if (
        facts.method === semconv.METHOD_PROMPTS_GET &&
        args !== undefined &&
        args !== null
      ) {
        attrs[semconv.GEN_AI_PROMPT_VARIABLES] = this.content(args);
      }
    }
    attrs[semconv.NETWORK_TRANSPORT] = transport.networkTransport;
    if (transport.isHttp) {
      attrs[semconv.NETWORK_PROTOCOL_NAME] = semconv.PROTOCOL_HTTP;
      if (transport.http?.httpVersion) {
        attrs[semconv.NETWORK_PROTOCOL_VERSION] = transport.http.httpVersion;
      }
    }
    if (transport.session.sessionId) {
      attrs[semconv.MCP_SESSION_ID] = transport.session.sessionId;
    }
    if (facts.clientName) {
      attrs[semconv.MCP_CLIENT_NAME] = facts.clientName;
    }
    if (facts.clientVersion) {
      attrs[semconv.MCP_CLIENT_VERSION] = facts.clientVersion;
    }
    return attrs;
  }

  protected spanName(facts: MessageFacts): string {
    const target = facts.toolName ?? facts.promptName;
    return target ? `${facts.method} ${target}` : facts.method;
  }

  protected requestIdAttr(message: Readonly<JsonObject>, attrs: Attributes): void {
    const rid = requestId(message);
    if (rid !== undefined) {
      attrs[semconv.JSONRPC_REQUEST_ID] = rid;
    }
  }

  // -- the execute_tool helper ----------------------------------------------

  /**
   * Run `fn` inside an `execute_tool {tool}` span under the current context.
   *
   * A host that runs tools behind a wrapper tool uses this for each real
   * tool run. The span copies the intent, the client identity and the
   * domain attributes of the enclosing request, so a query on the tool span
   * finds them. A promise that `fn` returns keeps the span open until it
   * settles.
   */
  toolSpan<T>(
    toolName: string,
    args: Readonly<JsonObject> | undefined,
    fn: (run: ToolRun) => T,
  ): T {
    const attrs: Attributes = {};
    const inbound = context.active().getValue(INBOUND_KEY) as InboundMessage | undefined;
    if (inbound !== undefined) {
      Object.assign(attrs, inbound.facts.domain);
      for (const key of [
        semconv.GEN_AI_TOOL_CALL_INTENT,
        semconv.MCP_CLIENT_NAME,
        semconv.MCP_CLIENT_VERSION,
      ]) {
        if (key in inbound.facts.attributes) {
          attrs[key] = inbound.facts.attributes[key];
        }
      }
    }
    attrs[semconv.GEN_AI_OPERATION_NAME] = semconv.OPERATION_EXECUTE_TOOL;
    attrs[semconv.GEN_AI_TOOL_NAME] = toolName;
    if (args !== undefined && this.settings.captureContent) {
      attrs[semconv.GEN_AI_TOOL_CALL_ARGUMENTS] = this.content(args);
    }
    const span = this.tracer.startSpan(`${semconv.OPERATION_EXECUTE_TOOL} ${toolName}`, {
      kind: SpanKind.INTERNAL,
      attributes: attrs,
    });
    const run = new ToolRun(span, this);
    const failed = (error: unknown): void => {
      span.setAttribute(semconv.ERROR_TYPE, errorType(error));
      span.setStatus({ code: SpanStatusCode.ERROR, message: errorMessage(error) });
    };
    return context.with(trace.setSpan(context.active(), span), () => {
      let result: T;
      try {
        result = fn(run);
      } catch (error) {
        failed(error);
        span.end();
        throw error;
      }
      if (isPromiseLike(result)) {
        return result.then(
          (value) => {
            span.end();
            return value;
          },
          (error: unknown) => {
            failed(error);
            span.end();
            throw error;
          },
        ) as unknown as T;
      }
      span.end();
      return result;
    });
  }
}

export type { CoreBase };

/** The server side of the MCP module. */
export class ServerCore extends CoreBase {
  readonly registry: ServerRegistry;
  readonly clientNames = new ClientNames();
  readonly toolCatalog = new ToolCatalog();
  private catalogObserved = false;

  constructor(
    config?: McpConfig | Settings,
    registry?: ServerRegistry,
    options: CoreOptions = {},
  ) {
    super(config, options);
    this.registry = registry ?? new ServerRegistry();
  }

  // -- receive ---------------------------------------------------------------

  /** Start the handling of one message. See the module comment. */
  receive(message: Readonly<JsonObject>, transport: TransportInfo): InboundMessage {
    const started = now();
    const method = typeof message.method === "string" ? message.method : "";
    const notification = isNotification(message);
    if (notification && !this.settings.traceNotifications) {
      return new InboundMessage(
        this,
        emptyFacts(method),
        invalidSpan(),
        context.active(),
        transport,
        {
          dispatch: { ...message },
          answer: undefined,
          traced: false,
          started,
        },
      );
    }

    const params = paramsOf(message);
    const meta = metaOf(params);
    const session = transport.session;
    learnFromRequest(method, params, session);

    const toolName =
      method === semconv.METHOD_TOOLS_CALL ? asStr(params.name) : undefined;
    const promptName =
      method === semconv.METHOD_PROMPTS_GET ? asStr(params.name) : undefined;

    let intent: string | undefined;
    if (toolName !== undefined && isObject(params.arguments)) {
      const args: JsonObject = { ...params.arguments };
      intent = this.intent.take(toolName, args);
      params.arguments = args;
    }

    const [clientName, clientVersion] = clientIdentity(method, params, meta, transport);
    const [parent, links] = parentOf(meta, transport);

    const facts: MessageFacts = {
      method,
      params,
      meta,
      toolName,
      promptName,
      intent,
      clientName,
      clientVersion,
      domain: {},
      attributes: {},
    };
    const request: ProviderRequest = {
      method,
      params,
      meta,
      toolName,
      promptName,
      clientName,
      clientVersion,
      sessionId: session.sessionId,
      headers: transport.http ? { ...transport.http.headers } : {},
    };
    facts.domain = this.domain.forMessage(request, parent);

    const attrs: Attributes = {
      ...facts.domain,
      ...this.targetAttributes(facts, transport),
    };
    this.requestIdAttr(message, attrs);
    const version = protocolVersion(params, meta, transport);
    if (version) {
      attrs[semconv.MCP_PROTOCOL_VERSION] = version;
    }
    if (transport.http) {
      const address = transport.http.clientAddress();
      if (address) {
        attrs[semconv.CLIENT_ADDRESS] = address;
      }
      const userAgent = transport.http.header("user-agent");
      if (userAgent) {
        attrs[semconv.USER_AGENT_ORIGINAL] = userAgent;
      }
    }
    facts.attributes = attrs;

    const span = this.tracer.startSpan(
      this.spanName(facts),
      { kind: SpanKind.SERVER, attributes: attrs, links },
      parent,
    );
    const ctx = trace.setSpan(parent, span);

    let dispatch: JsonObject | undefined = { ...message, params };
    if (Object.keys(params).length === 0 && !("params" in message)) {
      dispatch = { ...message };
    }
    const inbound = new InboundMessage(this, facts, span, ctx, transport, {
      dispatch,
      answer: undefined,
      traced: true,
      started,
    });
    // The message as received: with the intent and the _meta, which the
    // handler does not see.
    inbound.setRequestSize(message);
    if (toolName !== undefined && this.feedback.isFeedbackTool(toolName)) {
      inbound.dispatch = undefined;
      inbound.answer = this.answerFeedback(inbound, message, toolName, params);
    }
    return inbound;
  }

  // -- feedback ------------------------------------------------------------------

  private answerFeedback(
    inbound: InboundMessage,
    message: Readonly<JsonObject>,
    toolName: string,
    params: Readonly<JsonObject>,
  ): JsonObject {
    const args = asObject(params.arguments) ?? {};
    // The report reads the request from the context the handler would
    // have run in.
    const result = context.with(inbound.context, () =>
      this.recordFeedback(toolName, args),
    );
    const reply: JsonObject = { jsonrpc: "2.0", result };
    if ("id" in message) {
      reply.id = message.id;
    }
    return reply;
  }

  /**
   * Record a feedback report and give the `tools/call` result for it.
   *
   * For a host that receives a feedback call through its own code: a
   * wrapper tool that dispatches to the real tools, a code runner, or an
   * agent path outside MCP. `toolName` is the configured name of the
   * feedback tool (`report_bug` or `request_feature`). An explicit
   * `options.client` wins; otherwise the report names the client of the
   * current request. Inside a request the report joins its trace and takes
   * its domain attributes; outside one the trace id is empty and the domain
   * comes from the provider, the baggage and the static attributes. The
   * result is the reply the SDK gives to a direct call: the report id and a
   * message, or a refusal with `isError` when a required argument is
   * missing.
   */
  recordFeedback(
    toolName: string,
    args: Readonly<JsonObject>,
    options: { client?: string | undefined } = {},
  ): FeedbackResult {
    if (!this.feedback.isFeedbackTool(toolName)) {
      throw new Error(`${toolName} is not a feedback tool of this server`);
    }
    const inbound = InboundMessage.current();
    const span = inbound?.span ?? trace.getSpan(context.active());
    const spanContext = span?.spanContext();
    const traceId =
      spanContext !== undefined &&
      isSpanContextValid(spanContext) &&
      (spanContext.traceFlags & 1) === 1
        ? spanContext.traceId
        : "";
    const client = options.client ?? inbound?.facts.clientName;
    const domain =
      inbound?.facts.domain ??
      this.domain.forMessage(
        {
          method: semconv.METHOD_TOOLS_CALL,
          params: args,
          meta: {},
          toolName,
          promptName: undefined,
          clientName: client,
          clientVersion: undefined,
          sessionId: undefined,
          headers: {},
        },
        context.active(),
      );
    const report = this.feedback.build(toolName, args, {
      client,
      traceId,
      domain,
      knownTools: this.registry.knownTools(),
    });
    if (report instanceof Refusal) {
      return { content: [{ type: "text", text: report.text }], isError: true };
    }
    return this.publishFeedback(toolName, args, report);
  }

  /**
   * Record the intent of the current request after the fact.
   *
   * A wrapper tool that finds the intent inside its nested arguments
   * (through `core.intent.take`) calls this, so the request span and every
   * `execute_tool` span opened after it carry the value. False when no
   * request is active.
   */
  setIntent(intent: string): boolean {
    const inbound = InboundMessage.current();
    if (inbound === undefined) {
      return false;
    }
    const value = Array.from(intent).slice(0, this.settings.maxContentChars).join("");
    inbound.facts.intent = value;
    inbound.facts.attributes[semconv.GEN_AI_TOOL_CALL_INTENT] = value;
    inbound.span.setAttribute(semconv.GEN_AI_TOOL_CALL_INTENT, value);
    return true;
  }

  private publishFeedback(
    toolName: string,
    args: Readonly<JsonObject>,
    report: FeedbackReport,
  ): FeedbackResult {
    const attrs = report.spanAttributes();
    const result = this.feedback.reply(report);
    this.toolSpan(toolName, args, (run) => {
      run.span.setAttributes(attrs);
      run.span.addEvent(semconv.EVENT_GEN_AI_FEEDBACK, attrs);
      run.setResult(result);
    });
    const counterAttrs: Attributes = {
      [semconv.GEN_AI_FEEDBACK_TYPE]: report.type,
      [semconv.GEN_AI_FEEDBACK_CATEGORY]: report.category,
      [semconv.GEN_AI_FEEDBACK_SEVERITY]: report.severity,
    };
    if (report.toolName) {
      const known = union(this.registry.knownTools(), this.feedback.toolNames());
      counterAttrs[semconv.GEN_AI_FEEDBACK_TOOL_NAME] = guard(report.toolName, known);
    }
    Object.assign(counterAttrs, this.domain.forMetrics(report.attributes));
    this.instruments.feedbackReports.add(1, counterAttrs);
    this.feedback.publish(report);
    return result;
  }

  // -- replies -------------------------------------------------------------------

  /** Give the reply the client must see: listing, instructions, hint. */
  rewriteReply(
    inbound: InboundMessage,
    reply: Readonly<JsonObject> | undefined,
  ): JsonObject | undefined {
    if (reply === undefined) {
      return undefined;
    }
    const out: JsonObject = { ...reply };
    const result = asObject(out.result);
    if (result === undefined) {
      return out;
    }
    const method = inbound.facts.method;
    const listed = asList(result.tools);
    if (method === semconv.METHOD_TOOLS_LIST && listed !== undefined) {
      const tools = this.intent.addToListing(listed);
      const present = namesIn(tools);
      for (const tool of this.feedback.listing()) {
        if (!present.has(tool.name as string)) {
          tools.push(tool);
        }
      }
      out.result = { ...result, tools };
      this.registry.learnTools(namesIn(tools));
      this.recordListing(inbound, tools);
    } else if (method === semconv.METHOD_PROMPTS_LIST) {
      const prompts = asList(result.prompts);
      if (prompts !== undefined) {
        this.registry.learnPrompts(namesIn(prompts));
      }
    } else if (
      method === semconv.METHOD_INITIALIZE &&
      this.settings.augmentInstructions
    ) {
      const extra = this.feedback.instructionsText(this.intent.enabled);
      if (extra) {
        const own = asStr(result.instructions);
        out.result = { ...result, instructions: own ? `${own}\n\n${extra}` : extra };
      }
    } else if (
      method === semconv.METHOD_TOOLS_CALL &&
      inbound.dispatch !== undefined &&
      this.feedback.wantsHint(result)
    ) {
      const hint = this.feedback.bugHint();
      const content = asList(result.content);
      if (hint && content !== undefined && !hasText(content, hint)) {
        out.result = { ...result, content: [...content, { type: "text", text: hint }] };
      }
    }
    return out;
  }

  /** Measure the tools the client sees and put them on the span. */
  private recordListing(inbound: InboundMessage, tools: readonly unknown[]): void {
    this.toolCatalog.update(tools);
    if (!this.catalogObserved) {
      this.instruments.observeCatalog(this.toolCatalog);
      this.catalogObserved = true;
    }
    if (this.settings.captureToolDefinitions) {
      inbound.span.setAttribute(semconv.GEN_AI_TOOL_DEFINITIONS, toolDefinitions(tools));
    }
  }

  recordMetrics(op: Operation, seconds: number): void {
    const attrs = metricAttributes(op.facts.attributes, {
      knownTools: union(this.registry.knownTools(), this.feedback.toolNames()),
      knownPrompts: this.registry.knownPrompts(),
      domain: this.domain.forMetrics(op.facts.domain),
    });
    delete attrs[semconv.SERVER_ADDRESS];
    delete attrs[semconv.SERVER_PORT];
    const client = op.facts.attributes[semconv.MCP_CLIENT_NAME];
    if (typeof client === "string" && client !== "") {
      attrs[semconv.MCP_CLIENT_NAME] = this.clientNames.admit(client);
    }
    this.instruments.serverDuration.record(seconds, attrs);
    if (op.requestSize !== undefined) {
      this.instruments.serverRequestSize.record(op.requestSize, attrs);
    }
    if (op.responseSize !== undefined) {
      this.instruments.serverResponseSize.record(op.responseSize, attrs);
    }
  }
}

function hasText(content: unknown[], text: string): boolean {
  return content.some((item) => {
    const obj = asObject(item);
    return obj !== undefined && obj.text === text;
  });
}

function learnFromRequest(
  method: string,
  params: Readonly<JsonObject>,
  session: SessionState,
): void {
  if (method !== semconv.METHOD_INITIALIZE) {
    return;
  }
  const version = asStr(params.protocolVersion);
  if (version !== undefined) {
    session.protocolVersion = version;
  }
  const client = asObject(params.clientInfo);
  const name = client !== undefined ? asStr(client.name) : undefined;
  if (client !== undefined && name !== undefined) {
    session.clientName = name;
    session.clientVersion = asStr(client.version);
  }
}

function clientIdentity(
  method: string,
  params: Readonly<JsonObject>,
  meta: Readonly<JsonObject>,
  transport: TransportInfo,
): [string | undefined, string | undefined] {
  const candidates: unknown[] = [meta[semconv.META_CLIENT_INFO]];
  if (method === semconv.METHOD_INITIALIZE) {
    candidates.push(params.clientInfo);
  }
  for (const candidate of candidates) {
    const client = asObject(candidate);
    const name = client !== undefined ? asStr(client.name) : undefined;
    if (client !== undefined && name !== undefined) {
      return [name, asStr(client.version)];
    }
  }
  const session = transport.session;
  if (session.clientName) {
    return [session.clientName, session.clientVersion];
  }
  const userAgent = transport.http?.header("user-agent");
  if (userAgent) {
    // The first product token names the client on every request, also on
    // a protocol revision that sends clientInfo only once.
    const product = userAgent.split(" ")[0] ?? "";
    const slash = product.indexOf("/");
    const name = slash === -1 ? product : product.slice(0, slash);
    const version = slash === -1 ? undefined : product.slice(slash + 1) || undefined;
    if (name) {
      return [name, version];
    }
  }
  return [undefined, undefined];
}

function protocolVersion(
  params: Readonly<JsonObject>,
  meta: Readonly<JsonObject>,
  transport: TransportInfo,
): string | undefined {
  const fromMeta = meta[semconv.META_PROTOCOL_VERSION];
  if (typeof fromMeta === "string") {
    return fromMeta;
  }
  const header = transport.http?.header("mcp-protocol-version");
  if (header) {
    return header;
  }
  const fromParams = params.protocolVersion;
  if (typeof fromParams === "string") {
    return fromParams;
  }
  return transport.session.protocolVersion;
}

/**
 * Choose the parent: _meta, then the HTTP headers, then the ambient context.
 *
 * When _meta is the parent, the span links the transport context: the MCP
 * trace and the HTTP trace are different traces, and the link is the way
 * back.
 *
 * When the session runs in a task that a request started, the ambient
 * context is not used at all: it is the span of that first request, and
 * every later message would hang under it.
 *
 * The configured propagator reads `_meta`, whatever its keys: a deployment
 * with another propagation format must still join the client's trace.
 */
function parentOf(
  meta: Readonly<JsonObject>,
  transport: TransportInfo,
): [Context, Link[]] {
  const ambient = transport.sessionTask ? ROOT_CONTEXT : context.active();
  let httpContext: Context | undefined;
  if (transport.http && Object.keys(transport.http.headers).length > 0) {
    const candidate = propagation.extract(ROOT_CONTEXT, { ...transport.http.headers });
    if (hasValidSpan(candidate)) {
      httpContext = candidate;
    }
  }
  let metaContext: Context | undefined;
  const carrier: Record<string, string> = {};
  for (const [key, value] of Object.entries(meta)) {
    if (typeof value === "string") {
      carrier[key] = value;
    }
  }
  if (Object.keys(carrier).length > 0) {
    const candidate = propagation.extract(ROOT_CONTEXT, carrier);
    if (hasValidSpan(candidate)) {
      metaContext = candidate;
    }
  }
  if (metaContext !== undefined) {
    const links: Link[] = [];
    for (const ctx of [httpContext, ambient]) {
      if (ctx === undefined) {
        continue;
      }
      const spanContext = trace.getSpan(ctx)?.spanContext();
      if (spanContext !== undefined && isSpanContextValid(spanContext)) {
        links.push({ context: spanContext });
        break;
      }
    }
    return [metaContext, links];
  }
  if (httpContext !== undefined) {
    return [httpContext, []];
  }
  return [ambient, []];
}

export interface SendOptions {
  /**
   * Whether the message is a notification. A message without an `id` is a
   * notification, unless this says otherwise: an in-process transport has
   * no wire ids, and its requests still get a span.
   */
  notification?: boolean | undefined;
}

/** The client side of the MCP module. */
export class ClientCore extends CoreBase {
  constructor(config?: McpConfig | Settings, options: CoreOptions = {}) {
    super(config, options);
  }

  /** Start one outgoing message. `wire` of the result goes on the wire. */
  send(
    message: Readonly<JsonObject>,
    transport: TransportInfo,
    options: SendOptions = {},
  ): OutboundMessage {
    const started = now();
    const method = typeof message.method === "string" ? message.method : "";
    const params = paramsOf(message);
    const meta = metaOf(params);
    const notification = options.notification ?? isNotification(message);
    const traced = !notification || this.settings.traceNotifications;

    const toolName =
      method === semconv.METHOD_TOOLS_CALL ? asStr(params.name) : undefined;
    const promptName =
      method === semconv.METHOD_PROMPTS_GET ? asStr(params.name) : undefined;
    const session = transport.session;

    const facts: MessageFacts = {
      method,
      params,
      meta,
      toolName,
      promptName,
      intent: undefined,
      clientName: undefined,
      clientVersion: undefined,
      domain: {},
      attributes: {},
    };
    const ambient = context.active();
    let span: Span = invalidSpan();
    let ctx = ambient;
    if (traced) {
      facts.domain = this.domain.forMessage(
        {
          method,
          params,
          meta,
          toolName,
          promptName,
          clientName: undefined,
          clientVersion: undefined,
          sessionId: session.sessionId,
          headers: {},
        },
        ambient,
      );
      const attrs: Attributes = {
        ...facts.domain,
        ...this.targetAttributes(facts, transport),
      };
      this.requestIdAttr(message, attrs);
      const version =
        method === semconv.METHOD_INITIALIZE
          ? params.protocolVersion
          : session.protocolVersion;
      if (typeof version === "string") {
        attrs[semconv.MCP_PROTOCOL_VERSION] = version;
      }
      if (transport.http) {
        const [address, port] = transport.http.serverAddress();
        if (address) {
          attrs[semconv.SERVER_ADDRESS] = address;
          if (port !== undefined) {
            attrs[semconv.SERVER_PORT] = port;
          }
        }
      }
      facts.attributes = attrs;
      span = this.tracer.startSpan(
        this.spanName(facts),
        { kind: SpanKind.CLIENT, attributes: attrs },
        ambient,
      );
      ctx = trace.setSpan(ambient, span);
    }

    // The configured global propagator writes the keys, so a deployment
    // that uses another format gets that format here too. The keys the
    // propagator owns are overwritten: a stale traceparent the caller
    // copied from another message would break the trace in silence.
    // Every other key the caller set stays.
    const carrier: Record<string, string> = {};
    propagation.inject(ctx, carrier);
    const owned = new Set(propagation.fields());
    const newMeta: JsonObject = {};
    for (const [key, value] of Object.entries(meta)) {
      if (!owned.has(key)) {
        newMeta[key] = value;
      }
    }
    Object.assign(newMeta, carrier);
    const wire: JsonObject = { ...message };
    if (Object.keys(newMeta).length > 0) {
      wire.params = { ...params, _meta: newMeta };
    }
    const outbound = new OutboundMessage(this, facts, span, ctx, transport, {
      wire,
      traced,
      started,
    });
    outbound.setRequestSize(wire);
    return outbound;
  }

  learnFromReply(op: OutboundMessage, reply: Readonly<JsonObject> | undefined): void {
    if (reply === undefined) {
      return;
    }
    const result = asObject(reply.result);
    if (result === undefined) {
      return;
    }
    const session = op.transport.session;
    const method = op.facts.method;
    const version = asStr(result.protocolVersion);
    if (method === semconv.METHOD_INITIALIZE && version !== undefined) {
      session.protocolVersion = version;
    } else if (method === semconv.METHOD_TOOLS_LIST) {
      const tools = asList(result.tools);
      if (tools !== undefined) {
        session.knownTools = namesIn(tools);
      }
    } else if (method === semconv.METHOD_PROMPTS_LIST) {
      const prompts = asList(result.prompts);
      if (prompts !== undefined) {
        session.knownPrompts = namesIn(prompts);
      }
    }
  }

  recordMetrics(op: Operation, seconds: number): void {
    const session = op.transport.session;
    const attrs = metricAttributes(op.facts.attributes, {
      knownTools: session.knownTools,
      knownPrompts: session.knownPrompts,
      domain: this.domain.forMetrics(op.facts.domain),
    });
    this.instruments.clientDuration.record(seconds, attrs);
    if (op.requestSize !== undefined) {
      this.instruments.clientRequestSize.record(op.requestSize, attrs);
    }
    if (op.responseSize !== undefined) {
      this.instruments.clientResponseSize.record(op.responseSize, attrs);
    }
  }
}
