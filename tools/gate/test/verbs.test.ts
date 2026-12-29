// The gate CLI's dispatch: a word that is no verb is a usage error, whatever JavaScript has under that name.
import { expect, test } from "bun:test";
import { join } from "node:path";

test("a word that is no verb is refused with the list of verbs", () => {
  for (const verb of ["no-such-verb", "constructor", "toString"]) {
    const ran = Bun.spawnSync([process.execPath, join(import.meta.dir, "..", "index.ts"), verb], { stdout: "pipe", stderr: "pipe" });
    expect(ran.exitCode).toBe(2);
    expect(ran.stderr.toString()).toContain(`no such verb "${verb}" — expected one of ci, run, slot,`);
  }
});
