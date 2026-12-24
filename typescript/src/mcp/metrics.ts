// SPDX-License-Identifier: Apache-2.0
/** The instruments of the MCP module, created lazily on the given MeterProvider. */

import { hostname } from "node:os";
import {
  type Attributes,
  type Counter,
  type Histogram,
  type Meter,
  type MeterProvider,
  metrics,
  type ObservableResult,
} from "@opentelemetry/api";
import * as semconv from "../core/semconv.js";
import { VERSION } from "../version.js";
import type { ToolCatalog, ToolSizes } from "./catalog.js";

export const SCOPE_NAME = "oodle_sdk.mcp";

/**
 * The resource attributes of the provider; undefined when the provider does
 * not show its resource. The OpenTelemetry SDK keeps it in a private field;
 * a field that moves or a provider of another kind gives undefined, and the
 * caller then names the process itself.
 */
export function resourceAttributes(
  provider: unknown,
): Record<string, unknown> | undefined {
  const state = (provider as { _sharedState?: { resource?: { attributes?: unknown } } })
    ?._sharedState;
  const attributes = state?.resource?.attributes;
  if (attributes === null || typeof attributes !== "object") {
    return undefined;
  }
  return attributes as Record<string, unknown>;
}

const UNKNOWN_HOST = "unknown";

/**
 * The name of the pod or machine that runs this process. The pod name from
 * the resource comes first, with the container name when the resource has
 * one, because a pod can run more than one container. Without it, the
 * hostname: Kubernetes sets the hostname of a container to its pod name, so
 * the value is the pod name there and the machine name elsewhere.
 */
export function hostName(resource: Record<string, unknown> | undefined): string {
  const pod = resource?.[semconv.K8S_POD_NAME];
  if (typeof pod === "string" && pod !== "") {
    const container = resource?.[semconv.K8S_CONTAINER_NAME];
    return typeof container === "string" && container !== ""
      ? `${pod}/${container}`
      : pod;
  }
  return hostname() || UNKNOWN_HOST;
}

/**
 * The id of this process on the metric points: `host:pid`. The pid tells
 * the workers of a Node cluster apart: they share the pod name, and the SDK
 * cannot tell a single-process server from one with workers.
 */
export function processInstanceId(host: string): string {
  return `${host}:${process.pid}`;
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
  /** The host to stamp; "" when the resource names the process. */
  private host: string | undefined;

  constructor(private readonly provider: MeterProvider | undefined) {}

  private hostOrNone(): string | undefined {
    if (this.host === undefined) {
      // Read at the first point, not at start: a host often sets the global
      // provider after it loads the instrumented code.
      const resource = resourceAttributes(this.provider ?? metrics.getMeterProvider());
      this.host = resource?.[semconv.SERVICE_INSTANCE_ID] ? "" : hostName(resource);
    }
    return this.host === "" ? undefined : this.host;
  }

  stamp(attributes: Attributes | undefined): Attributes | undefined {
    const host = this.hostOrNone();
    if (host === undefined) {
      return attributes;
    }
    if (attributes?.[semconv.SERVICE_INSTANCE_ID] !== undefined) {
      return attributes;
    }
    return { ...attributes, [semconv.SERVICE_INSTANCE_ID]: processInstanceId(host) };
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

/**
 * The three tool-size gauges of one meter, for every catalog on it.
 *
 * One meter gets one set of gauges, whatever the number of server cores in
 * the process: two cores that each made the gauges would export two points
 * for one series. A point holds the largest size that a catalog has for the
 * tool.
 */
class CatalogGauges {
  private readonly catalogs = new Set<WeakRef<ToolCatalog>>();
  private readonly known = new WeakSet<ToolCatalog>();

  constructor(
    meter: Meter,
    private readonly identity: Identity,
  ) {
    const gauges: [string, string, (sizes: ToolSizes) => number][] = [
      [
        semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE,
        "Size of each tool definition in the MCP tools/list reply",
        (sizes) => sizes.definition,
      ],
      [
        semconv.METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
        "Size of the description of each tool in the MCP tools/list reply",
        (sizes) => sizes.description,
      ],
      [
        semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
        "Size of the input schema of each tool in the MCP tools/list reply",
        (sizes) => sizes.inputSchema,
      ],
    ];
    for (const [name, description, pick] of gauges) {
      meter
        .createObservableGauge(name, { unit: "By", description })
        .addCallback((result) => this.observe(result, pick));
    }
  }

  add(catalog: ToolCatalog): void {
    if (!this.known.has(catalog)) {
      this.known.add(catalog);
      this.catalogs.add(new WeakRef(catalog));
    }
  }

  private observe(result: ObservableResult, pick: (sizes: ToolSizes) => number): void {
    const largest = new Map<string, number>();
    for (const ref of this.catalogs) {
      const catalog = ref.deref();
      if (catalog === undefined) {
        // The core that owned the catalog is gone.
        this.catalogs.delete(ref);
        continue;
      }
      for (const [name, sizes] of catalog.snapshot()) {
        const value = pick(sizes);
        if (value >= (largest.get(name) ?? -1)) {
          largest.set(name, value);
        }
      }
    }
    for (const [name, value] of largest) {
      result.observe(value, this.identity.stamp({ [semconv.GEN_AI_TOOL_NAME]: name }));
    }
  }
}

// The gauges of each meter. The ESM and the CommonJS build may both load in
// one process, so the registry lives on globalThis under a Symbol.for key.
const CATALOG_GAUGES_KEY = Symbol.for("oodle_sdk.mcp.catalog_gauges");
type GaugeRegistry = WeakMap<Meter, CatalogGauges>;

function catalogGauges(): GaugeRegistry {
  const holder = globalThis as { [CATALOG_GAUGES_KEY]?: GaugeRegistry };
  holder[CATALOG_GAUGES_KEY] ??= new WeakMap();
  return holder[CATALOG_GAUGES_KEY];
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

  /** Report the sizes of the catalog on the tool-size gauges. */
  observeCatalog(catalog: ToolCatalog): void {
    const registry = catalogGauges();
    let gauges = registry.get(this.meter);
    if (gauges === undefined) {
      gauges = new CatalogGauges(this.meter, this.identity);
      registry.set(this.meter, gauges);
    }
    gauges.add(catalog);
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
