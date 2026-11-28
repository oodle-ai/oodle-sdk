// SPDX-License-Identifier: Apache-2.0
/**
 * Attach the MCP module to one server or one client by hand.
 *
 * `instrumentMcpServer(server)` takes a `McpServer` or a low-level `Server`
 * of `@modelcontextprotocol/sdk` 1.x or `@modelcontextprotocol/server` 2.x;
 * `instrumentMcpClient(client)` takes a `Client`. Both patch the class of
 * the given object once and register a core for the object; other servers
 * and clients in the process stay as they are.
 */

import type { MeterProvider, TracerProvider } from "@opentelemetry/api";
import type { McpConfig } from "./config.js";
import { ClientCore, ServerCore, ServerRegistry } from "./core.js";
import { unpatchAll } from "./hooks/common.js";
import {
  clientCoreOf,
  isRegistered,
  patchInstanceClass,
  registerClient,
  registerServer,
  resetRegistry,
  serverCoreOf,
} from "./hooks/protocol.js";

export interface InstrumentOptions {
  tracerProvider?: TracerProvider | undefined;
  meterProvider?: MeterProvider | undefined;
}

export interface InstrumentClientOptions extends InstrumentOptions {
  /**
   * The server URL for `server.address` and `server.port`, when the client
   * was built with a transport the SDK cannot read the URL from.
   */
  serverUrl?: string | undefined;
}

interface RegisteredItem {
  enabled?: boolean;
}

interface HighLevelServer {
  server?: object;
  _registeredTools?: Record<string, RegisteredItem>;
  _registeredPrompts?: Record<string, RegisteredItem>;
}

/** The low-level `Server` behind a `McpServer` (or the server itself). */
export function lowLevelServer(server: object): object {
  const inner = (server as HighLevelServer).server;
  return inner !== undefined && typeof inner === "object" ? inner : server;
}

function enabledNames(items: Record<string, RegisteredItem> | undefined): string[] {
  if (items === undefined) {
    return [];
  }
  return Object.entries(items)
    .filter(([, item]) => item?.enabled !== false)
    .map(([name]) => name);
}

/**
 * The registry of a server: the high-level class keeps its tools and
 * prompts by name, read at call time so tools registered later count. A
 * low-level server has no list; its registry learns from the listings.
 */
export function registryFor(server: object): ServerRegistry {
  const high = server as HighLevelServer;
  if (high._registeredTools === undefined && high._registeredPrompts === undefined) {
    return new ServerRegistry();
  }
  return new ServerRegistry({
    tools: () => enabledNames(high._registeredTools),
    prompts: () => enabledNames(high._registeredPrompts),
  });
}

/**
 * Trace one server. Returns the core, whose `toolSpan` is the `execute_tool`
 * helper. A second call for the same server returns the same core.
 */
export function instrumentMcpServer(
  server: object,
  config: McpConfig = {},
  options: InstrumentOptions = {},
): ServerCore {
  const target = lowLevelServer(server);
  if (isRegistered(target)) {
    const existing = serverCoreOf(target);
    if (existing !== undefined) {
      return existing;
    }
  }
  patchInstanceClass(target);
  const core = new ServerCore(config, registryFor(server), {
    tracerProvider: options.tracerProvider,
    meterProvider: options.meterProvider,
  });
  registerServer(target, core);
  return core;
}

/** Trace one client. A second call for the same client returns the same core. */
export function instrumentMcpClient(
  client: object,
  config: McpConfig = {},
  options: InstrumentClientOptions = {},
): ClientCore {
  if (isRegistered(client)) {
    const existing = clientCoreOf(client);
    if (existing !== undefined) {
      return existing;
    }
  }
  patchInstanceClass(client);
  const core = new ClientCore(config, {
    tracerProvider: options.tracerProvider,
    meterProvider: options.meterProvider,
  });
  registerClient(client, core, options.serverUrl);
  return core;
}

/** Remove every patch and forget every core. Servers keep working without spans. */
export function uninstrumentMcp(): void {
  unpatchAll();
  resetRegistry();
}
