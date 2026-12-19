// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import java.util.function.Supplier;

/**
 * Where the core gets its tracer, meter and propagator.
 *
 * <p>By default the core reads {@link GlobalOpenTelemetry} at the first message, not when it is
 * built: {@code GlobalOpenTelemetry.get()} installs a no-op for good when the host has not set its
 * SDK yet, and a host often builds its MCP server before it sets the SDK. The SDK never creates a
 * provider of its own.
 */
public final class CoreOptions {

    private final Supplier<OpenTelemetry> openTelemetry;

    private CoreOptions(Supplier<OpenTelemetry> openTelemetry) {
        this.openTelemetry = openTelemetry;
    }

    /** The global OpenTelemetry, read at the first message. */
    public static CoreOptions global() {
        return new CoreOptions(GlobalOpenTelemetry::get);
    }

    /** This OpenTelemetry instance: its tracer and meter providers and its propagators. */
    public static CoreOptions of(OpenTelemetry openTelemetry) {
        return new CoreOptions(() -> openTelemetry);
    }

    OpenTelemetry openTelemetry() {
        return openTelemetry.get();
    }
}
