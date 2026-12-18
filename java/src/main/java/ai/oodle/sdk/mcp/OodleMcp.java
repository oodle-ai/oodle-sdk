// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.mcp.hooks.Codec;
import ai.oodle.sdk.mcp.hooks.LegacyClientTransport;
import ai.oodle.sdk.mcp.hooks.LegacySessionProvider;
import ai.oodle.sdk.mcp.hooks.LegacyStatelessTransport;
import ai.oodle.sdk.mcp.hooks.LegacyStreamableProvider;
import ai.oodle.sdk.mcp.hooks.ModernClientTransport;
import ai.oodle.sdk.mcp.hooks.ModernRequestManager;
import ai.oodle.sdk.mcp.hooks.ServerHook;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;

/**
 * Traces and metrics, agent intent and agent feedback for the servers and clients of the MCP Java
 * SDK, with one call.
 *
 * <p>Each method wraps the object the MCP library hands messages to, and gives back an object of
 * the same type to use in its place. The wrapper is idempotent: wrapping a wrapped object gives it
 * back unchanged, so a server never gets two spans for one message.
 *
 * <p>The 2025-11-25 ("legacy") API: wrap the transport the server is built on.
 *
 * <pre>{@code
 * var transport = HttpServletStreamableServerTransportProvider.builder()
 *     .contextExtractor(OodleMcpServlet.contextExtractor())
 *     .build();
 * McpServer.sync(OodleMcp.instrument(transport)).tools(...).build();
 * // Register `transport` itself as the servlet.
 * }</pre>
 *
 * <p>The 2026-07-28 ("modern") API: wrap the server before a transport gets it.
 *
 * <pre>{@code
 * McpRequestManager server = OodleMcp.instrument(McpServer.builder()...build());
 * HttpServletMcpTransport.builder(server).contextExtractor(OodleMcpServlet.contextExtractor()).build();
 * }</pre>
 *
 * <p>A client: wrap its transport, {@code McpClient.sync(OodleMcp.instrumentClient(transport))}.
 *
 * <p>Every method also takes an {@link McpConfig} and the {@link CoreOptions} (the OpenTelemetry to
 * use; the global one by default).
 */
public final class OodleMcp {

    private OodleMcp() {}

    /** The options of one instrumentation call. */
    public static final class Options {
        private McpConfig config;
        private CoreOptions core;
        private McpJsonMapper jsonMapper;
        private ServerRegistry registry;
        private String serverUrl;
        private TransportInfo.Kind transport;

        private Options() {}

        public static Options defaults() {
            return new Options();
        }

        /** The options of the MCP module. */
        public Options config(McpConfig value) {
            this.config = value;
            return this;
        }

        /** The OpenTelemetry to use. */
        public Options openTelemetry(CoreOptions value) {
            this.core = value;
            return this;
        }

        /** The JSON mapper of the MCP library; the library's default when not given. */
        public Options jsonMapper(McpJsonMapper value) {
            this.jsonMapper = value;
            return this;
        }

        /**
         * Server side: the registered tool and prompt names, for the metric guard. When not given,
         * the SDK learns them from the server's own listings.
         */
        public Options registry(ServerRegistry value) {
            this.registry = value;
            return this;
        }

        /** Client side: the server URL of an HTTP transport, for {@code server.address}. */
        public Options serverUrl(String value) {
            this.serverUrl = value;
            return this;
        }

        /**
         * Client side: the kind of transport, for a transport the SDK does not know. The SDK
         * knows the library's stdio transports; any other is HTTP unless this says otherwise.
         */
        public Options transport(TransportInfo.Kind value) {
            this.transport = value;
            return this;
        }

        Codec codec() {
            return jsonMapper == null ? Codec.defaults() : new Codec(jsonMapper);
        }

        ServerCore serverCore() {
            return new ServerCore(config, registry, core);
        }

        ClientCore clientCore() {
            return new ClientCore(config, core);
        }
    }

    private static Options optionsOf(McpConfig config) {
        return Options.defaults().config(config);
    }

    // -- the 2025-11-25 (legacy) server ------------------------------------------

