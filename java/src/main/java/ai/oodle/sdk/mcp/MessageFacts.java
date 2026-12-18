// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** What the core learned about one message before the span started. */
final class MessageFacts {
    final String method;
    Map<String, Object> params = new LinkedHashMap<>();
    Map<String, Object> meta = new LinkedHashMap<>();
    String toolName;
    String promptName;
    volatile String intent;
    String clientName;
    String clientVersion;
    Map<String, Object> domain = new LinkedHashMap<>();
    // Read by the execute_tool helper on another thread while the request runs.
    Map<String, Object> attributes = new java.util.concurrent.ConcurrentHashMap<>();

    MessageFacts(String method) {
        this.method = method;
    }
}
