// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.JsonValue;
import ai.oodle.sdk.core.Logging;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.context.Context;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;
import java.util.logging.Logger;

/**
 * Domain attributes: values the host application adds to the SDK's data.
 *
 * <p>The SDK names none of them. The rules are in {@code spec/mcp/attributes.md}, section 9: a
 * provider never fails the call, a value must be an attribute type, and a domain key never
 * replaces a name the SDK sets.
 */
final class DomainAttributes {

    private static final Logger LOGGER = Logging.mcp();

    /**
     * A provider failure repeats on every message. One line per minute tells the operator, and
     * more would hide the rest of the log.
     */
    static final double PROVIDER_WARNING_INTERVAL_S = 60.0;

    /** The clock the warning interval runs on, in seconds; a test replaces it. */
    static volatile DoubleSupplier clock = () -> System.nanoTime() / 1e9;

    private final McpConfig.Settings settings;
    private final Set<String> ignoredKeysWarned = ConcurrentHashMap.newKeySet();
    // null means "never warned". A zero start would hide the first warning on a host whose
    // clock is still inside the interval.
    private Double lastProviderWarning;
    private final Map<String, Object> staticValues;

    DomainAttributes(McpConfig.Settings settings) {
        this.settings = settings;
        this.staticValues = clean(settings.attributes(), "attributes");
    }

    /** The domain attributes of one message, in precedence order. */
    Map<String, Object> forMessage(ProviderRequest request, Context context) {
        Map<String, Object> values = new LinkedHashMap<>(staticValues);
        if (!settings.baggageAttributes().isEmpty()) {
            Baggage baggage = Baggage.fromContext(context);
            for (String key : settings.baggageAttributes()) {
                String item = baggage.getEntryValue(key);
                if (item != null) {
                    values.put(key, item);
                }
            }
        }
        McpConfig.AttributesProvider provider = settings.attributesProvider();
        if (provider != null) {
            values.putAll(fromProvider(provider, request));
        }
        return values;
    }

    /** Only the keys the host allowed on metrics: each value is a series. */
    Map<String, Object> forMetrics(Map<String, Object> values) {
        Map<String, Object> out = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (settings.metricAttributes().contains(key)) {
                out.put(key, value);
            }
        });
        return out;
    }

    private Map<String, Object> fromProvider(McpConfig.AttributesProvider provider, ProviderRequest request) {
        Map<String, ?> result;
        try {
            result = provider.attributes(request);
        } catch (RuntimeException e) {
            warnProvider("attributes_provider failed: " + Logging.describe(e));
            return Map.of();
        }
        if (result == null) {
            warnProvider("attributes_provider failed: returned null, not a mapping");
            return Map.of();
        }
        return clean(result, "attributes_provider");
    }

    private Map<String, Object> clean(Map<String, ?> values, String source) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : values.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (Semconv.SDK_SPAN_ATTRIBUTES.contains(key)) {
                warnIgnored(key);
                continue;
            }
            if (!Attrs.isAttributeValue(value)) {
                warnProvider(source + ": value of '" + key + "' is not an attribute type (" + JsonValue.typeName(value)
                        + "); dropped");
                continue;
            }
            out.put(key, value);
        }
        return out;
    }

    private void warnIgnored(String key) {
        if (ignoredKeysWarned.add(key)) {
            Logging.warn(LOGGER, "domain attribute ignored: " + key + " is set by the SDK");
        }
    }

    private synchronized void warnProvider(String text) {
        double now = clock.getAsDouble();
        Double last = lastProviderWarning;
        if (last != null && now - last < PROVIDER_WARNING_INTERVAL_S) {
            return;
        }
        lastProviderWarning = now;
        Logging.warn(LOGGER, text);
    }
}
