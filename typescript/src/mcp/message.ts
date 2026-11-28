// SPDX-License-Identifier: Apache-2.0
/**
 * Transport facts, session state and the view a provider gets of a message.
 *
 * The library hooks build these from the MCP library they wrap; the core
 * reads them and never touches the library. That split keeps the core pure,
 * so the golden fixtures can drive it without a live library.
 */

import { asObject, type JsonObject } from "../core/jsonvalue.js";
import * as semconv from "../core/semconv.js";

export type TransportKind = "stdio" | "streamable_http";

/**
 * What one MCP session remembers between messages.
 *
 * A client on a protocol revision before 2026-07-28 names itself only in
 * `initialize`. The session keeps that name, so every later span on stdio
 * and on a stateful HTTP session still names the client.
 */
export class SessionState {
  sessionId: string | undefined;
  protocolVersion: string | undefined;
  clientName: string | undefined;
  clientVersion: string | undefined;
  // The client side remembers the listings, so the cardinality guard knows
  // which tool and prompt names the server has.
  knownTools: Set<string> | undefined;
  knownPrompts: Set<string> | undefined;

  constructor(init: { sessionId?: string | undefined } = {}) {
    this.sessionId = init.sessionId;
  }
}

export interface HttpInfoInit {
  headers?: Record<string, string>;
  httpVersion?: string | undefined;
  url?: string | undefined;
  peerAddress?: string | undefined;
}

/** The HTTP request (server side) or the server URL (client side). */
export class HttpInfo {
  readonly headers: Readonly<Record<string, string>>;
  readonly httpVersion: string | undefined;
  readonly url: string | undefined;
  // Server side: the address of the connection peer, when the transport
  // gives it. It is the client only when no proxy sits in between.
  readonly peerAddress: string | undefined;

  constructor(init: HttpInfoInit = {}) {
    this.headers = { ...(init.headers ?? {}) };
    this.httpVersion = init.httpVersion;
    this.url = init.url;
    this.peerAddress = init.peerAddress;
  }

  header(name: string): string | undefined {
    const wanted = name.toLowerCase();
    for (const [key, value] of Object.entries(this.headers)) {
      if (key.toLowerCase() === wanted) {
        return value;
      }
    }
    return undefined;
  }

  /** The client behind any proxy: XFF, then Forwarded, then the peer. */
  clientAddress(): string | undefined {
    const forwardedFor = this.header("x-forwarded-for");
    if (forwardedFor) {
      const first = (forwardedFor.split(",", 1)[0] ?? "").trim();
      if (first) {
        return first;
      }
    }
    const forwarded = this.header("forwarded");
    if (forwarded) {
      const address = forwardedForNode(forwarded);
      if (address) {
        return address;
      }
    }
    return this.peerAddress || undefined;
  }

  serverAddress(): [string | undefined, number | undefined] {
    if (!this.url) {
      return [undefined, undefined];
    }
    let parsed: URL;
    try {
      parsed = new URL(this.url);
    } catch {
      return [undefined, undefined];
    }
    let host: string | undefined = parsed.hostname || undefined;
    if (host?.startsWith("[") && host.endsWith("]")) {
      host = host.slice(1, -1);
    }
    let port: number | undefined = parsed.port
      ? Number.parseInt(parsed.port, 10)
      : undefined;
    if (
      port === undefined &&
      (parsed.protocol === "http:" || parsed.protocol === "https:")
    ) {
      port = parsed.protocol === "https:" ? 443 : 80;
    }
    return [host, port];
  }
}

export interface TransportInfoInit {
  kind: TransportKind;
  http?: HttpInfo | undefined;
  session?: SessionState | undefined;
  sessionTask?: boolean | undefined;
}

/** The transport one message arrived on, or goes out on. */
export class TransportInfo {
  readonly kind: TransportKind;
  readonly http: HttpInfo | undefined;
  readonly session: SessionState;
  // True when the server handles every message of the session in one task
  // that the first request started (a stateful streamable HTTP session, an
  // SSE session). The ambient context of that task belongs to the first
  // request, so the core must not read it. The adapter knows this when it
  // builds the session; the core cannot see it from a message alone.
  readonly sessionTask: boolean;

  constructor(init: TransportInfoInit) {
    this.kind = init.kind;
    this.http = init.http;
    this.session = init.session ?? new SessionState();
    this.sessionTask = init.sessionTask ?? false;
  }

  get isHttp(): boolean {
    return this.kind !== "stdio";
  }

  get networkTransport(): string {
    return this.isHttp ? semconv.TRANSPORT_TCP : semconv.TRANSPORT_PIPE;
  }
}

/**
 * What `attributesProvider` sees for one message.
 *
 * `params` has the intent value already removed. `headers` is empty on
 * stdio and on the client side.
 */
export interface ProviderRequest {
  method: string;
  params: Readonly<JsonObject>;
  meta: Readonly<JsonObject>;
  toolName: string | undefined;
  promptName: string | undefined;
  clientName: string | undefined;
  clientVersion: string | undefined;
  sessionId: string | undefined;
  headers: Readonly<Record<string, string>>;
}

const FORWARDED_FOR = /(?:^|[;,]\s*)for=("?)([^;,"]+)\1/i;

/** The first `for=` node of a Forwarded header, without its port. */
function forwardedForNode(value: string): string | undefined {
  const match = FORWARDED_FOR.exec(value);
  if (match === null) {
    return undefined;
  }
  const node = (match[2] ?? "").trim();
  if (node.startsWith("[")) {
    // An IPv6 node is bracketed; the port follows the closing bracket.
    const end = node.indexOf("]");
    return end > 0 ? node.slice(1, end) : undefined;
  }
  const colon = node.lastIndexOf(":");
  if (colon === -1) {
    return node;
  }
  return node.slice(0, colon) || node;
}

export function paramsOf(message: Readonly<JsonObject>): JsonObject {
  return asObject(message.params) ?? {};
}

export function metaOf(params: Readonly<JsonObject>): JsonObject {
  return asObject(params._meta) ?? {};
}

export function isNotification(message: Readonly<JsonObject>): boolean {
  // JSON-RPC: a request without an id member is a notification. An id of
  // null is a request; the conventions only ask not to record that id.
  return !("id" in message);
}

export function requestId(message: Readonly<JsonObject>): string | undefined {
  const value = message.id;
  return value === undefined || value === null ? undefined : String(value);
}
