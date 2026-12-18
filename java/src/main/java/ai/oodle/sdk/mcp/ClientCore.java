// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.Semconv;
import ai.oodle.sdk.core.JsonValue;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The client side of the MCP module.
 *
 * <pre>{@code
 * OutboundMessage outbound = core.send(message, transport);
 * Map<String, Object> reply;
 * try (Scope scope = outbound.context().makeCurrent()) {
 *     reply = transport.post(outbound.wire());
 * }
 * outbound.complete(reply);
 * }</pre>
 */
public final class ClientCore extends CoreBase {

    public ClientCore() {
        this((McpConfig) null, null);
    }

    public ClientCore(McpConfig config, CoreOptions options) {
        this(settingsOf(config), options);
    }

    public ClientCore(McpConfig.Settings settings, CoreOptions options) {
        super(settings, options);
    }

    private enum MapSetter implements TextMapSetter<Map<String, String>> {
        INSTANCE;

        @Override
        public void set(Map<String, String> carrier, String key, String value) {
            if (carrier != null) {
                carrier.put(key, value);
            }
        }
    }

    /** Start one outgoing message. A message without an {@code id} is a notification. */
    public OutboundMessage send(Map<String, Object> message, TransportInfo transport) {
        return send(message, transport, null);
    }

    /**
     * Start one outgoing message. {@link OutboundMessage#wire()} of the result goes on the wire.
     *
     * @param notification whether the message is a notification; {@code null} decides by the
     *     {@code id}. An in-process transport has no wire ids, and its requests still get a span.
     */
    public OutboundMessage send(Map<String, Object> message, TransportInfo transport, Boolean notification) {
        double started = now();
        String method = message.get("method") instanceof String text ? text : "";
        Map<String, Object> params = Messages.paramsOf(message);
        Map<String, Object> meta = Messages.metaOf(params);
        boolean isNotification = notification != null ? notification : Messages.isNotification(message);
        boolean traced = !isNotification || settings.traceNotifications();

        String toolName = method.equals(Semconv.METHOD_TOOLS_CALL) ? JsonValue.asStr(params.get("name")) : null;
        String promptName = method.equals(Semconv.METHOD_PROMPTS_GET) ? JsonValue.asStr(params.get("name")) : null;
        SessionState session = transport.session();

        MessageFacts facts = new MessageFacts(method);
        facts.params = params;
        facts.meta = meta;
        facts.toolName = toolName;
        facts.promptName = promptName;
        Context ambient = Context.current();
        Span span = Span.getInvalid();
        Context context = ambient;
        if (traced) {
            facts.domain = domain.forMessage(
                    new ProviderRequest(
                            method,
                            Collections.unmodifiableMap(params),
                            Collections.unmodifiableMap(meta),
                            toolName,
                            promptName,
                            null,
                            null,
                            session.sessionId(),
                            Map.of()),
                    ambient);
            Map<String, Object> attrs = new LinkedHashMap<>(facts.domain);
            attrs.putAll(targetAttributes(facts, transport));
            requestIdAttr(message, attrs);
            Object version = method.equals(Semconv.METHOD_INITIALIZE)
                    ? params.get("protocolVersion")
                    : session.protocolVersion;
            if (version instanceof String text) {
                attrs.put(Semconv.MCP_PROTOCOL_VERSION, text);
            }
            HttpInfo http = transport.http();
            if (http != null) {
                HttpInfo.ServerAddress address = http.serverAddress();
                if (address.host() != null) {
                    attrs.put(Semconv.SERVER_ADDRESS, address.host());
                    if (address.port() != null) {
                        attrs.put(Semconv.SERVER_PORT, address.port());
                    }
                }
            }
            facts.attributes.putAll(attrs);
            span = tracer().spanBuilder(spanName(facts))
                    .setSpanKind(SpanKind.CLIENT)
                    .setParent(ambient)
                    .setAllAttributes(Attrs.toOtel(attrs))
                    .startSpan();
            context = ambient.with(span);
        }

        // The configured propagator writes the keys, so a deployment that uses another format
        // gets that format here too. The keys the propagator owns are overwritten: a stale
        // traceparent the caller copied from another message would break the trace in silence.
        // Every other key the caller set stays.
        TextMapPropagator propagator = propagator();
        Map<String, String> carrier = new LinkedHashMap<>();
        propagator.inject(context, carrier, MapSetter.INSTANCE);
        Set<String> owned = new HashSet<>(propagator.fields());
        Map<String, Object> newMeta = new LinkedHashMap<>();
        meta.forEach((key, value) -> {
            if (!owned.contains(key)) {
                newMeta.put(key, value);
            }
        });
        newMeta.putAll(carrier);
        Map<String, Object> wire = new LinkedHashMap<>(message);
        if (!newMeta.isEmpty()) {
            Map<String, Object> wireParams = new LinkedHashMap<>(params);
            wireParams.put("_meta", newMeta);
            wire.put("params", wireParams);
        }
        OutboundMessage outbound =
                new OutboundMessage(this, facts, span, context, transport, wire, traced, started);
        outbound.setRequestSize(wire);
        return outbound;
    }

    void learnFromReply(OutboundMessage op, Map<String, Object> reply) {
        if (reply == null) {
            return;
        }
        Map<String, Object> result = JsonValue.asObject(reply.get("result"));
        if (result == null) {
            return;
        }
        SessionState session = op.transport.session();
        String method = op.facts.method;
        String version = JsonValue.asStr(result.get("protocolVersion"));
        if (method.equals(Semconv.METHOD_INITIALIZE) && version != null) {
            session.protocolVersion = version;
        } else if (method.equals(Semconv.METHOD_TOOLS_LIST)) {
            List<Object> tools = JsonValue.asList(result.get("tools"));
            if (tools != null) {
                session.knownTools = Set.copyOf(ServerCore.namesIn(tools));
            }
        } else if (method.equals(Semconv.METHOD_PROMPTS_LIST)) {
            List<Object> prompts = JsonValue.asList(result.get("prompts"));
            if (prompts != null) {
                session.knownPrompts = Set.copyOf(ServerCore.namesIn(prompts));
            }
        }
    }

    @Override
    void recordMetrics(Operation op, double seconds) {
        SessionState session = op.transport.session();
        Map<String, Object> attrs = Instruments.metricAttributes(
                op.facts.attributes, session.knownTools, session.knownPrompts, domain.forMetrics(op.facts.domain));
        Instruments instruments = instruments();
        instruments.recordClientDuration(seconds, attrs);
        if (op.requestSize != null) {
            instruments.recordClientRequestSize(op.requestSize, attrs);
        }
        if (op.responseSize != null) {
            instruments.recordClientResponseSize(op.responseSize, attrs);
        }
    }

    /** Record the end of a client session. {@code error} is the exception that ended it, or null. */
    public void recordSessionEnd(TransportInfo transport, double seconds, Throwable error) {
        Map<String, Object> attrs = ServerCore.sessionAttributes(transport, error);
        HttpInfo http = transport.http();
        if (http != null) {
            HttpInfo.ServerAddress address = http.serverAddress();
            if (address.host() != null) {
                attrs.put(Semconv.SERVER_ADDRESS, address.host());
                if (address.port() != null) {
                    attrs.put(Semconv.SERVER_PORT, address.port());
                }
            }
        }
        instruments().recordClientSession(seconds, attrs);
    }
}
