// SPDX-License-Identifier: Apache-2.0
// The content rules that the fixtures state in Unicode code points, so a
// cut never splits a character that takes two UTF-16 units.

import { expect, test } from "vitest";
import { charCount, cut, dumps, Redactor } from "../src/core/content.js";

test("a limit counts code points, not UTF-16 units", () => {
  const text = "😀".repeat(5);
  expect(text.length).toBe(10);
  expect(charCount(text)).toBe(5);
  expect(cut(text, 3)).toBe(`${"😀".repeat(3)}... [cut from 5 chars]`);
});

test("a string within the limit stays as it is", () => {
  expect(cut("abc", 3)).toBe("abc");
});

test("a kept key wins over the credential suffix list", () => {
  const redactor = new Redactor([], ["page_token"]);
  expect(redactor.redact({ page_token: "p1", api_token: "t" })).toEqual({
    page_token: "p1",
    api_token: "[REDACTED]",
  });
});

test("a bearer value is redacted wherever it sits", () => {
  const redactor = new Redactor();
  expect(redactor.redact(["Bearer abc.def", "plain"])).toEqual(["[REDACTED]", "plain"]);
});

test("serialization is compact", () => {
  expect(dumps({ a: [1, "x"], b: null })).toBe('{"a":[1,"x"],"b":null}');
});
