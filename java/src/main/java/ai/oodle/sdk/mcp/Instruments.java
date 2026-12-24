// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.Version;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.metrics.ObservableLongMeasurement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/** The instruments of the MCP module, created lazily on the given MeterProvider. */
final class Instruments {

    static final String SCOPE_NAME = "oodle_sdk.mcp";
    private static final String UNKNOWN_HOST = "unknown";

    private final MeterProvider provider;
    private final Meter meter;
    private volatile String host;
    private volatile DoubleHistogram serverDuration;
    private volatile DoubleHistogram clientDuration;
    private volatile DoubleHistogram serverSession;
    private volatile DoubleHistogram clientSession;
    private volatile LongHistogram serverRequestSize;
    private volatile LongHistogram serverResponseSize;
    private volatile LongHistogram clientRequestSize;
    private volatile LongHistogram clientResponseSize;
    private volatile LongCounter feedbackReports;

    Instruments(MeterProvider provider) {
        this.provider = provider;
        this.meter = provider.meterBuilder(SCOPE_NAME)
                .setInstrumentationVersion(Version.VERSION)
                .build();
    }

    private DoubleHistogram duration(String name, String description) {
        return meter.histogramBuilder(name)
                .setUnit("s")
                .setDescription(description)
                .setExplicitBucketBoundariesAdvice(Semconv.DURATION_BUCKETS)
                .build();
    }

    private LongHistogram size(String name, String description) {
        return meter.histogramBuilder(name)
                .setUnit("By")
                .setDescription(description)
                .ofLongs()
                .setExplicitBucketBoundariesAdvice(Semconv.SIZE_BUCKETS)
                .build();
    }

    void recordServerDuration(double seconds, Map<String, Object> attributes) {
        if (serverDuration == null) {
            serverDuration = duration(
                    Semconv.METRIC_SERVER_OPERATION_DURATION,
                    "MCP request or notification duration as observed on the receiver");
        }
        serverDuration.record(seconds, stamp(attributes));
    }

    void recordClientDuration(double seconds, Map<String, Object> attributes) {
        if (clientDuration == null) {
            clientDuration = duration(
                    Semconv.METRIC_CLIENT_OPERATION_DURATION,
                    "MCP request or notification duration as observed on the sender");
        }
        clientDuration.record(seconds, stamp(attributes));
    }

    void recordServerSession(double seconds, Map<String, Object> attributes) {
        if (serverSession == null) {
            serverSession = duration(
                    Semconv.METRIC_SERVER_SESSION_DURATION,
                    "The duration of the MCP session as observed on the MCP server");
        }
        serverSession.record(seconds, stamp(attributes));
    }

    void recordClientSession(double seconds, Map<String, Object> attributes) {
        if (clientSession == null) {
            clientSession = duration(
                    Semconv.METRIC_CLIENT_SESSION_DURATION,
                    "The duration of the MCP session as observed on the MCP client");
        }
        clientSession.record(seconds, stamp(attributes));
    }

    void recordServerRequestSize(long bytes, Map<String, Object> attributes) {
        if (serverRequestSize == null) {
            serverRequestSize = size(
                    Semconv.METRIC_SERVER_REQUEST_SIZE, "Size of the MCP request messages as observed on the receiver");
        }
        serverRequestSize.record(bytes, stamp(attributes));
    }

    void recordServerResponseSize(long bytes, Map<String, Object> attributes) {
        if (serverResponseSize == null) {
            serverResponseSize = size(
                    Semconv.METRIC_SERVER_RESPONSE_SIZE, "Size of the MCP reply messages as observed on the server");
        }
        serverResponseSize.record(bytes, stamp(attributes));
    }

    void recordClientRequestSize(long bytes, Map<String, Object> attributes) {
        if (clientRequestSize == null) {
            clientRequestSize = size(
                    Semconv.METRIC_CLIENT_REQUEST_SIZE, "Size of the MCP request messages as observed on the sender");
        }
        clientRequestSize.record(bytes, stamp(attributes));
    }

    void recordClientResponseSize(long bytes, Map<String, Object> attributes) {
        if (clientResponseSize == null) {
            clientResponseSize = size(
                    Semconv.METRIC_CLIENT_RESPONSE_SIZE, "Size of the MCP reply messages as observed on the client");
        }
        clientResponseSize.record(bytes, stamp(attributes));
    }

    void addFeedbackReport(Map<String, Object> attributes) {
        if (feedbackReports == null) {
            feedbackReports = meter.counterBuilder(Semconv.METRIC_GEN_AI_FEEDBACK_REPORTS)
                    .setUnit("{report}")
                    .setDescription("Feedback reports that agents sent")
                    .build();
        }
        feedbackReports.add(1, stamp(attributes));
    }

    /** Report the sizes of the catalog on the tool-size gauges. */
    void observeCatalog(ToolCatalog catalog) {
        CatalogGauges gauges;
        synchronized (CATALOG_GAUGES) {
            gauges = CATALOG_GAUGES.computeIfAbsent(meter, m -> new CatalogGauges(this));
        }
        gauges.add(catalog);
    }

