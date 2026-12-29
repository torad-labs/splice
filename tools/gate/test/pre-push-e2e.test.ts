// End to end: a real `git push` through the hook `bun tools/gate hook install` writes, into a bare remote, from a scratch
// copy of this tree. Nothing here calls the hook's functions: git starts the shim, the shim starts this tree's gate, and
// the push's exit status and git's stderr are the verdict, as a session sees them.
//
// The scratch repository names a runner (`splice.gradleRunnerPortable`), as a checkout that sends its runs elsewhere does. The
// runner is a stand-in that records each command it is handed and runs it in place, so the proof covers where the legs run
// without needing a build machine.
import { afterAll, beforeAll, beforeEach, describe, expect, setDefaultTimeout, test } from "bun:test";
import { chmodSync, cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { workingTreeFiles } from "../src/lib/sources.ts";
import { layout } from "../src/lib/repo.ts";
import { CLEAN, TARGET, VIOLATION } from "./l3-probe.ts";

// The hooks here build and remove whole checkouts: on a busy runner one took bun's whole five seconds, three times in December.
setDefaultTimeout(60_000);

const { repoRoot } = layout();
const PUSH_TIMEOUT_MS = 600_000;
const IDENTITY = ["-c", "user.name=test", "-c", "user.email=test@test", "-c", "commit.gpgsign=false"] as const;

let home = "";
let scratch = "";
let runnerLog = "";

/** The environment a session's push runs in, minus what would make it a CI run or point git elsewhere. */
function pushEnv(): Record<string, string> {
  const env: Record<string, string> = {};
  for (const [key, value] of Object.entries(Bun.env)) {
    if (typeof value === "string" && !key.startsWith("GIT_") && key !== "CI" && key !== "GITHUB_ACTIONS") env[key] = value;
  }
  return { ...env, HOME: home, XDG_STATE_HOME: join(home, ".local", "state") };
}

function git(args: readonly string[], cwd: string = scratch): string {
  const proc = Bun.spawnSync(["git", ...IDENTITY, ...args], { cwd, env: pushEnv(), stdout: "pipe", stderr: "pipe" });
  if (proc.exitCode !== 0) throw new Error(`git ${args.join(" ")}: ${proc.stderr.toString()}`);
  return proc.stdout.toString();
}

function runner(script: string): void {
  const path = join(home, "runner");
  writeFileSync(path, `#!/bin/sh\n${script}\n`);
  chmodSync(path, 0o755);
  git(["config", "--local", "splice.gradleRunnerPortable", `${path} --`]);
}

/** A branch off main with one commit that writes [file], pushed through the installed hook. The commit is made with no hooks:
 *  the pre-commit walls would refuse a planted violation before the push this test is about ever ran. */
function push(branch: string, file: string, content: string): { status: number; stderr: string } {
  git(["checkout", "-q", "-f", "-B", branch, "main"]);
  git(["clean", "-q", "-fd"]);
  mkdirSync(dirname(join(scratch, file)), { recursive: true });
  writeFileSync(join(scratch, file), content);
  git(["add", "--", file]);
  git(["-c", `core.hooksPath=${join(home, "no-hooks")}`, "commit", "-q", "-m", `chore(test): ${branch}`]);
  const proc = Bun.spawnSync(["git", "push", "origin", `HEAD:refs/heads/${branch}`], { cwd: scratch, env: pushEnv(), stdout: "pipe", stderr: "pipe" });
  return { status: proc.exitCode ?? 1, stderr: proc.stdout.toString() + proc.stderr.toString() };
}

beforeAll(() => {
  home = mkdtempSync(join(tmpdir(), "splice-push-e2e-"));
  scratch = join(home, "repo");
  runnerLog = join(home, "runner.log");
  for (const file of workingTreeFiles(repoRoot)) {
    if (file.startsWith("node_modules/")) continue;
    const from = join(repoRoot, file);
    mkdirSync(dirname(join(scratch, file)), { recursive: true });
    cpSync(from, join(scratch, file), { verbatimSymlinks: true });
  }
  symlinkSync(join(repoRoot, "node_modules"), join(scratch, "node_modules"));
  git(["init", "-q", "-b", "main"]);
  git(["add", "-A"]);
  git(["commit", "-q", "-m", "chore(test): scratch base"]);
  git(["clone", "-q", "--bare", scratch, join(home, "remote.git")], home);
  git(["remote", "add", "origin", join(home, "remote.git")]);
  git(["fetch", "-q", "origin"]);
  const install = Bun.spawnSync(["bun", "tools/gate", "hook", "install"], { cwd: scratch, env: pushEnv(), stdout: "pipe", stderr: "pipe" });
  if (install.exitCode !== 0) throw new Error(`hook install: ${install.stderr.toString()}`);
}, PUSH_TIMEOUT_MS);

// Each test starts with the runner that works and no record of what an earlier push sent through it.
beforeEach(() => {
  rmSync(runnerLog, { force: true });
  runner(`echo "$*" >> '${runnerLog}'\n[ "$1" = "--" ] && shift\nexec "$@"`);
});

afterAll(() => {
  if (home !== "") rmSync(home, { recursive: true, force: true });
});

describe("a push through the installed hook", () => {
  test("GREEN: a clean change is pushed", () => {
    // A workflow file sends the no-Python wall through the runner and leaves the ast-grep walls out: the RED case below runs those,
    // and with them here any wall that was red elsewhere in the tree turned this test red too, on nine branches in December.
    const { status, stderr } = push("feat/clean", ".github/e2e-probe.yml", "clean: true\n");
    expect(stderr).toContain("PRE-PUSH: SENT");
    expect(status).toBe(0);
    expect(git(["ls-remote", "origin", "refs/heads/feat/clean"])).not.toBe("");
  }, PUSH_TIMEOUT_MS);

  test("RED: a planted rule violation blocks the push", () => {
    const { status, stderr } = push("feat/rule", TARGET, VIOLATION);
    expect(stderr).toContain("PRE-PUSH: FAIL");
    expect(stderr).toMatch(/✗ gateRules \(exit [1-9]/);
    expect(status).not.toBe(0);
    expect(git(["ls-remote", "origin", "refs/heads/feat/rule"])).toBe("");
  }, PUSH_TIMEOUT_MS);

  test("RED: a planted Python file blocks the push", () => {
    const { status, stderr } = push("feat/python", "tools/probe.py", 'print("hi")\n');
    expect(stderr).toContain("PRE-PUSH: FAIL");
    expect(stderr).toMatch(/✗ noPython \(exit [1-9]/);
    expect(status).not.toBe(0);
    expect(git(["ls-remote", "origin", "refs/heads/feat/python"])).toBe("");
  }, PUSH_TIMEOUT_MS);
});

describe("a commit through the installed hook", () => {
  test("RED: a staged dependency the module law forbids blocks the commit, though the worktree no longer holds it", () => {
    git(["checkout", "-q", "-f", "-B", "feat/module-law", "main"]);
    const script = join(scratch, "core", "build.gradle.kts");
    const lawful = readFileSync(script, "utf8");
    writeFileSync(script, `${lawful}\ndependencies {\n    implementation(project(":app"))\n}\n`);
    git(["add", "--", "core/build.gradle.kts"]);
    writeFileSync(script, lawful);
    const proc = Bun.spawnSync(["git", ...IDENTITY, "commit", "-q", "-m", "chore(test): a forbidden dependency"], { cwd: scratch, env: pushEnv(), stdout: "pipe", stderr: "pipe" });
    expect(proc.stderr.toString()).toContain("MODULE LAW: :core may not depend on :app");
    expect(proc.exitCode).not.toBe(0);
    expect(git(["rev-parse", "HEAD"])).toBe(git(["rev-parse", "main"]));
  }, PUSH_TIMEOUT_MS);
});

describe("where the push's legs run on a machine that names a runner", () => {
  test("the ast-grep walls and the no-Python wall go through the runner; the commit's title stays here", () => {
    // A Kotlin file is an input of both walls. Whether the push passes is the tests' above: this one reads where the walls ran.
    push("feat/routing", TARGET, CLEAN);
    const log = readFileSync(runnerLog, "utf8");
    expect(log).toContain('["bun","tools/gate","rules"]');
    expect(log).toContain('["bun","tools/gate","no-python"]');
    expect(log).not.toContain('"tools/gate","title"');
  }, PUSH_TIMEOUT_MS);

  test("RED: a runner that fails before the legs run is reported as the runner's failure, not as a rule violation or a pass", () => {
    runner("echo 'runner: no machine accepted the job' >&2\nexit 1");
    const { status, stderr } = push("feat/runner-down", "tools/probe2.py", 'print("hi")\n');
    expect(stderr).toContain("could not run off this machine");
    expect(stderr).toContain("runner: no machine accepted the job");
    expect(stderr).not.toContain("PRE-PUSH: PASS");
    expect(stderr).not.toMatch(/✗ noPython \(exit/);
    expect(status).not.toBe(0);
    expect(git(["ls-remote", "origin", "refs/heads/feat/runner-down"])).toBe("");
  }, PUSH_TIMEOUT_MS);

  test("RED: a named runner that is not installed blocks the push; the walls are never skipped as sent", () => {
    git(["config", "--local", "splice.gradleRunnerPortable", "runner-that-is-not-installed --"]);
    const { status, stderr } = push("feat/runner-missing", "tools/probe3.py", 'print("hi")\n');
    expect(stderr).toContain("could not run off this machine");
    expect(stderr).toContain("splice.gradleRunnerPortable");
    expect(stderr).not.toContain("PRE-PUSH: PASS");
    expect(stderr).not.toContain("PRE-PUSH: SENT");
    expect(status).not.toBe(0);
    expect(git(["ls-remote", "origin", "refs/heads/feat/runner-missing"])).toBe("");
  }, PUSH_TIMEOUT_MS);
});
