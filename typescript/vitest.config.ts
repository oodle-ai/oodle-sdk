// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    include: ["test/**/*.test.ts"],
    setupFiles: ["test/setup.ts"],
    // The fixture harness swaps the global propagator and the log sink;
    // one worker keeps those globals to one test at a time.
    fileParallelism: false,
    environment: "node",
  },
});
