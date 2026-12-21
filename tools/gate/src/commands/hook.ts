// `gate hook` — the git hooks. `hook pre-commit` and `hook pre-push` are what the two shims in .git/hooks
// exec; `hook install` writes those shims. The logic lives here, versioned and bun-tested, so each shim is
// one line.
//
// A RED CHECK BLOCKS. A gradle run that exits nonzero stops the commit or the push. Nothing is waived by the
// file a failure names or by who holds that file: the output names each failing file and the session that holds it
// (.git/seat-locks), so the blocked session knows whom to message. The one exception is a COLLISION, a failure
// another gradle run in this checkout leaves behind (see isCollision). A collision reruns the tasks that failed or
// were never reached, once; a red after the rerun, or a second collision, fails.
//
// STAGED BYTES ONLY. Pre-commit judges the index, never the worktree: the walls read the staged blobs, so a session commits
// only its own lines of a shared file and another session's half-finished edit never blocks a commit. The worktree is
// pre-push's to judge, and its verdict says so.
//
// EVERY KOTLIN FILE HAS A CHECK. A Kotlin path maps to the gradle tasks that compile it: its module (compile,
// test compile, detekt), build-logic (its compile), or a root script (the configuration pass, `help`, which
// compiles every script of the build). A Kotlin path that maps to no check refuses the commit.
//
// PRE-COMMIT judges the COMMIT. Its paths come from the index git is writing (`git diff --cached` honours
// GIT_INDEX_FILE, which git sets for `git commit -- <paths>`). It runs the walls on those staged blobs and no gradle;
// the compile, detekt and tests a commit's modules need belong to the pre-push tier.
//
// PRE-PUSH judges the PUSHED COMMIT, and the verdict line says so. It makes a build tree of the commit under the git
// directory (prepush-tree.ts), so a half-finished edit in the shared checkout never reddens a push, and removes the tree
// with its build output once it has the verdict. It lints the tip's subject, then scopes the push to its own diff
// (prepush-scope.ts, selector.ts, tools/gate/config/scope.json): the ladder rows whose inputs the diff touches run, and
// gradle runs the changed modules and the modules that depend on them, in parallel, through the slot. The log says why
// each module and each check was selected or skipped. The full suite runs only when a changed path is one scope.json
// marks `full`. Inside the selected modules, each unit suite is narrowed to the test classes the diff reaches
// (test-impact.ts). On a single feature push to the canonical repository, dependent-only narrowed unit suites may be
// left to required PR CI (deferredUnits); the hook still compiles them and reports SENT rather than PASS.
// :app:codeModePackagedTest, which checks the packaged code mode in the fat jar, runs only when the
// push can change what the packaged jar carries for code mode (packaged-worker.ts), and a jar leg runs only when its own inputs match.
// Pushes of one branch queue in the push lane (push-lane.ts): only the newest queued push is judged, an older one whose commit it
// carried is told so and sends nothing, and when the newest fails the next older one is judged.
//
// A PUSH THAT CANNOT PASS STOPS ITS GRADLE RUN, OR NEVER STARTS IT. Of the legs this push selected, title, attribution,
// no-Python and the ast-grep walls run first, and gradle starts only once they pass: stopping a run also ends the warm pre-push daemon. A direct
// leg that fails, or a branch that moved (looked at before gradle starts and every 20 s while it runs), fails the push however
// gradle ends, so the gate stops gradle at once, or never starts it, and reports. A gradle red is never stopped: --continue
// lists every failure at once. Each judged push appends one line to ~/.local/state/splice-gate/
// timings.jsonl (prepush-timing.ts): sha, scope, gradle seconds, configuration seconds, the ten slowest tasks, verdict.
//
// NOTHING HERE IS SKIPPABLE. There is no environment switch and no flag. `--no-verify` is the only bypass, and
// it is forbidden to sessions.
//
// ONE TIER CAN GO UNRUN, AND THE PUSH SAYS SO. On a machine that sends its Gradle runs to another (elsewhere.ts), the
// hook checks for a runner for this platform before the Gradle tier starts. When none is installed, the tier is not
// started, here or anywhere, and a push whose direct legs are green is sent with the words that Gradle did not run.
// Its proof is then the pull request's checks, which run the same suites on GitHub, and main takes nothing they have
// not passed. Nov 21, 2026: a build box that was down held every push for an hour and then refused it, and the answer
// a seat found was to run Gradle on the machine the sessions share. The verdict line and the timing record name such
// a push apart from a pass. On such a machine the hook also runs none of its other builds, checks and tests: only the legs
// that read the commit run there (READS_THE_COMMIT), and every test suite, type check and lint is left to the pull
// request's checks, named in the verdict. (Nov 21, 2026: with Gradle gone, a push still ran the gate's tests, which
// start Gradle, the console's, which start a browser, and the release tests on the machine the sessions share.) Of the legs that
// read the commit, those that need nothing of the machine (the ast-grep walls, the no-Python scan, the allowlist, the module
// law) go through the same runner in one job; only the title, the attribution trailers and the hub-binaries test, which read
// .git or this machine's build output, run there. A runner that ends before those legs report fails the push and says so.
// (Dec 20, 2026: four pushes at once ran the walls on the shared machine and held its load at 20 to 30.)
// The hook owns remote dispatch: an older pushed commit may still carry a slot that builds in place.

