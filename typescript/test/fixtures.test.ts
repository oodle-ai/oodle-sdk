// SPDX-License-Identifier: Apache-2.0
// Every golden fixture in spec/fixtures runs through the core.

import { basename } from "node:path";
import { describe, test } from "vitest";
import { check, fixturePaths, readFixture, runFixture } from "./harness.js";

describe("golden fixtures", () => {
  const paths = fixturePaths();
  test("the spec directory has fixtures", () => {
    if (paths.length === 0) {
      throw new Error("no fixtures found");
    }
  });
  test.each(paths.map((p) => [basename(p, ".json"), p]))("%s", async (_name, path) => {
    const fixture = readFixture(path);
    check(fixture, await runFixture(fixture));
  });
});
