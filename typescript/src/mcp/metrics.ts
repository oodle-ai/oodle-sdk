// SPDX-License-Identifier: Apache-2.0
/** The instruments of the MCP module, created lazily on the given MeterProvider. */

import {
  type Attributes,
  type Counter,
  type Histogram,
  type Meter,
  type MeterProvider,
  metrics,
} from "@opentelemetry/api";
import * as semconv from "../core/semconv.js";
import { VERSION } from "../version.js";

export const SCOPE_NAME = "oodle_sdk.mcp";

/**
 * A random id of this process. Node has no fork that copies a running
 * process: a cluster worker loads the module again and gets its own.
 */
const PROCESS_INSTANCE_ID = globalThis.crypto.randomUUID();

/** The id of this process on the metric points (see `Identity`). */
export function processInstanceId(): string {
  return PROCESS_INSTANCE_ID;
}

/**
 * Whether the provider's resource names this process; undefined when the
 * provider does not show its resource. The OpenTelemetry SDK keeps it in a
 * private field; a field that moves or a provider of another kind gives
 * undefined, and the caller then names the process itself.
 */
export function resourceHasInstanceId(provider: unknown): boolean | undefined {
  const state = (provider as { _sharedState?: { resource?: { attributes?: unknown } } })
    ?._sharedState;
  const attributes = state?.resource?.attributes;
  if (attributes === null || typeof attributes !== "object") {
    return undefined;
  }
  return Boolean((attributes as Record<string, unknown>)[semconv.SERVICE_INSTANCE_ID]);
}

/**
 * Adds service.instance.id to each point when the resource lacks it.
 *
 * Every replica of a service exports the same resource when nothing names
 * the process. Their cumulative series then have the same identity, and the
 * backend reads the counts of one replica after the other as resets. The id
 * keeps one series for each process (spec section 5, "Process identity").
 */
class Identity {
  private needed: boolean | undefined;

  constructor(private readonly provider: MeterProvider | undefined) {}

  private needsId(): boolean {
    // Read at the first point, not at start: a host often sets the global
    // provider after it loads the instrumented code.
    this.needed ??=
      resourceHasInstanceId(this.provider ?? metrics.getMeterProvider()) !== true;
    return this.needed;
  }

  stamp(attributes: Attributes | undefined): Attributes | undefined {
    if (!this.needsId()) {
      return attributes;
    }
    if (attributes?.[semconv.SERVICE_INSTANCE_ID] !== undefined) {
      return attributes;
    }
    return { ...attributes, [semconv.SERVICE_INSTANCE_ID]: PROCESS_INSTANCE_ID };
  }
}

/** A histogram that records with the process identity. */
function stampedHistogram(histogram: Histogram, identity: Identity): Histogram {
  return {
    record: (value, attributes, context) =>
      histogram.record(value, identity.stamp(attributes), context),
  };
}

/** A counter that adds with the process identity. */
function stampedCounter(counter: Counter, identity: Identity): Counter {
  return {
    add: (value, attributes, context) =>
      counter.add(value, identity.stamp(attributes), context),
  };
}

export class Instruments {
  private readonly meter: Meter;
  private readonly identity: Identity;
  private serverDurationInstrument: Histogram | undefined;
  private clientDurationInstrument: Histogram | undefined;
  private serverSessionInstrument: Histogram | undefined;
  private clientSessionInstrument: Histogram | undefined;
  private serverRequestSizeInstrument: Histogram | undefined;
  private serverResponseSizeInstrument: Histogram | undefined;
  private clientRequestSizeInstrument: Histogram | undefined;
  private clientResponseSizeInstrument: Histogram | undefined;
  private feedbackInstrument: Counter | undefined;

  constructor(provider: MeterProvider | undefined) {
    this.meter = (provider ?? metrics.getMeterProvider()).getMeter(SCOPE_NAME, VERSION);
    this.identity = new Identity(provider);
  }

  private histogram(name: string, description: string): Histogram {
    return stampedHistogram(
      this.meter.createHistogram(name, {
        unit: "s",
        description,
        advice: { explicitBucketBoundaries: [...semconv.DURATION_BUCKETS] },
      }),
      this.identity,
    );
  }

  private sizeHistogram(name: string, description: string): Histogram {
    return stampedHistogram(
      this.meter.createHistogram(name, {
        unit: "By",
        description,
        advice: { explicitBucketBoundaries: [...semconv.SIZE_BUCKETS] },
      }),
      this.identity,
    );
  }

  get serverDuration(): Histogram {
    this.serverDurationInstrument ??= this.histogram(
      semconv.METRIC_SERVER_OPERATION_DURATION,
      "MCP request or notification duration as observed on the receiver",
    );
    return this.serverDurationInstrument;
  }

  get clientDuration(): Histogram {
    this.clientDurationInstrument ??= this.histogram(
      semconv.METRIC_CLIENT_OPERATION_DURATION,
      "MCP request or notification duration as observed on the sender",
    );
    return this.clientDurationInstrument;
  }

