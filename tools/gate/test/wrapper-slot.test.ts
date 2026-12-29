// Red-green proof that the root `./gradlew` cannot start gradle outside the gradle slot.
//
// WHY THIS WALL EXISTS. The slot serialises every gradle in the checkout, but before this it only
// serialised the runs that TOOK it. On 2026-10-10 a session ran three one-task checks straight through
// the wrapper beside a run inside the slot; two writers then shared one test-results directory and
// gradle's reporter closed onto a file the other had already moved, which ended the run with a
// NoSuchFileException naming an internal binary. A rule both sessions already agreed on did not stop
// it, so the wrapper routes itself and running outside the slot is no longer something to remember.
//
// HOW IT IS MEASURED: through the REAL wrapper, never a copy of its logic. Each arm runs
// `<repo>/gradlew` in a throwaway tree with a fake `bun` and a fake `java` first on PATH that record their own argv and
// exit 0. So an arm asserts what the shipped script decided, and a arm that passes because the test
// re-implemented the decision is not possible here.
//
// THE EXEMPT ARMS MATTER MORE THAN THE ROUTED ONES. A wrapper that routes everything hangs the session
// running `./gradlew --stop` behind the build it is trying to stop, and adds a bun dependency to
// every CI step for no serialisation at all. Those arms are the ones that keep this fix from costing
// more than the bug.
import { describe, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { isErrno } from "../src/lib/handled-error.ts";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();

interface Run {
  /** The argv the fake bun was called with, or null when the wrapper never called it. */
  readonly routed: string[] | null;
  /** The arguments gradle itself was started with, or null when the wrapper never started it. */
  readonly gradle: string[] | null;
  readonly stderr: string;
  readonly status: number;
}

/**
 * Run the real wrapper in a throwaway tree.
 *
 * The tree carries the wrapper and an empty `tools/gate/index.ts`, which is the only thing the guard
 * probes for to decide it is in a repository that has a slot; [slot] false leaves it out. [bun] false leaves the fake bun out.
 * The fake `java` stands for gradle: the wrapper's last act is to become it, so its receipt says an arm that did not route
 * reached gradle, and did not only fail before it.
 */
function wrapper(args: readonly string[], env: Record<string, string> = {}, { slot = true, bun = true } = {}): Run {
  const tree = mkdtempSync(join(tmpdir(), "splice-wrapper-"));
  try {
    copyFileSync(join(repoRoot, "gradlew"), join(tree, "gradlew"));
    if (slot) {
      mkdirSync(join(tree, "tools/gate"), { recursive: true });
      writeFileSync(join(tree, "tools/gate/index.ts"), "");
    }
    mkdirSync(join(tree, "bin"));
    const receipt = (program: string) => join(tree, `${program}-argv`);
    // `"$@"` one per line: the arm reads the argv the wrapper built, not a re-joined string.
    for (const program of bun ? ["bun", "java"] : ["java"]) {
      writeFileSync(join(tree, "bin", program), `#!/bin/sh\nfor a in "$@"; do printf '%s\\n' "$a"; done > "${receipt(program)}"\n`, { mode: 0o755 });
    }
    const ran = spawnSync("sh", [join(tree, "gradlew"), ...args], {
      cwd: tree,
      encoding: "utf8",
      // Nothing is inherited, so each arm sets only what it is measuring: CI or a marker from the suite's own
      // environment would keep every arm from routing, and a JAVA_HOME would start the real java.
      env: { PATH: `${join(tree, "bin")}:/usr/bin:/bin`, HOME: tree, ...env },
    });
    const argv = (program: string) => existsSync(receipt(program)) ? readFileSync(receipt(program), "utf8").split("\n").slice(0, -1) : null;
    const java = argv("java");
    // java's own options and the wrapper jar come first; the rest is what gradle was asked.
    return { routed: argv("bun"), gradle: java && java.slice(java.indexOf("-jar") + 2), stderr: ran.stderr ?? "", status: ran.status ?? 1 };
  } finally {
    rmSync(tree, { recursive: true, force: true });
  }
}

/** The wrapper started gradle itself with exactly [args], and took no slot. */
function expectDirect(run: Run, args: readonly string[], why: string): void {
  expect(run.routed, why).toBeNull();
  expect(run.gradle, `${why}: ${run.stderr}`).toEqual([...args]);
  expect(run.status, why).toBe(0);
}

describe("the root wrapper sends a build through the gradle slot", () => {
  test("a direct build routes, naming the slot command and keeping every argument", () => {
    const run = wrapper([":features-sessions:test", "--tests", "splice.sessions.http.Team*"]);
    expect(run.routed, "a direct ./gradlew build must re-execute through the slot").not.toBeNull();
    expect(run.gradle, "and must not start gradle beside it").toBeNull();
    const argv = run.routed ?? [];
    // `bun <dir> slot <label> -- <args>`: the dir, the subcommand, a label, the boundary, then the build.
    expect(argv[1]).toBe("slot");
    expect(argv[3]).toBe("--");
    expect(argv.slice(4)).toEqual([":features-sessions:test", "--tests", "splice.sessions.http.Team*"]);
    // The label is what a waiting session reads out of the holder file, so it has to identify the caller.
    expect(argv[2]).toMatch(/^gradlew-pid\d+$/);
  });

  test("a session can name its own label, so the holder file says who to ask", () => {
    const run = wrapper(["check"], { GRADLE_SLOT_LABEL: "builder-a" });
    expect(run.routed?.[2]).toBe("builder-a");
  });

  test("a run already admitted by a live slot runs gradle itself, and does not route twice", () => {
    // The slot spawns this same wrapper, so believing the marker is what keeps that from recursing.
    const run = wrapper([":app:test"], { SPLICE_GRADLE_SLOT: `builder-a:${process.pid}` });
    expectDirect(run, [":app:test"], "a run inside the slot must not take the slot again");
  });

  test("a marker left behind by a finished run is ignored, so a stale export cannot open the door", () => {
    // A session that exports the marker once would otherwise run outside the slot for the rest of its
    // session. The marker carries the slot process's pid, and a dead pid admits nothing.
    const dead = deadPid();
    const run = wrapper([":app:test"], { SPLICE_GRADLE_SLOT: `stale:${dead}` });
    expect(run.routed, `a marker naming the dead pid ${dead} must not be believed`).not.toBeNull();
  });

  test("CI is left alone: one build per runner has no second writer to collide with", () => {
    const run = wrapper([":app:shadowJar"], { CI: "true" });
    expectDirect(run, [":app:shadowJar"], "routing CI would add a bun dependency to every workflow step");
  });

  test("a tree with no slot to take runs gradle directly", () => {
    // A detached worktree or an extracted source tarball has no tools/gate; the wrapper still works.
    expectDirect(wrapper([":app:test"], {}, { slot: false }), [":app:test"], "no tools/gate means no slot to route to");
  });

  // THE CLIENT-ONLY COMMANDS. Each builds nothing, so each must reach gradle without waiting for a
  // build to finish — `--stop` most of all, which a session reaches for to stop the build it would queue
  // behind.
  for (const flag of ["--version", "-v", "--stop", "--status", "--help", "-h", "-?"]) {
    test(`${flag} takes no slot`, () => {
      expectDirect(wrapper([flag]), [flag], `${flag} builds nothing and must not queue`);
    });
  }

  test("no arguments takes no slot, because the slot refuses an empty task list", () => {
    // `./gradlew` alone is gradle's own help. Routed, it would come back as the slot's exit 2 refusal
    // to report a pass for a run that did nothing — a confusing answer to an innocent command.
    expectDirect(wrapper([]), [], "no arguments is gradle's own help");
  });

  test("with no bun to take the slot, the wrapper refuses and names the way in", () => {
    const run = wrapper([":app:test"], {}, { bun: false });
    expect(run.status, "a build that cannot take the slot must not run").not.toBe(0);
    expect(run.gradle, "and gradle is not started beside it").toBeNull();
    // A refusal that does not say how to proceed is how a session ends up going around the wall.
    expect(run.stderr).toContain("bun tools/gate slot");
  });
});

/** A pid no process holds: one a process just ran under and exited, checked gone with kill(pid, 0), which macOS answers
 *  as Linux does (it has no /proc to look in). */
function deadPid(): number {
  for (let tries = 0; tries < 8; tries += 1) {
    const pid = Bun.spawnSync(["true"]).pid;
    try {
      process.kill(pid, 0);
    } catch (err) {
      if (isErrno(err, "ESRCH")) return pid;
      throw err;
    }
  }
  throw new Error("eight exited processes' pids were all taken again at once, so this arm cannot name a dead one");
}
