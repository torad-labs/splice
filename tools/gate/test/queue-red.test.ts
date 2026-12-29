import { expect, test } from "bun:test";

// Throwaway: makes the trial branch red until a fix adds the file.
test("the fix is in", () => {
  const listed = Bun.spawnSync(["ls", import.meta.dir], { stdout: "pipe" }).stdout.toString();
  expect(listed).toContain("queue-fix.txt");
});