    /** The gauges of each meter. A meter that the host drops takes its gauges with it. */
    private static final Map<Meter, CatalogGauges> CATALOG_GAUGES = new WeakHashMap<>();

    /**
     * The three tool-size gauges of one meter, for every catalog on it.
     *
     * <p>One meter gets one set of gauges, whatever the number of server cores in the process: two
     * cores that each made the gauges would export two points for one series. A point holds the
     * largest size that a catalog has for the tool.
     */
    private static final class CatalogGauges {
        private final Instruments instruments;
        private final Set<ToolCatalog> catalogs =
                Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

        CatalogGauges(Instruments instruments) {
            this.instruments = instruments;
            gauge(
                    Semconv.METRIC_SERVER_TOOL_DEFINITION_SIZE,
                    "Size of each tool definition in the MCP tools/list reply",
                    ToolCatalog.ToolSizes::definition);
            gauge(
                    Semconv.METRIC_SERVER_TOOL_DESCRIPTION_SIZE,
                    "Size of the description of each tool in the MCP tools/list reply",
                    ToolCatalog.ToolSizes::description);
            gauge(
                    Semconv.METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE,
                    "Size of the input schema of each tool in the MCP tools/list reply",
                    ToolCatalog.ToolSizes::inputSchema);
        }

        void add(ToolCatalog catalog) {
            catalogs.add(catalog);
        }

        private void gauge(String name, String description, ToLongFunction<ToolCatalog.ToolSizes> pick) {
            instruments
                    .meter
                    .gaugeBuilder(name)
                    .setUnit("By")
                    .setDescription(description)
                    .ofLongs()
                    .buildWithCallback(measurement -> observe(measurement, pick));
        }

        private void observe(ObservableLongMeasurement measurement, ToLongFunction<ToolCatalog.ToolSizes> pick) {
            List<ToolCatalog> current;
            synchronized (catalogs) {
                current = List.copyOf(catalogs);
            }
            Map<String, Long> largest = new HashMap<>();
            for (ToolCatalog catalog : current) {
                for (Map.Entry<String, ToolCatalog.ToolSizes> entry :
                        catalog.snapshot().entrySet()) {
                    largest.merge(entry.getKey(), pick.applyAsLong(entry.getValue()), Math::max);
                }
            }
            for (Map.Entry<String, Long> entry : largest.entrySet()) {
                measurement.record(
                        entry.getValue(), instruments.stamp(Map.of(Semconv.GEN_AI_TOOL_NAME, entry.getKey())));
            }
        }
    }

    /**
     * Adds service.instance.id to each point when the resource lacks it.
     *
     * <p>Every replica of a service exports the same resource when nothing names the process.
     * Their cumulative series then have the same identity, and the backend reads the counts of
     * one replica after the other as resets. The id keeps one series for each process (spec
     * section 5, "Process identity").
     */
    private Attributes stamp(Map<String, Object> attributes) {
        String stampHost = hostOrNone();
        if (stampHost == null || attributes.containsKey(Semconv.SERVICE_INSTANCE_ID)) {
            return Attrs.toOtel(attributes);
        }
        Map<String, Object> out = new LinkedHashMap<>(attributes);
        out.put(Semconv.SERVICE_INSTANCE_ID, processInstanceId(stampHost));
        return Attrs.toOtel(out);
    }

    private String hostOrNone() {
        String value = host;
        if (value == null) {
            // Read at the first point, not at start: a host often sets the global provider after
            // it loads the instrumented code.
            Attributes resource = resourceAttributes(provider);
            value = resource != null && resource.get(AttributeKey.stringKey(Semconv.SERVICE_INSTANCE_ID)) != null
                    ? ""
                    : hostName(resource);
            host = value;
        }
        return value.isEmpty() ? null : value;
    }

    /**
     * The id of this process on the metric points: {@code host:pid}. The pid tells the workers of
     * one pod apart: they share the pod name, and the SDK cannot tell a single-process server from
     * one with workers.
     */
    static String processInstanceId(String host) {
        return host + ":" + ProcessHandle.current().pid();
    }

    /**
     * The name of the pod or machine that runs this process. The pod name from the resource comes
     * first, with the container name when the resource has one, because a pod can run more than
     * one container. Without it, the hostname: Kubernetes sets the hostname of a container to its
     * pod name, so the value is the pod name there and the machine name elsewhere.
     */
    static String hostName(Attributes resource) {
        if (resource != null) {
            String pod = resource.get(AttributeKey.stringKey(Semconv.K8S_POD_NAME));
            if (pod != null && !pod.isEmpty()) {
                String container = resource.get(AttributeKey.stringKey(Semconv.K8S_CONTAINER_NAME));
                return container != null && !container.isEmpty() ? pod + "/" + container : pod;
            }
        }
        return localHostName();
    }

