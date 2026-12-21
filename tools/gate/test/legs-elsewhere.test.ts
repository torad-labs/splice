// Pre-push legs sent through a runner: what the push learns from each way the runner can answer.
//
// The rule under test: only a complete, well-formed result line on the runner's stdout is a verdict. Everything else (a
// runner that is not installed, one that ends without the line, a short, garbled or malformed result) has judged
// nothing, and is reported as the runner's failure: never as a pass, and never as a leg's own red.
import { afterAll, describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { legsElsewhere } from "../src/lib/elsewhere.ts";

const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

const RUNNER = "runner-stub";
const PASS = ["sh", "-c", "echo walls hold"];
const FAIL = ["sh", "-c", "echo a rule is broken >&2; exit 3"];
const line = (value: unknown) => `splice-legs: ${Buffer.from(JSON.stringify(value)).toString("base64")}`;

/** A checkout that names a runner. [answer] is the runner's own shell body; `exec "$@"` runs the real remote command in
 *  place. [installed] false leaves the named runner off PATH. */
function checkout(answer: string, installed = true) {
  const dir = mkdtempSync(join(tmpdir(), "gate-legs-elsewhere-test-"));
  folders.push(dir);
  Bun.spawnSync(["git", "init", "-q", dir]);
  Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.gradleRunnerPortable", RUNNER]);
  mkdirSync(join(dir, "tools", "gate"), { recursive: true });
  writeFileSync(join(dir, "tools", "gate", "index.ts"), "");
  // The tree already has its dependencies, so the remote command installs nothing.
  mkdirSync(join(dir, "node_modules"));
  const bin = join(dir, "bin");
  mkdirSync(bin);
  symlinkSync(process.execPath, join(bin, "bun"));
  if (installed) writeFileSync(join(bin, RUNNER), `#!/bin/sh\n${answer}\n`, { mode: 0o755 });
  return { buildRoot: dir, env: { PATH: `${bin}:/usr/bin:/bin`, HOME: dir } };
}

describe("pre-push legs through a runner", () => {
  test("each leg comes back with its own status and output, in the order asked", async () => {
    const where = await legsElsewhere(checkout('exec "$@"'), [PASS, FAIL]);
    expect(where.kind).toBe("ran");
    if (where.kind !== "ran") return;
    expect(where.results.map((result) => result.status)).toEqual([0, 3]);
    expect(where.results[0]!.output).toContain("walls hold");
    expect(where.results[1]!.output).toContain("a rule is broken");
  });

  test("a runner's own notices on stderr do not hide the legs' verdict", async () => {
    const where = await legsElsewhere(checkout('echo "job queued" >&2; "$@"; status=$?; echo "splice-legs: job done" >&2; exit $status'), [PASS, FAIL]);
    expect(where.kind).toBe("ran");
    if (where.kind === "ran") expect(where.results.map((result) => result.status)).toEqual([0, 3]);
  });

  test("a runner the checkout names but PATH lacks judges nothing, and says which setting names it", async () => {
    const where = await legsElsewhere(checkout("", false), [PASS]);
    expect(where.kind).toBe("broken");
    if (where.kind === "broken") expect(where.why).toContain("splice.gradleRunnerPortable");
  });

  test("a runner that ends cleanly without the result line judges nothing", async () => {
    const where = await legsElsewhere(checkout("echo no worker took the job; exit 0"), [PASS]);
    expect(where.kind).toBe("broken");
    if (where.kind !== "broken") return;
    expect(where.why).toContain("before the legs reported a result");
    expect(where.output).toContain("no worker took the job");
  });

  test("the remote shell's own error is shown as the cause, not taken for a result", async () => {
    const where = await legsElsewhere(checkout('echo "legs-slot: 1: bun: not found" >&2; exit 127'), [PASS]);
    expect(where.kind).toBe("broken");
    if (where.kind !== "broken") return;
    expect(where.why).toContain("exited 127");
    expect(where.output).toContain("bun: not found");
  });

  test("a result with fewer legs than were asked is not a verdict on any of them", async () => {
    const where = await legsElsewhere(checkout(`echo '${line([{ status: 0, output: "", seconds: 1 }])}'`), [PASS, FAIL]);
    expect(where.kind).toBe("broken");
    if (where.kind === "broken") expect(where.why).toContain("cannot be read");
  });

  test("a garbled or malformed result is not a verdict", async () => {
    const garbled = await legsElsewhere(checkout("echo 'splice-legs: !!not-base64!!'"), [PASS]);
    expect(garbled.kind).toBe("broken");
    const noSeconds = await legsElsewhere(checkout(`echo '${line([{ status: 0 }])}'`), [PASS]);
    expect(noSeconds.kind).toBe("broken");
    const notAnInteger = await legsElsewhere(checkout(`echo '${line([{ status: "0", output: "", seconds: 1 }])}'`), [PASS]);
    expect(notAnInteger.kind).toBe("broken");
  });

  test("CI and a checkout that names no runner run the legs in place", async () => {
    const named = checkout('exec "$@"');
    expect((await legsElsewhere({ ...named, env: { ...named.env, CI: "1" } }, [PASS])).kind).toBe("here");
    Bun.spawnSync(["git", "-C", named.buildRoot, "config", "--local", "--unset", "splice.gradleRunnerPortable"]);
    expect((await legsElsewhere(named, [PASS])).kind).toBe("here");
  });
});
