// SPDX-License-Identifier: Apache-2.0
/**
 * `node --import @oodle-ai/sdk/mcp/register app.mjs` (or `-r` for a
 * CommonJS host): patch the MCP libraries as they load, with the global
 * tracer and meter providers.
 *
 * ESM modules load through a loader hook, which this module registers, so
 * one flag serves both module systems.
 */

import { createRequire, register } from "node:module";
import { pathToFileURL } from "node:url";
// The self-reference, not a relative path: the bundle of this entry must
// not carry a second copy of the module next to `@oodle-ai/sdk/mcp`.
import { OodleMcpInstrumentation } from "@oodle-ai/sdk/mcp";
import { registerInstrumentations } from "@opentelemetry/instrumentation";

const require = createRequire(import.meta.url);
register(pathToFileURL(require.resolve("@opentelemetry/instrumentation/hook.mjs")).href);

registerInstrumentations({ instrumentations: [new OodleMcpInstrumentation()] });
