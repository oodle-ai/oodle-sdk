// SPDX-License-Identifier: Apache-2.0
/**
 * Domain attributes: values the host application adds to the SDK's data.
 *
 * The SDK names none of them. The rules are in `spec/mcp/attributes.md`,
 * section 9: a provider never fails the call, a value must be an attribute
 * type, and a domain key never replaces a name the SDK sets.
 */

import {
  type Attributes,
  type AttributeValue,
  type Context,
  propagation,
} from "@opentelemetry/api";
import { isObject, typeName } from "../core/jsonvalue.js";
import { describeError, Logger } from "../core/logging.js";
import * as semconv from "../core/semconv.js";
import type { Settings } from "./config.js";
import type { ProviderRequest } from "./message.js";

const logger = new Logger("oodle_sdk.mcp");

// A provider failure repeats on every message. One line per minute tells
// the operator, and more would hide the rest of the log.
export const PROVIDER_WARNING_INTERVAL_S = 60.0;

/** The clock the warning interval runs on; a test replaces it. */
export const clock = {
  now: (): number => performance.now() / 1000,
};

function isScalar(value: unknown): boolean {
  return (
    typeof value === "string" || typeof value === "boolean" || typeof value === "number"
  );
}

export function isAttributeValue(value: unknown): value is AttributeValue {
  if (isScalar(value)) {
    return true;
  }
  if (!Array.isArray(value)) {
    return false;
  }
  if (value.length === 0) {
    // An empty list is a valid attribute value.
    return true;
  }
  // A homogeneous list only.
  const kind = typeof value[0];
  if (kind !== "string" && kind !== "boolean" && kind !== "number") {
    return false;
  }
  return value.every((item) => typeof item === kind);
}

/** Resolves the domain attributes of one server or client. */
export class DomainAttributes {
  private readonly ignoredKeysWarned = new Set<string>();
  // undefined means "never warned". A zero start would hide the first
  // warning on a host whose clock is still inside the interval.
  private lastProviderWarning: number | undefined;
  private readonly staticValues: Attributes;

  constructor(private readonly settings: Settings) {
    this.staticValues = this.clean(settings.attributes, "attributes");
  }

  /** The domain attributes of one message, in precedence order. */
  forMessage(request: ProviderRequest, context: Context): Attributes {
    const values: Attributes = { ...this.staticValues };
    const baggage = propagation.getBaggage(context);
    for (const key of this.settings.baggageAttributes) {
      const item = baggage?.getEntry(key)?.value;
      if (item !== undefined) {
        values[key] = item;
      }
    }
    const provider = this.settings.attributesProvider;
    if (provider !== undefined) {
      Object.assign(values, this.fromProvider(provider, request));
    }
    return values;
  }

  /** Only the keys the host allowed on metrics: each value is a series. */
  forMetrics(values: Attributes): Attributes {
    const out: Attributes = {};
    for (const [key, value] of Object.entries(values)) {
      if (this.settings.metricAttributes.has(key)) {
        out[key] = value;
      }
    }
    return out;
  }

  private fromProvider(
    provider: (request: ProviderRequest) => unknown,
    request: ProviderRequest,
  ): Attributes {
    let result: unknown;
    try {
      result = provider(request);
    } catch (error) {
      this.warnProvider(`attributes_provider failed: ${describeError(error)}`);
      return {};
    }
    if (typeof (result as { then?: unknown } | null)?.then === "function") {
      // An `async` provider compiles in a loosely typed host; its Promise
      // would pass as an empty mapping and the span would lose the
      // attributes in silence.
      this.warnProvider(
        "attributes_provider failed: returned a Promise; the provider must be synchronous",
      );
      return {};
    }
    if (!isObject(result)) {
      this.warnProvider(
        `attributes_provider failed: returned ${typeName(result)}, not a mapping`,
      );
      return {};
    }
    return this.clean(result, "attributes_provider");
  }

  private clean(values: Record<string, unknown>, source: string): Attributes {
    const out: Attributes = {};
    for (const [key, value] of Object.entries(values)) {
      if (semconv.SDK_SPAN_ATTRIBUTES.has(key)) {
        this.warnIgnored(key);
        continue;
      }
      if (!isAttributeValue(value)) {
        this.warnProvider(
          `${source}: value of '${key}' is not an attribute type (${typeName(value)}); dropped`,
        );
        continue;
      }
      out[key] = value;
    }
    return out;
  }

  private warnIgnored(key: string): void {
    if (this.ignoredKeysWarned.has(key)) {
      return;
    }
    this.ignoredKeysWarned.add(key);
    logger.warn(`domain attribute ignored: ${key} is set by the SDK`);
  }

  private warnProvider(text: string): void {
    const now = clock.now();
    const last = this.lastProviderWarning;
    if (last !== undefined && now - last < PROVIDER_WARNING_INTERVAL_S) {
      return;
    }
    this.lastProviderWarning = now;
    logger.warn(text);
  }
}
