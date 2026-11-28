// SPDX-License-Identifier: Apache-2.0
/**
 * The adapter for the `Protocol` class of the MCP TypeScript libraries.
 *
 * `@modelcontextprotocol/sdk` 1.x and `@modelcontextprotocol/server` and
 * `client` 2.x share one shape: a `Protocol` with `_onrequest`,
 * `_onnotification`, `_onresponse`, `connect` and `request`, and a transport
 * with `send`. The adapter patches those methods on the prototype of the
 * server or client class and feeds the core:
 *
 * - Server: `_onrequest` gives the request to `ServerCore.receive` and runs
 *   the library's dispatch in the context the core returns, so the handler
 *   and every span it starts sit under the server span. The reply passes
 *   through the transport's `send`, where the core records and rewrites it.
 * - Client: the transport's `send` gives each outgoing request to
 *   `ClientCore.send` and puts the core's wire form (with `_meta`) on the
 *   wire; `_onresponse` completes the span. A request that fails without a
 *   response (a timeout, a closed connection) is completed from the
 *   rejection of `request()`.
 *
 * The library runs each inbound message in the async context of the HTTP
 * request that carried it, so the ambient context is that request's own,
 * never a stale one: `sessionTask` stays false here.
 */

import { context } from "@opentelemetry/api";
import { asObject, isObject, type JsonObject } from "../../core/jsonvalue.js";
import { errorType } from "../../core/logging.js";
import * as semconv from "../../core/semconv.js";
import type { ClientCore, InboundMessage, OutboundMessage, ServerCore } from "../core.js";
import { HttpInfo, SessionState, TransportInfo } from "../message.js";
import { type AnyFunction, FAILED, guarded, isPromiseLike, patch } from "./common.js";

export type Role = "server" | "client";

/** What a transport of either library looks like to the adapter. */
export interface TransportLike {
  sessionId?: string | undefined;
  send(message: unknown, options?: unknown): Promise<void>;
  _url?: URL | string | undefined;
}

/** What a `Protocol` of either library looks like to the adapter. */
export interface ProtocolLike {
  _transport?: TransportLike | undefined;
  _requestMessageId?: number;
  _negotiatedWireCodec?: () => {
    encodeResult?: (method: string, result: unknown, serverInfo?: unknown) => unknown;
  };
  _outboundServerInfo?: () => unknown;
  _onerror?: (error: Error) => void;
}

/** Builds a core for a protocol that nobody registered (zero-code mode). */
export interface AutoMakers {
  server?: (() => ServerCore) | undefined;
  client?: (() => ClientCore) | undefined;
}

interface ProtocolState {
  session: SessionState;
  transport: TransportLike | undefined;
  started: number | undefined;
  ended: boolean;
  // The client side keeps the server URL from the transport, or from the
  // `serverUrl` option.
  http: HttpInfo | undefined;
  pendingInbound: Map<string, InboundMessage>;
  pendingOutbound: Map<string, OutboundMessage>;
}

interface Registry {
  serverCores: WeakMap<object, ServerCore>;
  clientCores: WeakMap<object, ClientCore>;
  states: WeakMap<object, ProtocolState>;
  // Keyed by prototype: the role an instance of that class takes when it is
  // not registered by hand.
  autoMakers: WeakMap<object, AutoMakers>;
}

// One registry per process, on `globalThis`: a host may load the ESM and
// the CommonJS build of this package side by side, and a server registered
// through one build must be found by the wrapper the other build installed.
const REGISTRY_KEY = Symbol.for("oodle_sdk.mcp.registry");

function freshRegistry(): Registry {
  return {
    serverCores: new WeakMap(),
    clientCores: new WeakMap(),
    states: new WeakMap(),
    autoMakers: new WeakMap(),
  };
}

function registry(): Registry {
  const slot = globalThis as unknown as Record<symbol, Registry | undefined>;
  let current = slot[REGISTRY_KEY];
  if (current === undefined) {
    current = freshRegistry();
    slot[REGISTRY_KEY] = current;
  }
  return current;
}

const SEND_WRAPPED = Symbol.for("oodle_sdk.mcp.send_wrapped");

function now(): number {
  return performance.now() / 1000;
}

