// SPDX-License-Identifier: Apache-2.0
// The live suite on @modelcontextprotocol/sdk 1.x.

import * as clientModule from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import * as serverModule from "@modelcontextprotocol/sdk/server/index.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { WebStandardStreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/webStandardStreamableHttp.js";
import type { TracerProvider } from "@opentelemetry/api";
import { z } from "zod";
import {
  type ClientLike,
  type LiveLib,
  liveSuite,
  makeTools,
  type ServerHandle,
} from "./suite.js";

function makeServer(tracerProvider: TracerProvider): ServerHandle {
  const server = new McpServer({ name: "live", version: "0" });
  const { tools, waitUntilInside, release } = makeTools(tracerProvider);
  server.registerTool("add", { inputSchema: { a: z.number(), b: z.number() } }, (args) =>
    tools.add(args),
  );
  server.registerTool("fail", { inputSchema: { message: z.string() } }, (args) =>
    tools.fail(args),
  );
  server.registerTool("nested", {}, () => tools.nested());
  server.registerTool("wait", { inputSchema: { tag: z.string() } }, (args) =>
    tools.wait(args),
  );
  return {
    high: server,
    connect: (transport) => server.connect(transport as InMemoryTransport),
    close: () => server.close(),
    waitUntilInside,
    release,
  };
}

const lib: LiveLib = {
  name: "@modelcontextprotocol/sdk 1.x",
  makeServer,
  makeClient: () =>
    new clientModule.Client({ name: "live-client", version: "0" }) as ClientLike,
  // 1.x takes the result schema as the second argument.
  callToolWith: (client, params, signal) =>
    (client as clientModule.Client).callTool(params, undefined, { signal }),
  pair: () => InMemoryTransport.createLinkedPair(),
  webTransport: (options) => new WebStandardStreamableHTTPServerTransport(options),
  nodeTransport: (options) => new StreamableHTTPServerTransport(options),
  serverModule,
  clientModule,
};

liveSuite(lib);
