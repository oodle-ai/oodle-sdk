// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from "tsup";

// One bundle per subpath export, as ESM and CommonJS, each with its own
// declaration file. The OpenTelemetry API stays external: the host and the
// SDK must share one copy of it, or the global tracer is not the same object.
export default defineConfig({
  entry: {
    index: "src/index.ts",
    "mcp/index": "src/mcp/index.ts",
  },
  format: ["esm", "cjs"],
  dts: true,
  sourcemap: true,
  clean: true,
  target: "node22",
  platform: "node",
  external: ["@opentelemetry/api"],
});