    private static String localHostName() {
        // The kernel's name first: a name lookup through the network can block.
        try {
            Path path = Path.of("/proc/sys/kernel/hostname");
            if (Files.isReadable(path)) {
                String name = Files.readString(path, StandardCharsets.UTF_8).trim();
                if (!name.isEmpty()) {
                    return name;
                }
            }
        } catch (Exception e) {
            // Fall through to the next source.
        }
        for (String variable : List.of("HOSTNAME", "COMPUTERNAME")) {
            String name = System.getenv(variable);
            if (name != null && !name.isEmpty()) {
                return name;
            }
        }
        try {
            String name = InetAddress.getLocalHost().getHostName();
            return name == null || name.isEmpty() ? UNKNOWN_HOST : name;
        } catch (Exception e) {
            return UNKNOWN_HOST;
        }
    }

    /**
     * The resource attributes of the provider; {@code null} when the provider does not show its
     * resource. The OpenTelemetry SDK keeps the resource in a private field; a field that moves or
     * a provider of another kind gives {@code null}, and the caller then names the process itself.
     */
    static Attributes resourceAttributes(MeterProvider provider) {
        return resourceAttributes(provider, 0);
    }

    private static Attributes resourceAttributes(Object provider, int depth) {
        // OpenTelemetrySdk gives a wrapper that hides the SDK's provider in a field; one more
        // level reaches it.
        if (depth > 2) {
            return null;
        }
        for (Class<?> type = provider.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Object state;
                try {
                    field.setAccessible(true);
                    state = field.get(provider);
                } catch (RuntimeException | IllegalAccessException e) {
                    continue;
                }
                Attributes found = state instanceof MeterProvider inner
                        ? resourceAttributes(inner, depth + 1)
                        : attributesOfResourceHolder(state);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Attributes attributesOfResourceHolder(Object holder) {
        if (holder == null) {
            return null;
        }
        try {
            Object resource = holder;
            if (!holder.getClass().getSimpleName().endsWith("Resource")) {
                Method getResource = holder.getClass().getMethod("getResource");
                getResource.setAccessible(true);
                resource = getResource.invoke(holder);
            }
            if (resource == null) {
                return null;
            }
            Method getAttributes = resource.getClass().getMethod("getAttributes");
            getAttributes.setAccessible(true);
            Object attributes = getAttributes.invoke(resource);
            return attributes instanceof Attributes found ? found : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    // --- the cardinality guard ----------------------------------------------------

    /**
     * How many client names a server keeps as metric values. A client chooses its own name, so
     * the names are not a known set; the first ones a process sees are the coding agents that
     * call it, and later names go to _OTHER so a stream of made-up names cannot make a series for
     * each.
     */
    static final int MAX_CLIENT_NAMES = 20;

    /** The client names a server keeps on its metrics (spec section 10). */
    static final class ClientNames {
        private final Set<String> names = ConcurrentHashMap.newKeySet();
        private final int limit;

        ClientNames() {
            this(MAX_CLIENT_NAMES);
        }

        ClientNames(int limit) {
            this.limit = limit;
        }

        /** The name, when it is one of the first {@code limit} names; else _OTHER. */
        synchronized String admit(String name) {
            if (names.contains(name)) {
                return name;
            }
            if (names.size() >= limit) {
                return Semconv.OTHER;
            }
            names.add(name);
            return name;
        }
    }

    /**
     * Keep a value the server knows; replace any other with _OTHER. {@code known} is {@code null}
     * when the set is not known yet (a client before its first listing); then every value passes.
     */
    static String guard(String value, Set<String> known) {
        if (value == null || known == null) {
            return value;
        }
        return known.contains(value) ? value : Semconv.OTHER;
    }

    private static final List<String> COPIED_KEYS = List.of(
            Semconv.GEN_AI_OPERATION_NAME,
            Semconv.ERROR_TYPE,
            Semconv.RPC_STATUS_CODE,
            Semconv.MCP_PROTOCOL_VERSION,
            Semconv.NETWORK_TRANSPORT,
            Semconv.NETWORK_PROTOCOL_NAME,
            Semconv.NETWORK_PROTOCOL_VERSION,
            Semconv.SERVER_ADDRESS,
            Semconv.SERVER_PORT);

    /** The duration-metric attributes of one message. */
    static Map<String, Object> metricAttributes(
            Map<String, Object> spanAttributes,
            Set<String> knownTools,
            Set<String> knownPrompts,
            Map<String, Object> domain) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (spanAttributes.get(Semconv.MCP_METHOD_NAME) instanceof String method) {
            out.put(Semconv.MCP_METHOD_NAME, guard(method, Semconv.KNOWN_METHODS));
        }
        if (spanAttributes.get(Semconv.GEN_AI_TOOL_NAME) instanceof String tool) {
            out.put(Semconv.GEN_AI_TOOL_NAME, guard(tool, knownTools));
        }
        if (spanAttributes.get(Semconv.GEN_AI_PROMPT_NAME) instanceof String prompt) {
            out.put(Semconv.GEN_AI_PROMPT_NAME, guard(prompt, knownPrompts));
        }
        for (String key : COPIED_KEYS) {
            if (spanAttributes.containsKey(key)) {
                out.put(key, spanAttributes.get(key));
            }
        }
        out.putAll(domain);
        return out;
    }
}