import { resolve } from "node:path";
import { layout } from "../lib/repo.ts";
import { ktlintOver } from "../lib/lint-staged.ts";
import { appendPushTiming } from "../lib/prepush-timing.ts";
import { fallbackGate, installShims } from "./hook/install.ts";
import { commitGate } from "./hook/pre-commit.ts";
import { prePush } from "./hook/lane.ts";
import { gitText } from "./hook/refs.ts";

export { SHIM_BEGIN, SHIM_END, HOOK_VERBS, shimText, fallbackGate, installShims } from "./hook/install.ts";
export {
  type Finding, changedPaths, dirtyPaths, parseScan, scanMirror, commitLegsLeg, commitGate, preCommit,
} from "./hook/pre-commit.ts";
export { ktlintFullRunReason } from "./hook/pre-push.ts";
export { prePush } from "./hook/lane.ts";
export { type PushedRef, printableRemote, pushedPaths, type JudgedBase, judgedBase, pathsSince } from "./hook/refs.ts";
export { type GradleModule, gradleModules, moduleOf, checksFor, readModuleGraph } from "./hook/selection.ts";
export {
  type GateRun, type GateRunner, type HookDeps, type Judged, namedFiles, failedTasks, liveGradleElsewhere,
  isCollision, judgedRun, rerunTasks, seatOwner, failureLines, slotRunner,
} from "./hook/gradle.ts";
export { readLadder, runDirectLegs } from "./hook/legs.ts";

export const usage =
  "hook <pre-commit|pre-push|install>  the git hooks: pre-commit runs the walls and judges the commit's Kotlin, pre-push the worktree; install writes the shims";

export async function hook(argv: readonly string[]): Promise<number> {
  const [verb, ...rest] = argv;
  // The shims live in the shared .git/hooks and run the gate of the tree git starts them in (shimText), at the top of
  // the tree being committed or pushed. So that tree is the one judged, from where git started us: read from the
  // script's own place, a worktree that adds a Gradle module had its files judged against the main checkout's
  // settings.gradle.kts and refused as covered by no check. install writes the shims, so it stays with the script.
  const lay = verb === "install" ? layout() : layout(process.cwd());
  try {
    // Git passes both the remote name and the actual push destination. A name alone proves nothing.
    if (verb === "pre-commit") return await commitGate(lay);
    if (verb === "pre-push") return await prePush(lay, await Bun.stdin.text(), { timings: appendPushTiming, ktlint: ktlintOver }, rest[0] ?? "origin", rest[1]);
    if (verb === "install" && rest.length === 0) {
      const hooksDir = resolve(lay.repoRoot, gitText(lay.repoRoot, ["rev-parse", "--git-path", "hooks"]));
      for (const path of installShims(hooksDir, process.execPath, fallbackGate(lay.repoRoot))) {
        console.log(`installed ${path}`);
      }
      return 0;
    }
  } catch (exc) {
    console.error(`gate hook ${verb}: ✗ could not judge — ${exc instanceof Error ? exc.message : String(exc)}`);
    return 1;
  }
  console.error(`gate hook: expected pre-commit, pre-push or install — got ${argv.join(" ") || "nothing"}`);
  return 2;
}