function stateOf(protocol: object): ProtocolState {
  let state = registry().states.get(protocol);
  if (state === undefined) {
    state = {
      session: new SessionState(),
      transport: undefined,
      started: undefined,
      ended: false,
      http: undefined,
      pendingInbound: new Map(),
      pendingOutbound: new Map(),
    };
    registry().states.set(protocol, state);
  }
  return state;
}

function makersFor(instance: object): AutoMakers | undefined {
  let proto: object | null = Object.getPrototypeOf(instance);
  while (proto !== null && proto !== Object.prototype) {
    const makers = registry().autoMakers.get(proto);
    if (makers !== undefined) {
      return makers;
    }
    proto = Object.getPrototypeOf(proto);
  }
  return undefined;
}

export function serverCoreOf(protocol: object): ServerCore | undefined {
  const registered = registry().serverCores.get(protocol);
  if (registered !== undefined) {
    return registered;
  }
  if (registry().clientCores.has(protocol)) {
    return undefined;
  }
  const make = makersFor(protocol)?.server;
  if (make === undefined) {
    return undefined;
  }
  const core = make();
  registry().serverCores.set(protocol, core);
  return core;
}

export function clientCoreOf(protocol: object): ClientCore | undefined {
  const registered = registry().clientCores.get(protocol);
  if (registered !== undefined) {
    return registered;
  }
  if (registry().serverCores.has(protocol)) {
    return undefined;
  }
  const make = makersFor(protocol)?.client;
  if (make === undefined) {
    return undefined;
  }
  const core = make();
  registry().clientCores.set(protocol, core);
  return core;
}

export function registerServer(protocol: object, core: ServerCore): void {
  registry().serverCores.set(protocol, core);
}

export function registerClient(
  protocol: object,
  core: ClientCore,
  serverUrl: string | undefined,
): void {
  registry().clientCores.set(protocol, core);
  if (serverUrl !== undefined) {
    stateOf(protocol).http = new HttpInfo({ url: serverUrl });
  }
  const transport = (protocol as ProtocolLike)._transport;
  if (transport !== undefined) {
    // Registered after connect: the transport is already there.
    beginSession(protocol, transport);
  }
}

export function isRegistered(protocol: object): boolean {
  return registry().serverCores.has(protocol) || registry().clientCores.has(protocol);
}

export function setAutoMakers(proto: object, makers: AutoMakers): void {
  registry().autoMakers.set(proto, makers);
}

/** Forget every core and every state. The prototypes are unpatched elsewhere. */
export function resetRegistry(): void {
  // A fresh set of maps: a wrapper that is still on a transport then finds
  // no core and passes the message through.
  (globalThis as unknown as Record<symbol, Registry>)[REGISTRY_KEY] = freshRegistry();
}

// -- transport facts ---------------------------------------------------------------

/** The HTTP facts of one inbound message, from the `extra` of either library. */
export function httpInfoFromExtra(extra: unknown): HttpInfo | undefined {
  const info = asObject(extra);
  if (info === undefined) {
    return undefined;
  }
  // 1.x: `requestInfo` with a plain header map and a URL.
  const requestInfo = asObject(info.requestInfo);
  if (requestInfo !== undefined && isObject(requestInfo.headers)) {
    const headers: Record<string, string> = {};
    for (const [key, value] of Object.entries(requestInfo.headers)) {
      if (typeof value === "string") {
        headers[key.toLowerCase()] = value;
      } else if (Array.isArray(value)) {
        headers[key.toLowerCase()] = value.join(", ");
      }
    }
    return new HttpInfo({ headers, url: urlText(requestInfo.url) });
  }
  // 2.x: the web-standard Request itself.
  const request = info.request as { headers?: unknown; url?: unknown } | undefined;
  const entries = (
    request?.headers as { entries?: () => Iterable<[string, string]> } | undefined
  )?.entries;
  if (request !== undefined && typeof entries === "function") {
    const headers: Record<string, string> = {};
    for (const [key, value] of entries.call(request.headers)) {
      headers[key.toLowerCase()] = value;
    }
    return new HttpInfo({ headers, url: urlText(request.url) });
  }
  return undefined;
}

