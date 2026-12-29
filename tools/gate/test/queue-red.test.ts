import { existsSync } from "node:fs";
import { expect, test } from "bun:test";

// Throwaway: makes the trial branch red until a fix adds the file.
test("the fix is in", () => {
  expect(existsSync(`${import.meta.dir}/queue-fix.txt`)).toBe(true);
});
