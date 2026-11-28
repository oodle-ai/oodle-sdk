// SPDX-License-Identifier: Apache-2.0
/**
 * What every library hook shares: guarded SDK steps and prototype patching.
 *
 * The hooks sit in the library's message loop. An exception there ends the
 * session or loses a reply, so every SDK step runs through `guarded`: a
 * fault skips the span, is logged at most once per minute, and the message
 * goes through unchanged.
 */

import { describeError, Logger } from "../../core/logging.js";

const logger = new Logger("oodle_sdk.mcp");

/** The value `guarded` returns when the SDK step threw. */
export const FAILED: unique symbol = Symbol("oodle_sdk.mcp.failed");
export type Failed = typeof FAILED;

// A fault in the SDK repeats on every message. One line per minute tells
// the operator; more would hide the rest of the log.
export const FAULT_WARNING_INTERVAL_S = 60;

/** The clock the warning interval runs on; a test replaces it. */
export const faultClock = {
  now: (): number => performance.now() / 1000,
  last: undefined as number | undefined,
};

export function guarded<T>(fn: () => T): T | Failed {
  try {
    return fn();
  } catch (error) {
    const now = faultClock.now();
    if (
      faultClock.last === undefined ||
      now - faultClock.last >= FAULT_WARNING_INTERVAL_S
    ) {
      faultClock.last = now;
      logger.warn(
        `oodle_sdk.mcp skipped one message after an internal fault: ${describeError(error)}`,
      );
    }
    return FAILED;
  }
}

// -- patching ------------------------------------------------------------------------

// Each patched method keeps the original under this key, so a second patch
// finds it and an unpatch restores it.
const ORIGINAL = Symbol.for("oodle_sdk.mcp.original");

// biome-ignore lint/suspicious/noExplicitAny: a method of a library class
export type AnyFunction = (...args: any[]) => any;

interface PatchRecord {
  owner: Record<PropertyKey, unknown>;
  name: string;
  // A method the class inherits must go back to inherited on unpatch, or
  // the subclass keeps a copy that a later patch of the base cannot see.
  hadOwn: boolean;
  original: AnyFunction;
}

// One list per process, on `globalThis`: the ESM and the CommonJS build of
// this package may both load, and an unpatch from one must undo the other.
const PATCHED_KEY = Symbol.for("oodle_sdk.mcp.patched");

function patched(): PatchRecord[] {
  const slot = globalThis as unknown as Record<symbol, PatchRecord[] | undefined>;
  let list = slot[PATCHED_KEY];
  if (list === undefined) {
    list = [];
    slot[PATCHED_KEY] = list;
  }
  return list;
}

export function isPatched(owner: object, name: string): boolean {
  const current = (owner as Record<string, unknown>)[name];
  return typeof current === "function" && ORIGINAL in current;
}

/**
 * Replace `owner[name]` with `make(original)`, once.
 *
 * Returns false when there is nothing to patch: the method does not exist,
 * or it is already patched.
 */
export function patch(
  owner: object,
  name: string,
  make: (original: AnyFunction) => AnyFunction,
): boolean {
  const target = owner as Record<PropertyKey, unknown>;
  const current = target[name];
  if (typeof current !== "function" || ORIGINAL in current) {
    return false;
  }
  const original = current as AnyFunction;
  const replacement = make(original) as AnyFunction & { [ORIGINAL]?: AnyFunction };
  replacement[ORIGINAL] = original;
  patched().push({ owner: target, name, hadOwn: Object.hasOwn(target, name), original });
  target[name] = replacement;
  return true;
}

/** Restore every patched method, most recent first. */
export function unpatchAll(): void {
  for (const record of patched().reverse()) {
    const current = record.owner[record.name] as { [ORIGINAL]?: AnyFunction } | undefined;
    if (current === undefined || current[ORIGINAL] !== record.original) {
      continue;
    }
    if (record.hadOwn) {
      record.owner[record.name] = record.original;
    } else {
      delete record.owner[record.name];
    }
  }
  patched().length = 0;
}

/** The prototype in the chain of `instance` that owns `name`, if any. */
export function prototypeOwning(instance: object, name: string): object | undefined {
  let proto: object | null = Object.getPrototypeOf(instance);
  while (proto !== null && proto !== Object.prototype) {
    if (Object.hasOwn(proto, name)) {
      return proto;
    }
    proto = Object.getPrototypeOf(proto);
  }
  return undefined;
}

export function isPromiseLike(value: unknown): value is PromiseLike<unknown> {
  return (
    typeof value === "object" &&
    value !== null &&
    typeof (value as { then?: unknown }).then === "function"
  );
}
