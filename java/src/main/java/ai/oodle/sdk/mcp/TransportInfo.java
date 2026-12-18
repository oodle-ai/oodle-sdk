// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;

/**
 * The transport one message arrived on, or goes out on.
 *
 * <p>The library hooks build this from the MCP library they wrap; the core reads it and never
 * touches the library. That split keeps the core pure, so the golden fixtures can drive it
 * without a live library.
 */
public final class TransportInfo {

    /** The kind of transport. */
    public enum Kind {
        STDIO,
        STREAMABLE_HTTP
    }

    private final Kind kind;
    private final HttpInfo http;
    private final SessionState session;
    private final boolean sessionTask;

    /**
     * @param kind the transport kind
     * @param http the HTTP facts, or {@code null} on stdio
     * @param session the session state, shared by the messages of one session; {@code null} gives
     *     a new state for this message alone
     * @param sessionTask true when the server handles every message of the session in one task that
     *     the first request started. The ambient context of that task belongs to the first request,
     *     so the core must not read it. The adapter knows this when it builds the session.
     */
    public TransportInfo(Kind kind, HttpInfo http, SessionState session, boolean sessionTask) {
        this.kind = kind;
        this.http = http;
        this.session = session == null ? new SessionState() : session;
        this.sessionTask = sessionTask;
    }

    public static TransportInfo stdio(SessionState session) {
        return new TransportInfo(Kind.STDIO, null, session, false);
    }

    public static TransportInfo http(HttpInfo http, SessionState session) {
        return new TransportInfo(Kind.STREAMABLE_HTTP, http, session, false);
    }

    public Kind kind() {
        return kind;
    }

    public HttpInfo http() {
        return http;
    }

    public SessionState session() {
        return session;
    }

    public boolean sessionTask() {
        return sessionTask;
    }

    public boolean isHttp() {
        return kind != Kind.STDIO;
    }

    public String networkTransport() {
        return isHttp() ? Semconv.TRANSPORT_TCP : Semconv.TRANSPORT_PIPE;
    }
}
