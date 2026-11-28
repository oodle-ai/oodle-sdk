// SPDX-License-Identifier: Apache-2.0
/**
 * Zero-code mode: an `InstrumentationBase` that patches the MCP libraries
 * as they load, for `registerInstrumentations` and `NodeSDK`.
 *
 * Every `Server` and `Client` the process creates after that gets a core
 * built from the instrumentation's configuration. A server that
 * `instrumentMcpServer` registered by hand keeps its own core.
 */

import { readFileSync } from "node:fs";
import { join } from "node:path";
import type { MeterProvider, TracerProvider } from "@opentelemetry/api";
import {
  InstrumentationBase,
  type InstrumentationConfig,
  InstrumentationNodeModuleDefinition,
  InstrumentationNodeModuleFile,
} from "@opentelemetry/instrumentation";
import { Hook as RequireHook } from "require-in-the-middle";
import { VERSION } from "../version.js";
import type { McpConfig } from "./config.js";
import { ClientCore, ServerCore } from "./core.js";
import { unpatchAll } from "./hooks/common.js";
import { patchPrototype, resetRegistry, setAutoMakers } from "./hooks/protocol.js";

export const INSTRUMENTATION_NAME = "@oodle-ai/sdk/mcp";

export interface McpInstrumentationConfig extends InstrumentationConfig {
  /** The options of the MCP module, for every server and client. */
  mcp?: McpConfig | undefined;
}

// The lowest 1.x release whose request handlers receive the HTTP request
// facts (`requestInfo`); the hook points are the same from there on.
export const LOWEST_SDK_V1 = "1.13.0";
const LOWEST_SDK_V1_MINOR = 13;

// The 1.x files that export `Server` and `Client`, as the ESM loader hook
// names them (the full path) and as `require-in-the-middle` names a file
// inside a package (without the extension and without a final `index`).
const V1_SIDES = ["server", "client"];
const V1_ESM_FILES = V1_SIDES.map(
  (side) => `@modelcontextprotocol/sdk/dist/esm/${side}/index.js`,
);
const V1_CJS_FILES = V1_SIDES.map((side) => `@modelcontextprotocol/sdk/dist/cjs/${side}`);

/** True for a 1.x version the hooks support. */
export function isSupportedV1(version: string): boolean {
  const [major, minor] = version.split(".").map((part) => Number.parseInt(part, 10));
  return major === 1 && minor !== undefined && minor >= LOWEST_SDK_V1_MINOR;
}

function packageVersion(baseDir: string | undefined): string | undefined {
  if (baseDir === undefined) {
    return undefined;
  }
  try {
    const parsed: unknown = JSON.parse(
      readFileSync(join(baseDir, "package.json"), "utf8"),
    );
    const version = (parsed as { version?: unknown }).version;
    return typeof version === "string" ? version : undefined;
  } catch {
    return undefined;
  }
}

interface ModuleWithClasses {
  Server?: { prototype: object };
  Client?: { prototype: object };
  McpServer?: { prototype: object };
}

export class OodleMcpInstrumentation extends InstrumentationBase<McpInstrumentationConfig> {
  private tracerProviderRef: TracerProvider | undefined;
  private meterProviderRef: MeterProvider | undefined;
  // `declare`: the base constructor calls `enable()`, which sets this field
  // before a class field initializer could reset it to undefined.
  declare private v1RequireHook: RequireHook | undefined;

  constructor(config: McpInstrumentationConfig = {}) {
    super(INSTRUMENTATION_NAME, VERSION, config);
  }

  override enable(): void {
    super.enable();
    if (this.v1RequireHook !== undefined) {
      return;
    }
    // `@modelcontextprotocol/sdk` 1.x has no package root export, so the
    // shared `require` hook of the instrumentation base cannot resolve it
    // and skips every file of it. This hook names the two files by their
    // path in the package, which needs no root.
    this.v1RequireHook = new RequireHook(
      V1_CJS_FILES,
      { internals: true },
      (exports, _name, baseDir) => {
        const version = packageVersion(baseDir);
        if (version !== undefined && isSupportedV1(version)) {
          this.patchModule(exports);
        }
        return exports;
      },
    );
  }

  override disable(): void {
    super.disable();
    this.v1RequireHook?.unhook();
    this.v1RequireHook = undefined;
    this.unpatchModule();
  }

  override setTracerProvider(tracerProvider: TracerProvider): void {
    super.setTracerProvider(tracerProvider);
    this.tracerProviderRef = tracerProvider;
  }

  override setMeterProvider(meterProvider: MeterProvider): void {
    super.setMeterProvider(meterProvider);
    this.meterProviderRef = meterProvider;
  }

  private providers() {
    return {
      tracerProvider: this.tracerProviderRef,
      meterProvider: this.meterProviderRef,
    };
  }

  /** Patch the classes a loaded module exports. Public so that a host can call it on a module it imported itself. */
  patchModule(moduleExports: unknown): unknown {
    const mod = moduleExports as ModuleWithClasses;
    const server = mod.Server?.prototype;
    if (server !== undefined) {
      patchPrototype(server);
      setAutoMakers(server, {
        server: () => new ServerCore(this.getConfig().mcp, undefined, this.providers()),
      });
    }
    const client = mod.Client?.prototype;
    if (client !== undefined) {
      patchPrototype(client);
      setAutoMakers(client, {
        client: () => new ClientCore(this.getConfig().mcp, this.providers()),
      });
    }
    return moduleExports;
  }

  private unpatchModule(): void {
    unpatchAll();
    resetRegistry();
  }

  protected init() {
    const patchFn = (moduleExports: unknown) => this.patchModule(moduleExports);
    const unpatchFn = () => this.unpatchModule();
    const v1Files = V1_ESM_FILES.map(
      (file) =>
        new InstrumentationNodeModuleFile(
          file,
          [`>=${LOWEST_SDK_V1} <2`],
          patchFn,
          unpatchFn,
        ),
    );
    return [
      // 1.x exports the classes from files under dist, not from the package
      // root. The ESM loader hook finds these files; `enable()` adds the
      // `require` hook for the CommonJS build.
      new InstrumentationNodeModuleDefinition(
        "@modelcontextprotocol/sdk",
        [`>=${LOWEST_SDK_V1} <2`],
        undefined,
        undefined,
        v1Files,
      ),
      new InstrumentationNodeModuleDefinition(
        "@modelcontextprotocol/server",
        [">=2.0.0 <3"],
        patchFn,
        unpatchFn,
      ),
      new InstrumentationNodeModuleDefinition(
        "@modelcontextprotocol/client",
        [">=2.0.0 <3"],
        patchFn,
        unpatchFn,
      ),
    ];
  }
}
