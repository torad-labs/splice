// Throwaway: half of a made-up clash for `gate batch`. It passes until another pull request adds a second file.
import { expect, test } from "bun:test";

test("the proof folder holds one file", () => {
  const listed = Bun.spawnSync(["ls", `${import.meta.dir}/batch-proof`], { stdout: "pipe" }).stdout.toString();
  expect(listed).toBe("one.txt\n");
});
