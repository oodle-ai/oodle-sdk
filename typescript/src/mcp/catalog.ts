// SPDX-License-Identifier: Apache-2.0
/**
 * The tools a server lists, their sizes and their definitions.
 *
 * A client puts the listing in the context of its model in each session, so
 * the size of each tool is a cost in tokens also when no agent calls the
 * tool. The catalog keeps the sizes for the gauges of `spec/mcp/attributes.md`
 * section 5; `toolDefinitions` gives the value of `gen_ai.tool.definitions`.
 */

import { byteSize, dumps } from "../core/content.js";
import { asObject, asStr, type JsonObject } from "../core/jsonvalue.js";
import * as semconv from "../core/semconv.js";

/**
 * How many tools a process keeps in its catalog. The names come from the
 * server's own listing, so they are a known set; the limit stops a server
 * that makes a new tool for each caller from making a series for each.
 */
export const MAX_CATALOG_TOOLS = 1000;

/** The sizes of one tool in the listing, in bytes. */
export interface ToolSizes {
  readonly definition: number;
  readonly description: number;
  readonly inputSchema: number;
}

const UTF8 = new TextEncoder();

/** Measure one tool object of a `tools/list` result. */
export function toolSizes(tool: Readonly<JsonObject>): ToolSizes {
  const description = asStr(tool.description);
  const schema = tool.inputSchema;
  return {
    definition: byteSize(tool),
    description: description ? UTF8.encode(description).length : 0,
    inputSchema: schema === undefined || schema === null ? 0 : byteSize(schema),
  };
}

/**
 * One MCP tool in the form of `gen_ai.tool.definitions`. The conventions
 * name the schema `parameters` and give each tool a `type`; every other
 * member of the MCP tool stays as it is.
 */
export function toolDefinition(tool: Readonly<JsonObject>): JsonObject {
  const out: JsonObject = { type: semconv.TOOL_TYPE_FUNCTION };
  for (const [key, value] of Object.entries(tool)) {
    if (key === "inputSchema") {
      out.parameters = value;
    } else if (key !== "type") {
      out[key] = value;
    }
  }
  return out;
}

/** The value of `gen_ai.tool.definitions`: a JSON array of the tools. */
export function toolDefinitions(tools: Iterable<unknown>): string {
  const items: JsonObject[] = [];
  for (const tool of tools) {
    const obj = asObject(tool);
    if (obj !== undefined) {
      items.push(toolDefinition(obj));
    }
  }
  return dumps(items);
}

/**
 * The tools of the server's listings in this process, with their sizes.
 *
 * Each listing updates the tools it names. A tool that a later listing
 * leaves out stays: a server can list other tools to other callers, and
 * every tool that one caller sees is part of the server.
 */
export class ToolCatalog {
  private readonly tools = new Map<string, ToolSizes>();

  constructor(private readonly limit: number = MAX_CATALOG_TOOLS) {}

  update(tools: Iterable<unknown>): void {
    for (const tool of tools) {
      const obj = asObject(tool);
      const name = obj === undefined ? undefined : asStr(obj.name);
      if (obj === undefined || name === undefined) {
        continue;
      }
      if (this.tools.has(name) || this.tools.size < this.limit) {
        this.tools.set(name, toolSizes(obj));
      }
    }
  }

  snapshot(): ReadonlyMap<string, ToolSizes> {
    return new Map(this.tools);
  }
}
