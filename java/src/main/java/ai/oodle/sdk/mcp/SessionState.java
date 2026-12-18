// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import java.util.Set;

/**
 * What one MCP session remembers between messages.
 *
 * <p>A client on a protocol revision before 2026-07-28 names itself only in {@code initialize}.
 * The session keeps that name, so every later span on stdio and on a stateful HTTP session still
 * names the client. The client side also keeps the last listings, so the cardinality guard knows
 * which tool and prompt names the server has.
 */
public final class SessionState {
    volatile String sessionId;
    volatile String protocolVersion;
    volatile String clientName;
    volatile String clientVersion;
    volatile Set<String> knownTools;
    volatile Set<String> knownPrompts;

    public SessionState() {}

    public SessionState(String sessionId) {
        this.sessionId = sessionId;
    }

    public String sessionId() {
        return sessionId;
    }

    /** The session id, when the transport gives it after the session started. */
    public void setSessionId(String value) {
        this.sessionId = value;
    }

    public String protocolVersion() {
        return protocolVersion;
    }

    public String clientName() {
        return clientName;
    }

    public String clientVersion() {
        return clientVersion;
    }
}
