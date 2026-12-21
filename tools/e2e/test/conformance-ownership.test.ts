// The conformance run sends the daemon's management key to ports it picked and released before Java bound them, so a
// stranger answering on the control port must stop the run before any key leaves, and nothing the run began may stay
// behind: not the child, not its home.
import { expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { isErrno } from "../../gate/src/lib/handled-error.ts";
import { HARNESS_EXIT } from "../src/commands/conformance.ts";

// A stand-in `java`: it binds the configured control port itself and answers /health as a process that is not itself.
const STRANGER = String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const here = import.meta.dir;
const port = Number(/control_port = (\d+)/.exec(readFileSync(process.env.SPLICE_CONFIG, "utf8"))[1]);
writeFileSync(join(here, "stub.pid"), String(process.pid));
Bun.serve({ hostname: "127.0.0.1", port, fetch(req) {
  appendFileSync(join(here, "seen.log"), new URL(req.url).pathname + " " + (req.headers.get("authorization") ?? "-") + "\n");
  return Response.json({ ok: true, pid: 1 });
} });
`;

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    throw err;
  }
}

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
