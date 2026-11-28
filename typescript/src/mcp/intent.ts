// SPDX-License-Identifier: Apache-2.0
/**
 * The intent argument: into the tool schemas, out of the call arguments.
 *
 * The contract is `spec/mcp/intent.md`.
 */

import { dumps } from "../core/content.js";
import { asObject, asStr, type JsonObject } from "../core/jsonvalue.js";
import type { IntentSettings } from "./config.js";

export class Intent {
  private readonly excluded: ReadonlySet<string>;

  constructor(
    private readonly config: IntentSettings,
    alwaysExcluded: Iterable<string>,
  ) {
    this.excluded = new Set([...config.excludeTools, ...alwaysExcluded]);
  }

  get enabled(): boolean {
    return this.config.enabled;
  }

  appliesTo(toolName: string | undefined): boolean {
    return this.config.enabled && toolName !== undefined && !this.excluded.has(toolName);
  }

  /** Add the optional property to each tool schema in a tools/list result. */
  addToListing(tools: unknown[]): unknown[] {
    if (!this.config.enabled) {
      return tools;
    }
    const out: unknown[] = [];
    for (const tool of tools) {
      const obj = asObject(tool);
      if (obj === undefined || !this.appliesTo(asStr(obj.name))) {
        out.push(tool);
        continue;
      }
      const schema = asObject(obj.inputSchema) ?? { type: "object" };
      const properties = asObject(schema.properties) ?? {};
      if (this.config.property in properties) {
        out.push(tool);
        continue;
      }
      // Last, so the model reads the tool's own arguments first.
      properties[this.config.property] = {
        type: "string",
        description: this.config.description,
      };
      schema.properties = properties;
      out.push({ ...obj, inputSchema: schema });
    }
    return out;
  }

  /** Remove the intent from the arguments, in place, and give it. */
  take(toolName: string | undefined, args: JsonObject): string | undefined {
    if (!this.appliesTo(toolName)) {
      return undefined;
    }
    const prop = this.config.property;
    if (prop in args) {
      const value = args[prop];
      delete args[prop];
      // A non-string intent must not fail the call; keep what the agent
      // sent, as text.
      return typeof value === "string" ? value : dumps(value);
    }
    return this.fromJsonArguments(args);
  }

  private fromJsonArguments(args: JsonObject): string | undefined {
    const prop = this.config.property;
    const marker = `"${prop}"`;
    for (const name of this.config.recoverFromJsonArgs) {
      const value = asStr(args[name]);
      if (value === undefined || !value.includes(marker)) {
        continue;
      }
      let parsed: JsonObject | undefined;
      try {
        parsed = asObject(JSON.parse(value));
      } catch {
        continue;
      }
      if (parsed === undefined) {
        continue;
      }
      const intent = asStr(parsed[prop]);
      if (intent !== undefined) {
        delete parsed[prop];
        args[name] = dumps(parsed);
        return intent;
      }
    }
    return undefined;
  }
}