    /**
     * The core behind a server wrapper that {@code instrument} gave, or {@code null} for an object
     * the SDK did not wrap. A host that runs the real tools behind one wrapper tool uses it: {@link
     * ServerCore#toolSpan}, {@link ServerCore#setIntent} and {@link ServerCore#recordFeedback}.
     */
    public static ServerCore serverCore(Object instrumented) {
        return instrumented instanceof ServerHook hook ? hook.core() : null;
    }

    /** A stdio or SSE server: wrap its transport provider. */
    public static McpServerTransportProvider instrument(McpServerTransportProvider provider) {
        return instrument(provider, Options.defaults());
    }

    public static McpServerTransportProvider instrument(McpServerTransportProvider provider, McpConfig config) {
        return instrument(provider, optionsOf(config));
    }

    public static McpServerTransportProvider instrument(McpServerTransportProvider provider, Options options) {
        if (provider instanceof LegacySessionProvider) {
            return provider;
        }
        return new LegacySessionProvider(provider, options.serverCore(), options.codec());
    }

    /** A streamable HTTP server: wrap its transport provider. */
    public static McpStreamableServerTransportProvider instrument(McpStreamableServerTransportProvider provider) {
        return instrument(provider, Options.defaults());
    }

    public static McpStreamableServerTransportProvider instrument(
            McpStreamableServerTransportProvider provider, McpConfig config) {
        return instrument(provider, optionsOf(config));
    }

    public static McpStreamableServerTransportProvider instrument(
            McpStreamableServerTransportProvider provider, Options options) {
        if (provider instanceof LegacyStreamableProvider) {
            return provider;
        }
        return new LegacyStreamableProvider(provider, options.serverCore(), options.codec());
    }

    /** A stateless streamable HTTP server: wrap its transport. */
    public static McpStatelessServerTransport instrument(McpStatelessServerTransport transport) {
        return instrument(transport, Options.defaults());
    }

    public static McpStatelessServerTransport instrument(McpStatelessServerTransport transport, McpConfig config) {
        return instrument(transport, optionsOf(config));
    }

    public static McpStatelessServerTransport instrument(McpStatelessServerTransport transport, Options options) {
        if (transport instanceof LegacyStatelessTransport) {
            return transport;
        }
        return new LegacyStatelessTransport(transport, options.serverCore(), options.codec());
    }

    // -- the 2026-07-28 (modern) server -------------------------------------------

    /** A modern server: wrap it before a transport gets it. */
    public static McpRequestManager instrument(McpRequestManager server) {
        return instrument(server, Options.defaults());
    }

    public static McpRequestManager instrument(McpRequestManager server, McpConfig config) {
        return instrument(server, optionsOf(config));
    }

    public static McpRequestManager instrument(McpRequestManager server, Options options) {
        if (server instanceof ModernRequestManager) {
            return server;
        }
        return new ModernRequestManager(server, options.serverCore(), options.codec());
    }

    // -- clients ---------------------------------------------------------------------

    /** A legacy client: wrap its transport. */
    public static McpClientTransport instrumentClient(McpClientTransport transport) {
        return instrumentClient(transport, Options.defaults());
    }

    public static McpClientTransport instrumentClient(McpClientTransport transport, Options options) {
        if (transport instanceof LegacyClientTransport) {
            return transport;
        }
        return new LegacyClientTransport(
                transport, options.clientCore(), options.codec(), options.serverUrl, options.transport);
    }

    /** A modern client: wrap its transport. */
    public static io.modelcontextprotocol.modern.client.transport.McpClientTransport instrumentClient(
            io.modelcontextprotocol.modern.client.transport.McpClientTransport transport) {
        return instrumentClient(transport, Options.defaults());
    }

    public static io.modelcontextprotocol.modern.client.transport.McpClientTransport instrumentClient(
            io.modelcontextprotocol.modern.client.transport.McpClientTransport transport, Options options) {
        if (transport instanceof ModernClientTransport) {
            return transport;
        }
        return new ModernClientTransport(
                transport, options.clientCore(), options.codec(), options.serverUrl, options.transport);
    }
}
