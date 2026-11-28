// SPDX-License-Identifier: Apache-2.0
// The live suite on @modelcontextprotocol/server and client 2.x.

import * as clientModule from "@modelcontextprotocol/client";
import * as serverModule from "@modelcontextprotocol/server";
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
  const server = new serverModule.McpServer({ name: "live", version: "0" });
  const { tools, waitUntilInside, release } = makeTools(tracerProvider);
  server.registerTool(
    "add",
    { inputSchema: z.object({ a: z.number(), b: z.number() }) },
    (args) => tools.add(args),
  );
  server.registerTool(
    "fail",
    { inputSchema: z.object({ message: z.string() }) },
    (args) => tools.fail(args),
  );
  server.registerTool("nested", {}, () => tools.nested());
  server.registerTool("wait", { inputSchema: z.object({ tag: z.string() }) }, (args) =>
    tools.wait(args),
  );
  return {
    high: server,
    connect: (transport) => server.connect(transport as serverModule.InMemoryTransport),
    close: () => server.close(),
    waitUntilInside,
    release,
  };
}

const lib: LiveLib = {
  name: "@modelcontextprotocol/server and client 2.x",
  makeServer,
  makeClient: () =>
    new clientModule.Client({ name: "live-client", version: "0" }) as ClientLike,
  pair: () => serverModule.InMemoryTransport.createLinkedPair(),
  callToolWith: (client, params, signal) =>
    (client as clientModule.Client).callTool(params, { signal }),
  webTransport: (options) =>
    new serverModule.WebStandardStreamableHTTPServerTransport(options),
  serverModule,
  clientModule,
};

liveSuite(lib);
