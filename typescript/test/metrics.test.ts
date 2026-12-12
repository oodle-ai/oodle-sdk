// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from "vitest";
import * as semconv from "../src/core/semconv.js";
import { ClientNames, MAX_CLIENT_NAMES } from "../src/mcp/metrics.js";

describe("ClientNames", () => {
  it("keeps the first names and folds the rest into _OTHER", () => {
    const names = new ClientNames(2);
    expect(names.admit("claude-code")).toBe("claude-code");
    expect(names.admit("cursor")).toBe("cursor");
    expect(names.admit("made-up-1")).toBe(semconv.OTHER);
    expect(names.admit("made-up-2")).toBe(semconv.OTHER);
  });

  it("keeps a kept name after the limit", () => {
    const names = new ClientNames(1);
    expect(names.admit("claude-code")).toBe("claude-code");
    expect(names.admit("cursor")).toBe(semconv.OTHER);
    expect(names.admit("claude-code")).toBe("claude-code");
  });

  it("keeps twenty names by default", () => {
    const names = new ClientNames();
    const kept = Array.from({ length: MAX_CLIENT_NAMES + 5 }, (_, i) =>
      names.admit(`client-${i}`),
    );
    expect(MAX_CLIENT_NAMES).toBe(20);
    expect(kept.slice(0, 20)).toEqual(
      Array.from({ length: 20 }, (_, i) => `client-${i}`),
    );
    expect(kept.slice(20)).toEqual(Array(5).fill(semconv.OTHER));
  });
});
