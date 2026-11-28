# @oodle-ai/sdk (TypeScript)

OpenTelemetry instrumentation for MCP servers and clients, with agent intent
and agent feedback. The contract is in [`../spec/`](../spec/).

> **Status: in development.** Not on npm yet. This package holds the pure
> core of the MCP module and the golden-fixture harness; the hooks for the
> MCP libraries follow.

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

The runtime dependency is the OpenTelemetry API only. The SDK never creates
a tracer or meter provider: it uses the global ones, or the providers given
in the third constructor argument.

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
fixes with Biome.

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