function urlText(value: unknown): string | undefined {
  if (typeof value === "string") {
    return value;
  }
  if (value instanceof URL) {
    return value.href;
  }
  return undefined;
}

function serverTransport(
  protocol: ProtocolLike,
  state: ProtocolState,
  extra: unknown,
): TransportInfo {
  const http = httpInfoFromExtra(extra);
  const sessionId = protocol._transport?.sessionId;
  if (typeof sessionId === "string" && sessionId !== "") {
    state.session.sessionId = sessionId;
  }
  if (http !== undefined && state.http === undefined) {
    state.http = http;
  }
  return new TransportInfo({
    kind: http !== undefined ? "streamable_http" : "stdio",
    http,
    session: state.session,
  });
}

function clientTransport(state: ProtocolState): TransportInfo {
  const sessionId = state.transport?.sessionId;
  if (typeof sessionId === "string" && sessionId !== "") {
    state.session.sessionId = sessionId;
  }
  return new TransportInfo({
    kind: state.http?.url ? "streamable_http" : "stdio",
    http: state.http,
    session: state.session,
  });
}

function clientHttpInfo(transport: TransportLike): HttpInfo | undefined {
  const url = urlText(transport._url);
  return url !== undefined ? new HttpInfo({ url }) : undefined;
}

// -- messages ------------------------------------------------------------------------

function isReply(message: unknown): message is JsonObject {
  return (
    isObject(message) && "id" in message && ("result" in message || "error" in message)
  );
}

function isOutgoing(message: unknown): message is JsonObject {
  return isObject(message) && typeof message.method === "string";
}

/** The answer of a feedback tool in the shape the connection's era needs. */
function shapeAnswer(
  protocol: ProtocolLike,
  method: string,
  reply: JsonObject,
): JsonObject {
  const codec = protocol._negotiatedWireCodec?.();
  const encode = codec?.encodeResult;
  if (typeof encode !== "function" || !isObject(reply.result)) {
    return reply;
  }
  try {
    const result = encode.call(
      codec,
      method,
      reply.result,
      protocol._outboundServerInfo?.(),
    );
    return { ...reply, result };
  } catch {
    return reply;
  }
}

// -- sessions ------------------------------------------------------------------------

function beginSession(protocol: object, transport: TransportLike): void {
  const state = stateOf(protocol);
  state.transport = transport;
  state.started = now();
  state.ended = false;
  if (state.http === undefined && registry().clientCores.has(protocol)) {
    state.http = clientHttpInfo(transport);
  }
  wrapTransportSend(protocol, transport);
}

function sessionAttributes(
  transport: TransportInfo,
  error: unknown,
): Record<string, string | number> {
  const attrs: Record<string, string | number> = {};
  if (transport.session.protocolVersion) {
    attrs[semconv.MCP_PROTOCOL_VERSION] = transport.session.protocolVersion;
  }
  attrs[semconv.NETWORK_TRANSPORT] = transport.networkTransport;
  if (transport.isHttp) {
    attrs[semconv.NETWORK_PROTOCOL_NAME] = semconv.PROTOCOL_HTTP;
  }
  if (error !== undefined) {
    attrs[semconv.ERROR_TYPE] = errorType(error);
  }
  return attrs;
}

function endSession(protocol: ProtocolLike, error: unknown): void {
  const state = registry().states.get(protocol);
  if (state === undefined || state.started === undefined || state.ended) {
    return;
  }
  state.ended = true;
  const seconds = now() - state.started;
  const server = registry().serverCores.get(protocol);
  if (server !== undefined) {
    const sessionId = state.transport?.sessionId;
    if (typeof sessionId === "string" && sessionId !== "") {
      state.session.sessionId = sessionId;
    }
    const transport = new TransportInfo({
      kind: state.http !== undefined ? "streamable_http" : "stdio",
      http: state.http,
      session: state.session,
    });
    // A stateless HTTP server has no session: each request is its own
    // connection, and a duration there would only repeat the request
    // duration.
    if (transport.isHttp && !state.session.sessionId) {
      return;
    }
    server.instruments.serverSession.record(seconds, sessionAttributes(transport, error));
    return;
  }
  const client = registry().clientCores.get(protocol);
  if (client !== undefined) {
    const transport = clientTransport(state);
    const attrs = sessionAttributes(transport, error);
    if (transport.http) {
      const [address, port] = transport.http.serverAddress();
      if (address) {
        attrs[semconv.SERVER_ADDRESS] = address;
        if (port !== undefined) {
          attrs[semconv.SERVER_PORT] = port;
        }
      }
    }
    client.instruments.clientSession.record(seconds, attrs);
  }
}

