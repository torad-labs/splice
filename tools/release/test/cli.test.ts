// `bun tools/release <verb>` runs a verb of its own table and nothing else.
import { expect, test } from "bun:test";
import { join } from "node:path";

const REPO = join(import.meta.dir, "..", "..", "..");

function release(...argv: string[]) {
  const run = Bun.spawnSync([process.execPath, "tools/release", ...argv], { cwd: REPO, stdout: "pipe", stderr: "pipe" });
  return { code: run.exitCode, stdout: run.stdout.toString(), stderr: run.stderr.toString() };
}

test("a word every object inherits is an unknown verb, answered with the verbs there are", () => {
  for (const word of ["constructor", "toString", "hasOwnProperty"]) {
    const run = release(word);
    expect(run.code, run.stderr).toBe(2);
    expect(run.stderr).toContain(`release: no such verb "${word}" — expected one of accept, beta, `);
  }
});

test("help lists the verbs, and a verb gets the arguments after it", () => {
  const help = release("--help");
  expect(help.code).toBe(0);
  expect(help.stdout).toContain("  promote ");
  const promote = release("promote", "--now", "please");
  expect(promote.code).toBe(1);
  expect(promote.stderr).toContain("release promote: takes no arguments (got --now please)");
});
