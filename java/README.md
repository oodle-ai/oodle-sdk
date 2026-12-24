# ai.oodle:oodle-sdk (Java)

OpenTelemetry instrumentation for [Model Context Protocol](https://modelcontextprotocol.io)
servers and clients built on the
[MCP Java SDK](https://java.sdk.modelcontextprotocol.io/latest/overview/),
with agent intent and agent feedback. Part of the
[Oodle SDK](https://github.com/oodle-ai/oodle-sdk); the Python package is
[`oodle-sdk`](https://pypi.org/project/oodle-sdk/) and the TypeScript package
is `@oodle-ai/sdk`.

- One `SERVER` span per request and one `CLIENT` span per call, named and
  labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md),
  and the `mcp.*.operation.duration`, `mcp.*.session.duration`,
  `mcp.*.request.size` and `mcp.*.response.size` metrics.
- Trace context from the client to the server in `params._meta`: an agent's
  prompt and every tool call it makes are one trace, also over stdio and
  across languages.
- An optional `intent` argument on each tool (`gen_ai.tool.call.intent`) and
  the `report_bug` and `request_feature` tools (`gen_ai.feedback.*`).
- Works with `io.modelcontextprotocol.sdk:mcp-core` 2.2 and later: the
  2025-11-25 API (`io.modelcontextprotocol.server` and `client`, over stdio,
  SSE, streamable HTTP and stateless HTTP) and the 2026-07-28 API
  (`io.modelcontextprotocol.modern`). Java 17 and later.

## Install

```xml
<dependency>
  <groupId>ai.oodle</groupId>
  <artifactId>oodle-sdk</artifactId>
  <version>0.1.0</version>
</dependency>
<!-- Next to the MCP SDK you have, and an OpenTelemetry SDK with an exporter. -->
```

Gradle: `implementation("ai.oodle:oodle-sdk:0.1.0")`. The package is on
[Maven Central](https://central.sonatype.com/artifact/ai.oodle/oodle-sdk).

The only runtime dependency is `io.opentelemetry:opentelemetry-api` 1.32 or
later. `mcp-core` and the servlet API are optional: the host brings them.

## Quickstart

```java
import ai.oodle.sdk.mcp.McpConfig;
import ai.oodle.sdk.mcp.OodleMcp;
import ai.oodle.sdk.mcp.OodleMcpServlet;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;

// Standard OpenTelemetry setup first (the agent, autoconfigure or
// OpenTelemetrySdk.builder().buildAndRegisterGlobal()): the SDK uses the
// global OpenTelemetry.

var transport = HttpServletStreamableServerTransportProvider.builder()
        .mcpEndpoint("/mcp")
        // The HTTP request of each message: headers, peer address, traceparent.
        .contextExtractor(OodleMcpServlet.contextExtractor())
        .build();

var config = McpConfig.builder()
        .feedback(McpConfig.FeedbackConfig.builder().team("the weather team").build())
        .build();

// One call: spans, metrics, the intent argument and the feedback tools.
var server = McpServer.sync(OodleMcp.instrument(transport, config))
        .serverInfo("weather", "1.0.0")
        .toolCall(forecastTool, (exchange, request) -> forecast(request))
        .build();
// Register `transport` itself as the servlet, as before.
```

`OodleMcp.instrument` wraps the object the MCP library hands messages to and
gives back an object of the same type. Wrap the object before the library
gets it:

| MCP Java SDK | Wrap |
| --- | --- |
| `McpServer.sync/async(provider)`, stdio and SSE | the `McpServerTransportProvider` |
| `McpServer.sync/async(provider)`, streamable HTTP | the `McpStreamableServerTransportProvider` |
| `McpServer.sync/async(transport)`, stateless HTTP | the `McpStatelessServerTransport` |
| `io.modelcontextprotocol.modern.server.McpServer.builder()...build()` | the `McpRequestManager` it builds, before a transport gets it |
| `McpClient.sync/async(transport)`, both APIs | the client transport, with `OodleMcp.instrumentClient` |

A second call on a wrapped object gives the same object back, so a server
never gets two spans for one message.

```java
// The 2026-07-28 API.
McpRequestManager server = OodleMcp.instrument(McpServer.builder()
        .serverInfo(Implementation.builder("weather", "1.0.0").build())
        .feature(ToolsFeature.ofSync(tools))
        .build());
HttpServletMcpTransport.builder(server)
        .contextExtractor(OodleMcpServlet.contextExtractor())
        .build();

// A client, of either API.
var client = McpClient.sync(OodleMcp.instrumentClient(transport)).build();
```

A synchronous tool handler runs in the server span: the SDK installs a
Reactor schedule hook that carries the OpenTelemetry context to the thread
that runs the handler, so the HTTP and database spans the handler makes are
children of the request span.

`OodleMcp.Options` gives the rest: `config(McpConfig)`,
`openTelemetry(CoreOptions.of(openTelemetry))` (the global one by default),
`jsonMapper(McpJsonMapper)`, and for a client `serverUrl(String)` (the server
address on the client span when the SDK cannot read it from the transport)
and `transport(TransportInfo.Kind)`.

## Configuration

The names are the ones of the root README in `camelCase`, on
`McpConfig.builder()`: `captureContent`, `captureToolDefinitions`, `maxContentChars`, `redactKeys`,
`keepKeys`, `traceNotifications`, `augmentInstructions`, `intent`
(`McpConfig.IntentConfig.builder()`), `feedback`
(`McpConfig.FeedbackConfig.builder()`), `attributes`, `attributesProvider`,
`baggageAttributes` and `metricAttributes`. The environment variables are
the same, and as in the other languages they can only turn a feature off.

```java
McpConfig.builder()
        .attributes(Map.of("deployment.environment.name", "production"))
        .attributesProvider(request -> Map.of(
                "example.tenant", request.headers().getOrDefault("x-tenant", "unknown")))
        .metricAttributes(List.of("example.tenant"))
        .build();
```

An `attributesProvider` that throws or returns `null` never fails the call;
the span then has no attributes from it.

## Hosts that run tools behind a wrapper

A host whose agent reaches the real tools through one wrapper tool gets one
request span named after the wrapper. `OodleMcp.serverCore(wrapper)` gives
the core behind a wrapper that `instrument` returned; the core gives the
rest:

```java
var wrapped = OodleMcp.instrument(transport, config);
ServerCore core = OodleMcp.serverCore(wrapped);

// In the handler of the wrapper tool:
String intent = core.intent().take(tool, args);  // an intent inside the nested arguments
if (intent != null) {
    core.setIntent(intent);
}
if (core.feedback().toolNames().contains(tool)) {
    // A feedback tool reached through the wrapper: the same span, counter,
    // log line and hook as a direct call.
    return core.recordFeedback(tool, args, null);
}
return core.toolSpan(tool, args, run -> {  // one execute_tool span per real tool
    Object result = runTool(tool, args);
    run.setResult(result);
    return result;
});
```

`ai.oodle.sdk.Semconv` names every attribute, event and metric the SDK
records, so a host that reads or writes them imports them from one place.

## The core

`ServerCore` and `ClientCore` in `ai.oodle.sdk.mcp` do not import the MCP
library. A hook for another library gives the core each JSON-RPC message as
a `Map` with a `TransportInfo` (one `SessionState` per connection), runs the handler in `inbound.context`, and
gives the core the reply:

```java
InboundMessage inbound = core.receive(message, TransportInfo.stdio(session));
Map<String, Object> reply;
try (Scope ignored = inbound.context().makeCurrent()) {
    reply = inbound.dispatch() == null ? null : handle(inbound.dispatch());
}
Map<String, Object> wireReply = inbound.complete(reply);
```

## Logging

The SDK writes one INFO line per feedback report (logger
`oodle_sdk.mcp.feedback`) and WARNING lines about configuration faults and
about faults of its own (logger `oodle_sdk.mcp`), through
`java.util.logging`. A fault in the SDK never fails a call: the message then
goes through without a span, and the SDK logs the fault at most once a
minute.

## Develop

```
cd java
mvn test                      # fixtures, unit tests, live tests of both APIs
mvn spotless:check            # format (spotless:apply fixes it)
mvn install -DskipTests       # into the local Maven repository
mvn test -Dotel.version=1.69.1 -Dmcp.version=2.2.0
```

JDK 17 or later; Maven 3.9. `FixturesTest` runs every golden fixture in
`../spec/fixtures`; change a fixture before you change behaviour. The live
tests in `src/test/java/ai/oodle/sdk/mcp/live` start real servers and
clients of the MCP Java SDK over stdio pipes and over HTTP on an embedded
Tomcat.

## License

Apache License 2.0. See [LICENSE](../LICENSE) and [NOTICE](../NOTICE); the jar carries both in
`META-INF`.
