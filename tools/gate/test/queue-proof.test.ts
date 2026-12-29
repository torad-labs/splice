// Throwaway: half of a made-up clash for the merge queue trial.
import { expect, test } from "bun:test";

test("the proof folder holds one file", () => {
  const listed = Bun.spawnSync(["ls", `${import.meta.dir}/queue-proof`], { stdout: "pipe" }).stdout.toString();
  expect(listed).toBe("one.txt\\n");
});
