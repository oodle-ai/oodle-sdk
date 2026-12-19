// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.core.Logging;
import ai.oodle.sdk.mcp.Operation;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Fault isolation for the library hooks.
 *
 * <p>Every SDK step inside a hook is guarded: a fault skips the span, logs at most once per minute,
 * and the message goes through unchanged. A fault in observability code must never fail a tool
 * call.
 */
final class Faults {

    private static final long INTERVAL_NANOS = 60_000_000_000L;
    private static volatile long lastReport = System.nanoTime() - INTERVAL_NANOS;

    private Faults() {}

    private static final Logger LOGGER = Logging.mcp();

    /** Give the value of {@code step}, or {@code fallback} when the SDK fails in it. */
    static <T> T call(String step, Supplier<T> fn, T fallback) {
        try {
            return fn.get();
        } catch (RuntimeException e) {
            report(LOGGER, step, e);
            return fallback;
        }
    }

    /** Run {@code step}; a fault in it is logged and goes no further. */
    static void run(String step, Runnable fn) {
        try {
            fn.run();
        } catch (RuntimeException e) {
            report(LOGGER, step, e);
        }
    }

    /** End the operation as failed; a fault in the SDK is logged and goes no further. */
    static void fail(Operation op, Throwable error) {
        run("fail", () -> op.fail(error));
    }

    static void report(Logger logger, String step, Throwable error) {
        long now = System.nanoTime();
        synchronized (Faults.class) {
            if (now - lastReport < INTERVAL_NANOS) {
                return;
            }
            lastReport = now;
        }
        Logging.warn(
                logger,
                "the SDK failed in " + step + "; the message goes through without a span: " + Logging.describe(error));
    }
}