  get serverSession(): Histogram {
    this.serverSessionInstrument ??= this.histogram(
      semconv.METRIC_SERVER_SESSION_DURATION,
      "The duration of the MCP session as observed on the MCP server",
    );
    return this.serverSessionInstrument;
  }

  get clientSession(): Histogram {
    this.clientSessionInstrument ??= this.histogram(
      semconv.METRIC_CLIENT_SESSION_DURATION,
      "The duration of the MCP session as observed on the MCP client",
    );
    return this.clientSessionInstrument;
  }

  get serverRequestSize(): Histogram {
    this.serverRequestSizeInstrument ??= this.sizeHistogram(
      semconv.METRIC_SERVER_REQUEST_SIZE,
      "Size of the MCP request messages as observed on the receiver",
    );
    return this.serverRequestSizeInstrument;
  }

  get serverResponseSize(): Histogram {
    this.serverResponseSizeInstrument ??= this.sizeHistogram(
      semconv.METRIC_SERVER_RESPONSE_SIZE,
      "Size of the MCP reply messages as observed on the server",
    );
    return this.serverResponseSizeInstrument;
  }

  get clientRequestSize(): Histogram {
    this.clientRequestSizeInstrument ??= this.sizeHistogram(
      semconv.METRIC_CLIENT_REQUEST_SIZE,
      "Size of the MCP request messages as observed on the sender",
    );
    return this.clientRequestSizeInstrument;
  }

  get clientResponseSize(): Histogram {
    this.clientResponseSizeInstrument ??= this.sizeHistogram(
      semconv.METRIC_CLIENT_RESPONSE_SIZE,
      "Size of the MCP reply messages as observed on the client",
    );
    return this.clientResponseSizeInstrument;
  }

  get feedbackReports(): Counter {
    this.feedbackInstrument ??= stampedCounter(
      this.meter.createCounter(semconv.METRIC_GEN_AI_FEEDBACK_REPORTS, {
        unit: "{report}",
        description: "Feedback reports that agents sent",
      }),
      this.identity,
    );
    return this.feedbackInstrument;
  }
}

/**
 * How many client names a server keeps as metric values. A client chooses
 * its own name, so the names are not a known set; the first ones a process
 * sees are the coding agents that call it, and later names go to _OTHER so a
 * stream of made-up names cannot make a series for each.
 */
export const MAX_CLIENT_NAMES = 20;

/** The client names a server keeps on its metrics (spec section 10). */
export class ClientNames {
  private readonly names = new Set<string>();

  constructor(private readonly limit: number = MAX_CLIENT_NAMES) {}

  /** The name, when it is one of the first `limit` names; else _OTHER. */
  admit(name: string): string {
    if (this.names.has(name)) {
      return name;
    }
    if (this.names.size >= this.limit) {
      return semconv.OTHER;
    }
    this.names.add(name);
    return name;
  }
}

/**
 * Keep a value the server knows; replace any other with _OTHER.
 *
 * `known` is undefined when the set is not known yet (a client before its
 * first listing); then every value passes.
 */
export function guard(
  value: string | undefined,
  known: ReadonlySet<string> | undefined,
): string | undefined {
  if (value === undefined || known === undefined) {
    return value;
  }
  return known.has(value) ? value : semconv.OTHER;
}

const COPIED_KEYS: readonly string[] = [
  semconv.GEN_AI_OPERATION_NAME,
  semconv.ERROR_TYPE,
  semconv.RPC_STATUS_CODE,
  semconv.MCP_PROTOCOL_VERSION,
  semconv.NETWORK_TRANSPORT,
  semconv.NETWORK_PROTOCOL_NAME,
  semconv.NETWORK_PROTOCOL_VERSION,
  semconv.SERVER_ADDRESS,
  semconv.SERVER_PORT,
];

/** The duration-metric attributes of one message. */
export function metricAttributes(
  spanAttributes: Attributes,
  options: {
    knownTools: ReadonlySet<string> | undefined;
    knownPrompts: ReadonlySet<string> | undefined;
    domain: Attributes;
  },
): Attributes {
  const out: Attributes = {};
  const method = spanAttributes[semconv.MCP_METHOD_NAME];
  if (typeof method === "string") {
    out[semconv.MCP_METHOD_NAME] = guard(method, semconv.KNOWN_METHODS);
  }
  const tool = spanAttributes[semconv.GEN_AI_TOOL_NAME];
  if (typeof tool === "string") {
    out[semconv.GEN_AI_TOOL_NAME] = guard(tool, options.knownTools);
  }
  const prompt = spanAttributes[semconv.GEN_AI_PROMPT_NAME];
  if (typeof prompt === "string") {
    out[semconv.GEN_AI_PROMPT_NAME] = guard(prompt, options.knownPrompts);
  }
  for (const key of COPIED_KEYS) {
    if (key in spanAttributes) {
      out[key] = spanAttributes[key];
    }
  }
  Object.assign(out, options.domain);
  return out;
}
