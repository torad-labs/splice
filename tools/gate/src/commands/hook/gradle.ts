import { spawnSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { resolveJdk21 } from "../../lib/jdk.ts";
import { type Layout } from "../../lib/repo.ts";
import { acquireRunSentinel } from "../../lib/sentinel.ts";
import { type LintVerdict, type StagedLint } from "../../lib/lint-staged.ts";
import { type PrePushTree } from "../../lib/prepush-tree.ts";
import { type LaneOptions } from "../../lib/push-lane.ts";
import { type PushTiming } from "../../lib/prepush-timing.ts";
import { gradleElsewhere, keptOffThisMachine, noMachineFor } from "../../lib/elsewhere.ts";
import { exitStatusOf } from "../../lib/status.ts";
import { type Leg } from "../../lib/prepush-scope.ts";
import { cancelledBySignal } from "../run.ts";
import { gitText } from "./refs.ts";
import { type GradleModule } from "./selection.ts";
import { spawnEnv } from "./legs.ts";

const FAILED_TASK = /^> Task (\S+) FAILED$/gm;
const TASK_LINE = /^> Task (\S+)/gm;
const CLASS_DIRS = ["kotlin/main", "kotlin/test", "kotlin/testFixtures", "java/main", "java/test", "java/testFixtures"];

/** A test task that died reading the results another run is writing (`java.io.EOFException`, or a results file a
 *  parallel run removed). Gradle prints no path for EOF without --stacktrace, so the task is what the rule names. */
const TEST_RESULT_COLLISION =
  /Execution failed for task '(:[^']*test[^']*)'[^\n]*\n> (?:java\.io\.EOFException|java\.nio\.file\.NoSuchFileException: [^\n]*test-results\/[^\n]*)/i;
/** Gradle's shared-file lock, held by another gradle process in the same checkout. */
const LOCK_TIMEOUT = /Timeout waiting to lock/;
const MISSING_CLASS = /NoClassDefFoundError: ([\w$./]+)/g;

export interface GateRun {
  readonly status: number;
  readonly output: string;
}

/** Runs gradle tasks and returns their exit and output. The default runs them through the gate's slot. */
/** Runs gradle tasks. [root] is the tree they run in; a runner built for one tree may ignore it. [cancel] ends the run at
 *  once: the runner stops gradle and returns the exit of a run ended by a signal (128+signum). [options] are the gradle
 *  options the judgement adds to this run, such as a task it excludes. */
export type GateRunner = (tasks: readonly string[], root?: string, cancel?: AbortSignal, options?: readonly string[]) => Promise<GateRun>;

export interface HookDeps {
  readonly gate?: GateRunner;
  /** Where each judged push's timing line goes. The CLI passes the real file; a judgement given no sink records nothing. */
  readonly timings?: (entry: PushTiming) => void;
  /** How often the branch is looked at while gradle runs, to stop a run for a push that can no longer succeed. */
  readonly movedPollMs?: number;
  /** ktlint over the files a push changes, in one run. Given, the push lints those files here and gradle skips its per-module
   *  ktlintCheck; absent, gradle lints every module in scope, as it did before the batch. */
  readonly ktlint?: (root: string, files: readonly string[]) => Promise<LintVerdict>;
  readonly openRun?: (head: string, tree: string) => ReturnType<typeof acquireRunSentinel>;
  /** The ladder rows pre-push scopes by. Read from the checkout when absent. */
  readonly legs?: readonly Leg[];
  /** How the commit is checked out for judgement. The default is the pre-push build tree under the git directory. */
  readonly tree?: (repoRoot: string, sha: string) => PrePushTree;
  /** Whether another gradle process is live: the evidence a collision needs. The default reads the process list. */
  readonly rivalLive?: () => boolean;
  /** Why no machine is there to take the Gradle tier of the tree at [root], or undefined when the tier can run. The
   *  default checks for the platform runner; a judgement handed its own [gate] and no answer here runs the tier. */
  readonly noMachine?: (root: string, tasks: readonly string[]) => Promise<string | undefined>;
  /** Whether the builds, checks and tests of the tree at [root] are kept off this machine, so that only the legs that
   *  read the commit run here. The default asks elsewhere.ts; a judgement handed its own [gate] and no answer here
   *  runs every leg where it stands. */
  readonly keptOff?: (root: string) => boolean;
  /** The linters pre-commit runs over the staged Kotlin. The real ones when absent. */
  readonly lint?: StagedLint;
  /** Who a push in the push lane is, how the lane tells a queued push still runs, and how often it looks. */
  readonly lane?: LaneOptions;
}

export interface Judged extends GateRun {
  /** The first run collided and the tasks ran once more. */
  readonly reran: boolean;
  /** The rerun collided too. */
  readonly collidedAgain: boolean;
}

/** The repo-relative files a gradle or detekt output names, so a failure can be placed on a file. */
export function namedFiles(output: string, root: string): Set<string> {
  const named = new Set<string>();
  for (const m of output.matchAll(/(?:file:\/\/)?([^\s:]+\.kts?):\d+/g)) {
    const abs = resolve(root, m[1] ?? "");
    if (abs.startsWith(`${root}/`)) named.add(relative(root, abs));
  }
  return named;
}

/** The gradle tasks a run reports as FAILED, by path (`:core:compileKotlin`). */
export function failedTasks(output: string): string[] {
  return [...output.matchAll(FAILED_TASK)].map((m) => m[1] ?? "");
}

/** A gradle wrapper or launcher process: the one kind of process another gradle run in this checkout can be. */
const GRADLE_PROCESS = /GradleWrapperMain|gradle-wrapper\.jar|org\.gradle\.launcher\./;

/** Whether another gradle process is live on the machine, the evidence an EOF or a missing results file needs before
 *  it is taken for another run's collision. Read from the process list, every process but this one. A list that cannot
 *  be read is no evidence. pgrep matches each process's arguments itself and hands back only the pids that match, so the
 *  read stays small however long other processes' arguments are. Until Nov 18, 2026 the whole `ps -eo pid=,args=` listing
 *  was read instead; with Claude Code sessions carrying their settings on the command line it passed 1.2 MB, past
 *  spawnSync's buffer, and every read answered that no gradle ran while one did. */
export function liveGradleElsewhere(): boolean {
  const listed = spawnSync("pgrep", ["-f", GRADLE_PROCESS.source], { encoding: "utf8" });
  if (listed.status !== 0) return false;
  return listed.stdout.split("\n").some((pid) => /^\d+$/.test(pid.trim()) && Number(pid) !== process.pid);
}

/** Whether a red run is a collision: a shared file another gradle run in this checkout held, not a red of the code. A
 *  lock timeout names its holder itself. A test task's EOF or missing results file, and a NoClassDefFoundError for a
 *  class whose .class file is on disk, are collisions only while [rivalLive] says another gradle process is live. */
export function isCollision(
  output: string,
  root: string,
  modules: readonly GradleModule[],
  rivalLive: () => boolean = liveGradleElsewhere,
): boolean {
  if (LOCK_TIMEOUT.test(output)) return true;
  if (TEST_RESULT_COLLISION.test(output)) return rivalLive();
  for (const m of output.matchAll(MISSING_CLASS)) {
    const classFile = `${(m[1] ?? "").replaceAll(".", "/")}.class`;
    if (modules.some((mod) => CLASS_DIRS.some((dir) => existsSync(join(root, mod.dir, "build", "classes", dir, classFile))))) {
      return rivalLive();
    }
  }
  return false;
}

/** Runs the tasks; a collision reruns the ones that failed or were never reached, once. A red after the rerun is the
 *  answer. A run ended by a signal is cancelled, not a collision, and is not rerun (run.ts ends a cancelled gate the
 *  same way); neither is a run whose [cancel] was raised, whatever it printed. */
export async function judgedRun(
  run: GateRunner,
  root: string,
  modules: readonly GradleModule[],
  tasks: readonly string[],
  rivalLive: () => boolean = liveGradleElsewhere,
  cancel?: AbortSignal,
  options: readonly string[] = [],
): Promise<Judged> {
  const first = await run(tasks, root, cancel, options);
  if (first.status === 0 || cancelledBySignal(first.status) || cancel?.aborted || !isCollision(first.output, root, modules, rivalLive)) {
    return { ...first, reran: false, collidedAgain: false };
  }
  const again = rerunTasks(tasks, first.output);
  // Every requested task printed its result, so the collision kept none of them from judging: there is nothing to rerun.
  if (again.length === 0) return { ...first, reran: false, collidedAgain: false };
  console.error(`  ! collision: another gradle run in this checkout held a shared file; rerunning ${again.length} task(s) once`);
  const second = await run(again, root, cancel, options);
  const collidedAgain = second.status !== 0 && !cancelledBySignal(second.status) && isCollision(second.output, root, modules, rivalLive);
  return { ...second, reran: true, collidedAgain };
}

/** The tasks a collision's rerun runs: the requested tasks that failed, and those with no line in the output, each with
 *  the options that follow it (an option belongs to the task before it). Gradle's --continue prints nothing for a task a
 *  failure kept from running, so a task with no line was never judged. A run that printed a result for every task names
 *  none, and the rerun is empty: nothing a collision could have kept from judging is left to judge. */
export function rerunTasks(requested: readonly string[], output: string): string[] {
  const failed = new Set(failedTasks(output).map(taskPath));
  const reached = new Set([...output.matchAll(TASK_LINE)].map((m) => taskPath(m[1] ?? "")));
  const again: string[] = [];
  let inUnit = false;
  for (const token of requested) {
    if (!token.startsWith("-")) inUnit = failed.has(taskPath(token)) || !reached.has(taskPath(token));
    if (inUnit) again.push(token);
  }
  return again;
}

/** Gradle prints a task's path with its leading colon; a requested name may omit it. */
function taskPath(task: string): string {
  return task.startsWith(":") ? task : `:${task}`;
}

/** What a red judgement adds to its message: a cancellation, or a collision that came again on the rerun. */
export function redNote(judged: Judged): string {
  if (cancelledBySignal(judged.status)) return ` (cancelled: gradle ended by a signal, exit ${judged.status})`;
  return judged.collidedAgain ? " (a collision again on the rerun)" : "";
}

/** The session that holds a repo-relative file's lock in .git/seat-locks, or "no seat lock". */
export function seatOwner(root: string, path: string): string {
  const commonDir = resolve(root, gitText(root, ["rev-parse", "--git-common-dir"]));
  const owner = join(commonDir, "seat-locks", path.replaceAll("/", "%"), "owner");
  return existsSync(owner) ? readFileSync(owner, "utf8").trim() : "no seat lock";
}

/** What a red run names: its failing tasks, and each file the output names with the session that holds it. */
export function failureLines(root: string, output: string): string[] {
  const lines: string[] = [];
  const failed = failedTasks(output);
  if (failed.length > 0) lines.push(`  failing task(s): ${failed.join(", ")}`);
  const named = [...namedFiles(output, root)].sort();
  for (const file of named) lines.push(`  ✗ ${file} — seat lock: ${seatOwner(root, file)}`);
  if (named.length === 0) lines.push("  (the output names no file)");
  return lines;
}

/** The pre-push run's own options. --continue runs every module's suites past a failure, so a red push names every
 *  failure at once instead of one per 15 to 45 minute run; the push still fails on any of them.
 *  --profile writes build/reports/profile/: configuration time and each task's time, which the timing line of the push reads. */
const PRE_PUSH_GRADLE_OPTIONS = ["--parallel", "--build-cache", "--continue", "--profile"];

/** Why no platform runner is installed for this build tree. No tree is copied just to ask. */
export const absentMachine = (root: string, tasks: readonly string[]): string | undefined =>
  noMachineFor({ buildRoot: root, env: Bun.env }, tasks);
/** Whether the tree at [root] has its builds, checks and tests kept off this machine (elsewhere.ts). */
export const keptOffHere = (root: string): boolean => keptOffThisMachine({ buildRoot: root, env: Bun.env });

/** Gradle tasks through the gradle slot (one gradle per tree). The slot is the gate's own verb, so the lock is the
 *  gate's lock. Output is echoed to stderr as it arrives when [echo] is set. [extraOptions] go beside the pre-push options on
 *  every run, a collision's rerun included, and so do the [options] a run is handed. A raised [cancel] sends the slot SIGTERM:
 *  it forwards the signal to gradle's process group and holds the slot until the group is gone (runUnderSlot). */
export function slotRunner(lay: Layout, label: string, echo: boolean, extraOptions: readonly string[] = []): GateRunner {
  return async (tasks, _root, cancel, options = []) => {
    const args = [
      ...(label === "pre-push" ? [...PRE_PUSH_GRADLE_OPTIONS, ...extraOptions] : []),
      ...options,
      ...tasks,
    ];
    let output = "";
    const log = (text: string): void => {
      output += text;
      if (echo) process.stderr.write(text);
    };
    const remote = await gradleElsewhere({ buildRoot: lay.buildRoot, label, args, env: spawnEnv({}) }, { cancel, log });
    if (remote !== undefined) return { status: remote, output };

    const jdk = resolveJdk21();
    if ("error" in jdk) throw new Error(jdk.error);
    if (echo) process.stderr.write(`  jdk 21: ${jdk.javaHome} (${jdk.source})\n`);
    const proc = Bun.spawn(
      [
        process.execPath,
        join(lay.repoRoot, "tools", "gate", "index.ts"),
        "slot",
        label,
        "--",
        ...args,
      ],
      {
        cwd: lay.repoRoot,
        env: spawnEnv({
          JAVA_HOME: jdk.javaHome,
          // The pre-push tree takes its own lock beside its build root, whatever sha the tree holds: the slot code inside an
          // older tree would pick the checkout's shared lock, and a push would block every builder in the checkout.
          ...(label === "pre-push" ? { GRADLE_SLOT_LOCK: join(lay.buildRoot, ".gradle-slot.lock") } : {}),
        }),
        stdout: "pipe",
        stderr: "pipe",
      },
    );
    const stop = () => proc.kill("SIGTERM");
    if (cancel?.aborted) stop();
    else cancel?.addEventListener("abort", stop, { once: true });
    const pump = async (stream: ReadableStream<Uint8Array>): Promise<void> => {
      const decoder = new TextDecoder();
      for await (const chunk of stream) log(decoder.decode(chunk, { stream: true }));
      log(decoder.decode());
    };
    await Promise.all([pump(proc.stdout), pump(proc.stderr)]);
    await proc.exited;
    cancel?.removeEventListener("abort", stop);
    // A slot killed before its handlers were on dies of the signal and has no exit code: read it as a shell does (143).
    return { status: exitStatusOf(proc), output };
  };
}
