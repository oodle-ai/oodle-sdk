// SPDX-License-Identifier: Apache-2.0
/**
 * Typed views of untyped JSON values.
 *
 * A JSON-RPC message is `unknown` all the way down. These helpers give each
 * read a type, so the compiler can check the code that uses the value.
 */

export type JsonObject = Record<string, unknown>;

/** The value as a JSON object (a shallow copy), or undefined when it is not one. */
export function asObject(value: unknown): JsonObject | undefined {
  if (typeof value === "object" && value !== null && !Array.isArray(value)) {
    return { ...(value as JsonObject) };
  }
  return undefined;
}

/** The value as a JSON array (a shallow copy), or undefined when it is not one. */
export function asList(value: unknown): unknown[] | undefined {
  return Array.isArray(value) ? [...value] : undefined;
}

export function asStr(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined;
}

export function isObject(value: unknown): value is JsonObject {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** A short name for the type of a value, for log lines. */
export function typeName(value: unknown): string {
  if (value === null) {
    return "null";
  }
  if (Array.isArray(value)) {
    return "array";
  }
  return typeof value;
}
