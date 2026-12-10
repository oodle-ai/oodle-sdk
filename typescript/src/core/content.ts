// SPDX-License-Identifier: Apache-2.0
/**
 * Redaction, serialization and limits for captured content.
 *
 * Content capture is on by default, so every captured value passes here
 * before it reaches a span. The rules are in `spec/mcp/attributes.md`,
 * section 6. Both languages serialize the same way, so one fixture value
 * has one length in both.
 */

import { asList, asObject, asStr, type JsonObject } from "./jsonvalue.js";

export const DEFAULT_MAX_CONTENT_CHARS = 4000;
export const STATUS_DESCRIPTION_CHARS = 500;
export const REDACTED = "[REDACTED]";

// Normalized key suffixes that name a credential. A key matches when its
// normalized form equals or ends with one of them.
export const CREDENTIAL_KEY_SUFFIXES: readonly string[] = [
  "password",
  "passwd",
  "pwd",
  "secret",
  "token",
  "apikey",
  "accesskey",
  "secretkey",
  "privatekey",
  "authorization",
  "cookie",
  "credential",
  "credentials",
  "bearer",
];
const CREDENTIAL_VALUE = /^(Bearer|Basic) \S+/;
const KEY_NOISE = /[-_ ]/g;
const BINARY_ITEM_TYPES: ReadonlySet<string> = new Set(["image", "audio"]);

/** The length of a string in Unicode code points: the unit of every limit. */
export function charCount(text: string): number {
  let count = 0;
  for (const _ of text) {
    count += 1;
  }
  return count;
}

/** The first `limit` code points of a string. */
export function take(text: string, limit: number): string {
  // Code points, not UTF-16 units: a cut inside a surrogate pair gives
  // text that is not valid, and the other language counts code points.
  return Array.from(text).slice(0, limit).join("");
}

/** Lowercase a key and remove the separators, so `api_key` and `apiKey` meet. */
export function normalizeKey(key: string): string {
  return key.toLowerCase().replace(KEY_NOISE, "");
}

/** Redacts credential-like keys and values and binary content. */
export class Redactor {
  private readonly suffixes: readonly string[];
  private readonly keep: ReadonlySet<string>;

  constructor(extraKeys: Iterable<string> = [], keepKeys: Iterable<string> = []) {
    this.suffixes = [...CREDENTIAL_KEY_SUFFIXES, ...[...extraKeys].map(normalizeKey)];
    // The ends-with rule on "token" also hits pagination keys that a
    // person needs to debug a call. A kept key wins over the list.
    this.keep = new Set([...keepKeys].map(normalizeKey));
  }

  isCredentialKey(key: string): boolean {
    const norm = normalizeKey(key);
    if (this.keep.has(norm)) {
      return false;
    }
    return this.suffixes.some((s) => norm === s || norm.endsWith(s));
  }

  /** Give a copy of the value with secrets and binary data replaced. */
  redact(value: unknown): unknown {
    const obj = asObject(value);
    if (obj !== undefined) {
      const out: JsonObject = {};
      for (const [key, item] of Object.entries(obj)) {
        out[key] = this.isCredentialKey(key) ? REDACTED : this.redact(item);
      }
      omitBinary(obj, out);
      return out;
    }
    const items = asList(value);
    if (items !== undefined) {
      return items.map((item) => this.redact(item));
    }
    if (typeof value === "string" && CREDENTIAL_VALUE.test(value)) {
      return REDACTED;
    }
    return value;
  }
}

function omitBinary(original: JsonObject, out: JsonObject): void {
  // Encoded binary data is large and tells a reader nothing. The type and
  // the MIME type stay, so the trace still shows what was sent.
  const data = asStr(original.data);
  if (
    typeof original.type === "string" &&
    BINARY_ITEM_TYPES.has(original.type) &&
    data !== undefined
  ) {
    out.data = `[${charCount(data)} chars omitted]`;
  }
  const blob = asStr(original.blob);
  if (blob !== undefined) {
    out.blob = `[${charCount(blob)} chars omitted]`;
  }
}

/** Serialize compactly, the way both languages do. */
export function dumps(value: unknown): string {
  const text = JSON.stringify(value);
  // JSON.stringify gives undefined for a value JSON cannot hold; the other
  // language serializes such a value as text.
  return text === undefined ? String(value) : text;
}

const UTF8 = new TextEncoder();

/**
 * The size of a message in bytes: compact JSON, encoded as UTF-8.
 *
 * Measured on the whole message before any redaction or cut, so the value
 * is the same in both languages and does not depend on the content limit.
 */
export function byteSize(message: unknown): number {
  return UTF8.encode(dumps(message)).length;
}

/** Cut a string to the limit and mark the cut with the original length. */
export function cut(text: string, limit: number): string {
  const length = charCount(text);
  if (length <= limit) {
    return text;
  }
  return `${take(text, limit)}... [cut from ${length} chars]`;
}

/** Redact, serialize and cut one content value for a span attribute. */
export function contentAttribute(
  value: unknown,
  redactor: Redactor,
  limit: number,
): string {
  return cut(dumps(redactor.redact(value)), limit);
}

/** The text of the first text item in a tools/call content list, or empty. */
export function firstText(content: unknown): string {
  const items = asList(content);
  if (items === undefined) {
    return "";
  }
  for (const item of items) {
    const obj = asObject(item);
    if (obj !== undefined && obj.type === "text") {
      return asStr(obj.text) ?? "";
    }
  }
  return "";
}
