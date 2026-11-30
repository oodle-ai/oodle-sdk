# @oodle-ai/sdk (TypeScript)

OpenTelemetry instrumentation for MCP servers and clients, with agent intent
and agent feedback. The contract is in [`../spec/`](../spec/).

> **Status: in development.** Not on npm yet.

## Use

One server, by hand:

```ts
import { instrumentMcpServer } from "@oodle-ai/sdk/mcp";

const server = new McpServer({ name: "weather", version: "1.0.0" });
instrumentMcpServer(server, { feedback: { team: "the weather team" } });
```

`instrumentMcpServer` takes a `McpServer` or a low-level `Server` of
`@modelcontextprotocol/sdk` 1.x or `@modelcontextprotocol/server` 2.x;
`instrumentMcpClient(client, config, { serverUrl })` takes a `Client`. Both
use the global tracer and meter providers, or the providers given in the
third argument.

Every server and client in the process, with the OpenTelemetry Node SDK:

```ts
import { NodeSDK } from "@opentelemetry/sdk-node";
import { OodleMcpInstrumentation } from "@oodle-ai/sdk/mcp";

new NodeSDK({ instrumentations: [new OodleMcpInstrumentation()] }).start();
```

or without a code change:
`node --import @oodle-ai/sdk/mcp/register server.mjs` (also `-r` for a
CommonJS host). The register entry installs the ESM loader hook of
`@opentelemetry/instrumentation` itself. The instrumentation patches the
libraries as they load, so it must be registered before the first `import`
of an MCP library.

Each request gives one SERVER span on the server and one CLIENT span on the
client, joined through `params._meta`. The handler runs in the context of
the server span, so the spans it starts, also after an `await`, are its
children.

## The core

`@oodle-ai/sdk/mcp` exports `ServerCore` and `ClientCore`. A library hook
gives the core each JSON-RPC message with the transport facts, runs the
handler in the context the core returns, and gives the core the reply:

```ts
import { context } from "@opentelemetry/api";
import { ServerCore, ServerRegistry, TransportInfo } from "@oodle-ai/sdk/mcp";

const core = new ServerCore(
  { feedback: { team: "the weather team" } },
  new ServerRegistry({ tools: () => registeredToolNames() }),
);

const inbound = core.receive(message, new TransportInfo({ kind: "stdio" }));
const reply = await context.with(inbound.context, () =>
  inbound.dispatch ? handle(inbound.dispatch) : undefined,
);
const wireReply = inbound.complete(reply);
```

`inbound.dispatch` is the request the handler must see (the intent argument
removed); it is `undefined` when the core answered the request itself (a
feedback tool), and `inbound.complete()` then returns that answer.
`core.toolSpan(name, args, fn)` opens an `execute_tool {name}` span for a
host that runs tools behind a wrapper tool.

The runtime dependencies are `@opentelemetry/instrumentation` (the zero-code
mode) and `require-in-the-middle` (the `require` hook for
`@modelcontextprotocol/sdk` 1.x, whose package has no root export for the
shared hook to resolve). `@opentelemetry/api` is a peer dependency, pinned to
the minor that `@opentelemetry/instrumentation` 0.301 supports: the host and
the SDK must share one copy of the API, or the global tracer is not the same
object. The SDK never creates a tracer or meter provider: it uses the global
ones, or the providers given in the third constructor argument.

## Develop

```
cd typescript
npm ci
npm test
npm run lint && npm run typecheck
npm run build
```

Node 22.15 or later. The fixture tests read `../spec/fixtures/*.json`;
change a fixture before you change behaviour. `npm run format` formats and
fixes with Biome. After `npm run build`, `node bench/overhead.mjs` measures
the latency the SDK adds to one tool call.

## Content capture is on by default

The SDK records tool arguments, tool results, prompt arguments and resource
contents on spans, cut to `maxContentChars` and with credential-like keys
redacted. `{ captureContent: false }`, `OODLE_MCP_CAPTURE_CONTENT=false` or
`OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT=false` turns it off.

## Logging

The SDK writes one INFO line per feedback report (logger
`oodle_sdk.mcp.feedback`) and WARNING lines about configuration faults
(logger `oodle_sdk.mcp`). By default they go to the OpenTelemetry `diag`
logger, which is silent until the host enables it. `setLogSink` from
`@oodle-ai/sdk` routes them anywhere else.
