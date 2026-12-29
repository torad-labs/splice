// The conformance run sends the daemon's management key to ports it picked and released before Java bound them, so a
// stranger answering on the control port must stop the run before any key leaves, and nothing the run began may stay
// behind: not the child, not its home.
import { expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { alive, STRANGER } from "../fixtures/control-port-stranger.ts";
import { HARNESS_EXIT } from "../src/commands/conformance.ts";

test("a stranger on the control port stops the run before any key is sent; the child and the home are gone", async () => {
  const scratch = mkdtempSync(join(tmpdir(), "conformance-ownership-"));
  try {
    const bin = join(scratch, "bin");
    const scratchTmp = join(scratch, "tmp");
    mkdirSync(bin);
    mkdirSync(scratchTmp);
    writeFileSync(join(bin, "stub.ts"), STRANGER);
    writeFileSync(join(bin, "java"), `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(join(bin, "stub.ts"))} "$@"\n`);
    chmodSync(join(bin, "java"), 0o755);
    const jar = join(scratch, "candidate.jar");
    writeFileSync(jar, "");

    const run = Bun.spawn([process.execPath, join(import.meta.dir, "../index.ts"), "conformance", "--artifact", jar], {
      env: { PATH: `${bin}:/usr/bin:/bin`, HOME: scratch, TMPDIR: scratchTmp },
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stdout, stderr] = await Promise.all([run.exited, new Response(run.stdout).text(), new Response(run.stderr).text()]);

    expect(code).toBe(HARNESS_EXIT);
    expect(stdout + stderr).toContain("control port belongs to a different process");
    // Only the unauthenticated health question reached the stranger.
    expect(readFileSync(join(bin, "seen.log"), "utf8").trim().split("\n").every((line) => line === "/health -")).toBe(true);
    expect(alive(Number(readFileSync(join(bin, "stub.pid"), "utf8")))).toBe(false);
    expect(readdirSync(scratchTmp).filter((name) => name.startsWith("splice-conformance-"))).toEqual([]);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});
