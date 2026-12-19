// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.core;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The few log lines the SDK writes.
 *
 * <p>The logger names and levels are part of the contract ({@code spec/fixtures}): {@code
 * oodle_sdk.mcp.feedback} carries one INFO line per feedback report, and {@code oodle_sdk.mcp}
 * carries WARNING lines about configuration faults. The lines go through {@code
 * java.util.logging}, which is in the JDK, so the runtime needs no logging library; a host routes
 * them anywhere with the usual bridges (for example SLF4J's {@code jul-to-slf4j}).
 */
public final class Logging {

    public static final String MCP_LOGGER = "oodle_sdk.mcp";
    public static final String FEEDBACK_LOGGER = "oodle_sdk.mcp.feedback";

    private Logging() {}

    public static Logger mcp() {
        return Logger.getLogger(MCP_LOGGER);
    }

    public static Logger feedback() {
        return Logger.getLogger(FEEDBACK_LOGGER);
    }

    public static void warn(Logger logger, String message) {
        logger.log(Level.WARNING, message);
    }

    public static void info(Logger logger, String message) {
        logger.log(Level.INFO, message);
    }

    /** The class name and message of an exception, for a log line. */
    public static String describe(Throwable error) {
        String message = error.getMessage();
        return errorType(error) + (message == null ? "" : ": " + message);
    }

    /** The class name of an exception, for {@code error.type}. */
    public static String errorType(Throwable error) {
        String name = error.getClass().getSimpleName();
        // An anonymous class has no simple name; its superclass names the kind of failure.
        return name.isEmpty() ? error.getClass().getSuperclass().getSimpleName() : name;
    }

    /** The message of an exception, for a span status description. */
    public static String errorMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "" : message;
    }
}
