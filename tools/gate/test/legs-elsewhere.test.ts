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

  test("a push's legs take the runner named for short jobs, when there is one", async () => {
    const run = checkout("exit 1");
    writeFileSync(join(run.buildRoot, "bin", "short-stub"), '#!/bin/sh\nexec "$@"\n', { mode: 0o755 });
    Bun.spawnSync(["git", "-C", run.buildRoot, "config", "--local", "splice.gradleRunnerShort", "short-stub"]);
    const where = await legsElsewhere(run, [PASS]);
    expect(where.kind === "ran" && where.results.map((result) => result.status)).toEqual([0]);
  });

  test("a runner's own notices on stderr do not hide the legs' verdict", async () => {
    const where = await legsElsewhere(checkout('echo "job queued" >&2; "$@"; status=$?; echo "splice-legs: job done" >&2; exit $status'), [PASS, FAIL]);
    expect(where.kind).toBe("ran");
    if (where.kind === "ran") expect(where.results.map((result) => result.status)).toEqual([0, 3]);
  });

  test("a runner that ends cleanly without the result line judges nothing", async () => {
    const where = await legsElsewhere(checkout("echo no worker took the job; exit 0"), [PASS]);
    expect(where.kind).toBe("broken");
    if (where.kind !== "broken") return;
    expect(where.why).toContain("before the legs reported a result");
    expect(where.output).toContain("no worker took the job");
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

});