// -- the transport's send ------------------------------------------------------------

function wrapTransportSend(protocol: object, transport: TransportLike): void {
  const marked = transport as TransportLike & { [SEND_WRAPPED]?: boolean };
  if (marked[SEND_WRAPPED] || typeof transport.send !== "function") {
    return;
  }
  marked[SEND_WRAPPED] = true;
  const original = transport.send;
  transport.send = function send(
    this: TransportLike,
    message: unknown,
    options?: unknown,
  ) {
    const state = registry().states.get(protocol);
    if (state === undefined) {
      return original.call(this, message, options);
    }
    if (isReply(message) && registry().serverCores.has(protocol)) {
      return original.call(this, serverReply(state, message), options);
    }
    if (isOutgoing(message)) {
      const core = clientCoreOf(protocol);
      if (core !== undefined) {
        return clientSend(core, state, message, (wire) =>
          original.call(this, wire, options),
        );
      }
    }
    return original.call(this, message, options);
  };
}

function serverReply(state: ProtocolState, message: JsonObject): unknown {
  const inbound = state.pendingInbound.get(String(message.id));
  if (inbound === undefined) {
    return message;
  }
  state.pendingInbound.delete(String(message.id));
  const rewritten = guarded(() => inbound.complete(message));
  return rewritten === FAILED || rewritten === undefined ? message : rewritten;
}

function clientSend(
  core: ClientCore,
  state: ProtocolState,
  message: JsonObject,
  send: (wire: unknown) => Promise<void>,
): Promise<void> {
  const outbound = guarded(() => core.send(message, clientTransport(state)));
  if (outbound === FAILED) {
    return send(message);
  }
  const isRequest = "id" in message && message.id !== undefined;
  if (isRequest) {
    const key = String(message.id);
    state.pendingOutbound.set(key, outbound);
    return send(outbound.wire).then(undefined, (error: unknown) => {
      if (state.pendingOutbound.delete(key)) {
        guarded(() => outbound.fail(error));
      }
      throw error;
    });
  }
  // A notification has no reply: its span ends when the transport took it.
  return send(outbound.wire).then(
    () => {
      guarded(() => outbound.complete(undefined));
    },
    (error: unknown) => {
      guarded(() => outbound.fail(error));
      throw error;
    },
  );
}

// -- the protocol methods ----------------------------------------------------------

function makeOnRequest(original: AnyFunction): AnyFunction {
  return function _onrequest(this: ProtocolLike, request: unknown, extra: unknown) {
    const core = serverCoreOf(this);
    if (core === undefined || !isObject(request)) {
      return original.call(this, request, extra);
    }
    const state = stateOf(this);
    if (this._transport !== undefined) {
      wrapTransportSend(this, this._transport);
    }
    const inbound = guarded(() =>
      core.receive(request, serverTransport(this, state, extra)),
    );
    if (inbound === FAILED || !inbound.traced) {
      return original.call(this, request, extra);
    }
    const key = String(request.id);
    if (inbound.dispatch === undefined) {
      // The core answered a feedback tool itself; no handler runs. The
      // answer skips the library's encoder, so it takes the shape of the
      // connection's era here.
      const answer = guarded(() => inbound.complete(undefined));
      const transport = this._transport;
      if (answer === FAILED || answer === undefined || transport === undefined) {
        return undefined;
      }
      const method = typeof request.method === "string" ? request.method : "";
      transport
        .send(shapeAnswer(this, method, answer))
        .catch((error: unknown) =>
          this._onerror?.(new Error(`Failed to send a feedback reply: ${String(error)}`)),
        );
      return undefined;
    }
    state.pendingInbound.set(key, inbound);
    const dispatch = inbound.dispatch;
    return context.with(inbound.context, () => original.call(this, dispatch, extra));
  };
}

