// SPDX-License-Identifier: Apache-2.0
// The constants module and the spec name the same proposed names.

import { readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, test } from "vitest";
import * as semconv from "../src/core/semconv.js";
import { VERSION } from "../src/version.js";
import { SPEC_DIR } from "./harness.js";

function proposedInSpec(): Set<string> {
  const text = readFileSync(join(SPEC_DIR, "mcp", "attributes.md"), "utf8");
  const section = (text.split("## 11. Proposed names", 2)[1] ?? "").split(
    "### Hosts with names of their own",
    2,
  )[0] as string;
  return new Set(
    [...section.matchAll(/^\| `([a-z_.]+)` \|/gm)].map((m) => m[1] as string),
  );
}

test("the proposed names equal the spec table", () => {
  expect(proposedInSpec()).toEqual(new Set(semconv.PROPOSED));
});

test("no constant carries a vendor prefix", () => {
  const values = Object.entries(semconv)
    .filter(([key, value]) => key === key.toUpperCase() && typeof value === "string")
    .map(([, value]) => value as string);
  expect(values.length).toBeGreaterThan(0);
  expect(values.filter((v) => v.startsWith("oodle."))).toEqual([]);
});

test("every proposed name is an SDK attribute or a signal", () => {
  for (const name of semconv.PROPOSED) {
    if (!semconv.PROPOSED_SIGNALS.has(name)) {
      expect(semconv.SDK_SPAN_ATTRIBUTES.has(name), name).toBe(true);
    }
  }
});

test("the version constant equals package.json", () => {
  const pkg = JSON.parse(
    readFileSync(fileURLToPath(new URL("../package.json", import.meta.url)), "utf8"),
  ) as { version: string };
  expect(VERSION).toBe(pkg.version);
});