function makeOnNotification(original: AnyFunction): AnyFunction {
  return function _onnotification(
    this: ProtocolLike,
    notification: unknown,
    extra: unknown,
  ) {
    const core = serverCoreOf(this);
    if (
      core === undefined ||
      !core.settings.traceNotifications ||
      !isObject(notification)
    ) {
      return original.call(this, notification, extra);
    }
    const state = stateOf(this);
    const inbound = guarded(() =>
      core.receive(notification, serverTransport(this, state, extra)),
    );
    if (inbound === FAILED || !inbound.traced) {
      return original.call(this, notification, extra);
    }
    // The library runs the notification handler in a promise it does not
    // return, so the span covers the dispatch, not the handler.
    try {
      return context.with(inbound.context, () =>
        original.call(this, inbound.dispatch ?? notification, extra),
      );
    } catch (error) {
      guarded(() => inbound.fail(error));
      throw error;
    } finally {
      guarded(() => inbound.complete(undefined));
    }
  };
}

function makeOnResponse(original: AnyFunction): AnyFunction {
  return function _onresponse(this: ProtocolLike, response: unknown) {
    const state = registry().states.get(this);
    if (state !== undefined && isReply(response)) {
      const key = String(response.id);
      const outbound = state.pendingOutbound.get(key);
      if (outbound !== undefined) {
        state.pendingOutbound.delete(key);
        guarded(() => outbound.complete(response));
      }
    }
    return original.call(this, response);
  };
}

function makeRequest(original: AnyFunction): AnyFunction {
  return function request(this: ProtocolLike, ...args: unknown[]) {
    const before = this._requestMessageId;
    const result = original.apply(this, args);
    if (
      !registry().clientCores.has(this) ||
      typeof before !== "number" ||
      !isPromiseLike(result)
    ) {
      return result;
    }
    // The library allocates the id of this request synchronously, so the
    // value before the call is the id on the wire. A request that fails
    // without a response (a timeout, a closed connection) ends its span
    // here.
    const state = stateOf(this);
    const key = String(before);
    return (result as Promise<unknown>).then(undefined, (error: unknown) => {
      const outbound = state.pendingOutbound.get(key);
      if (outbound !== undefined) {
        state.pendingOutbound.delete(key);
        guarded(() => outbound.fail(error));
      }
      throw error;
    });
  };
}

function makeConnect(original: AnyFunction): AnyFunction {
  return function connect(
    this: ProtocolLike,
    transport: TransportLike,
    ...rest: unknown[]
  ) {
    // Creating the core here, before the first message, starts the session
    // clock for a protocol that nobody registered by hand.
    if (
      (serverCoreOf(this) !== undefined || clientCoreOf(this) !== undefined) &&
      transport !== undefined &&
      transport !== null
    ) {
      beginSession(this, transport);
    }
    return original.call(this, transport, ...rest);
  };
}

function makeOnClose(original: AnyFunction): AnyFunction {
  return function _onclose(this: ProtocolLike, ...args: unknown[]) {
    const state = registry().states.get(this);
    if (state !== undefined) {
      for (const outbound of state.pendingOutbound.values()) {
        guarded(() => outbound.fail(new Error("Connection closed")));
      }
      state.pendingOutbound.clear();
      guarded(() => endSession(this, undefined));
    }
    return original.apply(this, args);
  };
}

/**
 * Patch the five methods on one prototype. Idempotent: a prototype that is
 * patched stays patched once.
 */
export function patchPrototype(proto: object): void {
  patch(proto, "_onrequest", makeOnRequest);
  patch(proto, "_onnotification", makeOnNotification);
  patch(proto, "_onresponse", makeOnResponse);
  patch(proto, "request", makeRequest);
  patch(proto, "connect", makeConnect);
  patch(proto, "_onclose", makeOnClose);
}

/** The prototype of the class an instance belongs to, patched. */
export function patchInstanceClass(instance: object): void {
  const proto = Object.getPrototypeOf(instance) as object | null;
  if (proto !== null && proto !== Object.prototype) {
    patchPrototype(proto);
  }
}
