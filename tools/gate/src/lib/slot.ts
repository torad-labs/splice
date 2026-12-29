// The gradle slot: ONE gradle at a time per project directory (the checkout, a worktree of it and a build
// tree are a directory each), enforced by a lock instead of by convention.
//
// A port of checks/gradle-slot.sh, kept behaviourally identical to it; the lock sits beside the build
// root (lockPath). Every line below that looks like a quirk is one:
//   - an EMPTY task list is DID NOT RUN, never PASSED (exit 2) — `./gradlew` with no task prints
//     BUILD SUCCESSFUL having compiled nothing (gradle-slot.sh:15-23);
//   - the holder file is written BEFORE any JVM starts; legacy runs remove it under the lock (:33-34);
//     joint runs write it only after host admission and trust it only while that host holds the lock;
//   - a host build wrapper is a machine-local containment wrapper, absent on CI, so it is guarded (:37-42);
//   - no run is `--offline` (2026-10-25): the script's local nicety failed every build once Gradle's
//     30-day cleanup deleted POMs no build had re-read, since an offline run cannot fetch them again;
//   - gradle's exit status propagates, and the release line reports it (:57-68);
//   - a signal reaches the WRAPPER, not only the process group: `kill <pid>` on the gate is how a
//     session, a CI cancel and a supervisor all stop a run, and the shell script dies of it in
//     milliseconds. That is why gradle is orchestrated asynchronously below (:98-131).
import { existsSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { availableParallelism, loadavg, totalmem } from "node:os";
import { join } from "node:path";
import { gradleElsewhere } from "./elsewhere.ts";
import { takeExclusive } from "./flock.ts";
import { isErrno, recordHandledError } from "./handled-error.ts";
import { jdkEnvironment } from "./jdk.ts";
import { utf8Env } from "./locale.ts";
import type { Layout } from "./repo.ts";
import { exitForSignal, exitStatusOf } from "./status.ts";

export const SLOT_TIMEOUT_EXIT = 75;
/** The pre-push tree builds beside the checkout's own slot, so two builds run at once and need two daemons. Gradle stops an idle
 *  daemon when another idle one is compatible with it, so a pair with equal JVM args kept culling each other and the next push started
 *  a cold one. A marker in the pre-push tree's JVM args makes its daemon incompatible with the checkout's: each stays warm. */
const PRE_PUSH_LABEL = "pre-push";
/** The pre-push tree's gradle workers are sized to the idle cores, within these bounds; a host wrapper's own cap (6) is the ceiling. */
const PRE_PUSH_WORKER_FLOOR = 2;
const PRE_PUSH_WORKER_CAP = 6;
/** Projects the full gate builds at once, on CI and locally alike. */
const GATE_OF_RECORD_WORKERS = 3;

/** One gradle worker per idle core (hardware threads minus the one-minute load average, rounded down), never fewer than 2 nor more
 *  than 6. More workers save no CPU per verdict: on a saturated machine they only take it from the sessions, so at load 120 on 16
 *  threads the pre-push tree runs at the floor. */
export function prePushWorkers(machine: Machine): number {
  return Math.min(PRE_PUSH_WORKER_CAP, Math.max(PRE_PUSH_WORKER_FLOOR, Math.floor(machine.cores - machine.load)));
}

/** A container's memory limit is what its JVMs may use, not the RAM of the host it runs on: the build box is a container capped at
 *  91.5 GB on a 125 GB host. Where there is no limit, the runtime reports none or the machine's RAM. */
function readMachine(): Machine {
  const ram = totalmem();
  const limit = process.constrainedMemory();
  return { cores: availableParallelism(), load: loadavg()[0] ?? 0, memory: limit > 0 && limit < ram ? limit : ram };
}
/** -Xms256m: with no -Xms a JVM's starting heap is 1/64 of the machine's RAM, which on a large machine is past the 1536m cap, so
 *  each daemon started at its whole cap and a host build wrapper measured it as anon memory however little it held. The periodic GC hands
 *  an idle daemon's heap back: the Kotlin daemon sits idle through every test leg of a push. */
const HEAP_CAPS = "-Xmx1536m -XX:MaxMetaspaceSize=512m -Xms256m -XX:G1PeriodicGCInterval=30000";
/** The Kotlin daemon names its collector. With none named, the Kotlin Gradle plugin starts it on the Parallel collector
 *  (-XX:+UseParallelGC), which has no periodic GC, so the interval above did nothing there: on Nov 18, 2026 an idle Kotlin daemon
 *  held 1.38 GB of its 1.5 GB heap committed and 3.0 GB resident, beside a Gradle daemon on G1 that had handed half of its heap
 *  back. */
const KOTLIN_DAEMON_GC = "-XX:MaxMetaspaceSize=512m -Xms256m -XX:G1PeriodicGCInterval=30000 -XX:+UseG1GC";
/** One Kotlin daemon serves every build on a machine that asks for the same JVM arguments: on the build box, every Splice build of
 *  every worktree and campaign at once. A Gradle daemon serves one build at a time, so its 1536m cap is one build's; the Kotlin
 *  daemon's has to hold every compilation running at that moment. At 1536m on the box it did not: on Nov 29, 2026 a pre-push build
 *  failed with `Incremental compilation failed: Java heap space` while a campaign's builds compiled beside it, and that daemon had
 *  spent 1007 s in 911 full collections in under six hours. Four builds compiling at once on a 1536m daemon of their own left it
 *  3 MB free after 80 full collections, and the app's compile never finished. With two gradle workers each they peaked at 4.2 GB;
 *  with six each, on the idle box, at 9.4 GB of a 10.5 GB cap, with no full collection. So its cap is an eighth of the machine's
 *  memory, never below one build's. It costs only what it holds: -Xms256m and the
 *  periodic GC hand an idle daemon's heap back. A build that asks for less compiles on a larger daemon already running, so one
 *  build with this cap moves every build on the machine onto it. */
const KOTLIN_HEAP_FLOOR_MB = 1536;
const KOTLIN_HEAP_SHARE = 8;
const KOTLIN_HEAP_STEP_MB = 256;
/** The Kotlin daemon's heap in MB: an eighth of the machine's memory, in steps of 256 MB, never below 1536. */
export function kotlinDaemonHeapMb(machine: Machine): number {
  const share = machine.memory / 2 ** 20 / KOTLIN_HEAP_SHARE;
  return Math.max(KOTLIN_HEAP_FLOOR_MB, Math.floor(share / KOTLIN_HEAP_STEP_MB) * KOTLIN_HEAP_STEP_MB);
}
/** The warm daemon's own caps, on the command line because ~/.gradle/gradle.properties (a host wrapper's 2 GB heap and 5 minute idle
 *  timeout) outranks the project's gradle.properties and only the command line outranks both. The worker cap stays the host wrapper's. */
function localDaemon(label: string, machine: Machine): string[] {
  const marker = label === PRE_PUSH_LABEL ? " -Dsplice.daemon=pre-push" : "";
  return [
    `-Dorg.gradle.jvmargs=${HEAP_CAPS}${marker}`,
    "-Dorg.gradle.daemon.idletimeout=1800000",
    `-Pkotlin.daemon.jvmargs=-Xmx${kotlinDaemonHeapMb(machine)}m ${KOTLIN_DAEMON_GC}`,
  ];
}
export const NO_TASKS_EXIT = 2;
const FAST_PATH_MS = 1000;
/** A signalled build gets this long to leave on its own before its whole group is killed. gradle's client ends in a second or two. */
const GROUP_GRACE_MS = 15_000;
/** After SIGKILL the group is waited for this long more; a member that survives it is a kernel matter, not a reason to hang. */
const GROUP_KILL_WAIT_MS = 5_000;
/** The three the shell script traps. A forwarded signal is the only way the JVM ever hears one. */
const FORWARDED = ["SIGINT", "SIGTERM", "SIGHUP"] as const;

export interface SlotOptions {
  readonly layout: Layout;
  readonly label: string;
  readonly args: readonly string[];
  /** Overrides laid OVER the process environment — for the lock (GRADLE_SLOT_LOCK, GRADLE_SLOT_WAIT_S)
   *  and the child alike. Never a replacement: `gate run` passes only JAVA_HOME here, and the first
   *  cut read the lock settings from that one-key map, so an operator's GRADLE_SLOT_LOCK was
   *  discarded and the gate took the worktree's default lock beside a competing build (#170 review). */
  readonly env?: Record<string, string | undefined>;
  /** overridable so the tests can wait milliseconds instead of an hour */
  readonly pollMs?: number;
  /** How long a signalled build's process group has to leave before it is killed outright. */
  readonly groupGraceMs?: number;
  /** The machine's hardware threads, one-minute load average and memory, read when gradle starts. Overridable so the tests can name a machine. */
  readonly machine?: () => Machine;
}

/** What sizes the pre-push tree's gradle workers (hardware threads, one-minute load average) and the Kotlin daemon's heap (memory). */
export interface Machine {
  readonly cores: number;
  readonly load: number;
  /** Bytes the machine's JVMs may use: its memory limit when it has one, else its RAM. */
  readonly memory: number;
}

/**
 * The lock beside the build root: one per project directory. It covers what Gradle does not. Two gradle runs in ONE
 * project directory write the same build output, and Gradle keeps no lock between them: on 2026-10-10 two of them
 * shared a test-results directory and one run ended on the other's file (the root wrapper's note).
 *
 * Two project directories share only what Gradle keeps in the Gradle user home, the dependency cache and the build
 * cache (`org.gradle.caching`), and Gradle locks those itself. So a worktree's build runs beside the checkout's, and
 * takes from the build cache what the other already built.
 *
 * From V4-341 (2026-09-26) to 2026-11-16 the lock was the repository's, in the git common dir, so every worktree
 * queued behind the checkout and behind each other: two worktrees building at once had pushed a timed test past
 * its cap. With four feature worktrees building, a build then waited up to nine minutes for its turn. A test that
 * fails on a busy machine is fixed in the test.
 */
export function lockPath(layout: Layout, env: Record<string, string | undefined> = Bun.env): string {
  return env.GRADLE_SLOT_LOCK || `${layout.buildRoot}/.gradle-slot.lock`;
}

/** `date -Is`: seconds precision, local time, numeric offset — the format the holder line carries. */
export function isoSeconds(at: Date): string {
  const offsetMinutes = -at.getTimezoneOffset();
  const pad = (n: number) => String(Math.abs(Math.trunc(n))).padStart(2, "0");
  const sign = offsetMinutes >= 0 ? "+" : "-";
  return (
    `${at.getFullYear()}-${pad(at.getMonth() + 1)}-${pad(at.getDate())}` +
    `T${pad(at.getHours())}:${pad(at.getMinutes())}:${pad(at.getSeconds())}` +
    `${sign}${pad(offsetMinutes / 60)}:${pad(offsetMinutes % 60)}`
  );
}

/** Whether the process a holder line names still exists. EPERM is a live process this user may not signal. A line that names
 *  no pid cannot be judged, so it is kept. */
function holderAlive(line: string): boolean {
  const pid = /\bpid=(\d+)/.exec(line)?.[1];
  if (!pid) return true;
  try {
    process.kill(Number(pid), 0);
    return true;
  } catch (error) {
    return (error as NodeJS.ErrnoException).code === "EPERM";
  }
}

/** The holder line while the process it names is alive; null when there is no record, or the record names a dead process.
 *  A record outlives the build that wrote it whenever that build is killed without running its exit handler, and a dead
 *  pid holds nothing: the flock is the lock, the line only says who to ask. */
export function liveHolder(holderPath: string): string | null {
  try {
    const line = readFileSync(holderPath, "utf8").trim();
    return line && holderAlive(line) ? line : null;
  } catch (err) {
    if (!isErrno(err, "ENOENT")) recordHandledError("slot.readHolder", err);
    return null;
  }
}

function holderOf(holderPath: string): string {
  return liveHolder(holderPath) ?? "unknown";
}

/** A no-argument usage probe takes no admission or lock. Only the advertised token enables joint acquire. */
function supportsJoint(buildgate: string, buildRoot: string, env: Record<string, string | undefined>): boolean {
  const probe = Bun.spawnSync([buildgate], { cwd: buildRoot, env, stdin: "ignore", stdout: "ignore", stderr: "pipe" });
  const usage = probe.stderr.toString().split("\n").find((line) => line.startsWith("usage: buildgate "));
  return probe.exitCode === 2 && usage?.split(/\s+/).includes("[--joint]") === true;
}

/** Signals the build's WHOLE process group. The build runs in a group of its own (spawnGradle), so this reaches what the host build wrapper,
 *  its subreaper and the gradle client are, not only the first of them: the wrapper dies of a signal and leaves the
 *  rest running, which freed the slot under a live gradle. A gradle DAEMON is not in the group (it detaches), so it stays warm. */
function signalGroup(child: Bun.Subprocess, signal: NodeJS.Signals): void {
  try {
    process.kill(-child.pid, signal);
  } catch (err) {
    if (!isErrno(err, "ESRCH", "EPERM")) recordHandledError("slot.signalGroup", err);
    child.kill(signal);
  }
}

function groupAlive(pid: number): boolean {
  try {
    process.kill(-pid, 0);
    return process.platform !== "linux" || groupHasRunningMember(pid);
  } catch (error) {
    return (error as NodeJS.ErrnoException).code === "EPERM";
  }
}

/** kill(0) also sees zombies. Only running group members retain a Linux build slot, never reaping receipts. */
function groupHasRunningMember(group: number): boolean {
  try {
    for (const name of readdirSync("/proc")) {
      if (!/^\d+$/.test(name)) continue;
      try {
        const stat = readFileSync(`/proc/${name}/stat`, "utf8");
        const fields = stat.slice(stat.lastIndexOf(")") + 2).trim().split(/\s+/);
        // procfs fields 3 and 5 follow the parenthesized command as state and process-group id.
        if (Number(fields[2]) === group && fields[0] !== "Z" && fields[0] !== "X") return true;
      } catch (error) {
        if (!["ENOENT", "ESRCH"].includes((error as NodeJS.ErrnoException).code ?? "")) return true;
      }
    }
    return false;
  } catch (err) {
    recordHandledError("slot.readProcGroup", err);
    return true;
  }
}

/** Until nothing of the build's group is left: the slot is not free while any of it runs. A member still there after the
 *  grace is killed, and waited for a little more. */
async function groupDrained(pid: number, graceMs: number): Promise<void> {
  const until = (ms: number) => Date.now() + ms;
  for (let deadline = until(graceMs); groupAlive(pid) && Date.now() < deadline; ) await Bun.sleep(25);
  if (!groupAlive(pid)) return;
  try {
    process.kill(-pid, "SIGKILL");
  } catch (err) {
    if (!isErrno(err, "ESRCH")) recordHandledError("slot.killDrainedGroup", err);
  }
  for (let deadline = until(GROUP_KILL_WAIT_MS); groupAlive(pid) && Date.now() < deadline; ) await Bun.sleep(25);
}

/** Run gradle under the slot. Returns the exit code to propagate — it never calls process.exit. */
export async function runUnderSlot(options: SlotOptions): Promise<number> {
  const inherited = { ...Bun.env, ...(options.env ?? {}), ...utf8Env() };
  const selected = options.env?.JAVA_HOME;
  const env: Record<string, string | undefined> = selected ? jdkEnvironment(selected, inherited) : inherited;
  const { label, args } = options;

  if (args.length === 0) {
    console.error(
      `gradle-slot: ${label} asked for NO gradle tasks — refusing to report a pass for a run that does nothing.`,
    );
    console.error(`gradle-slot: name the tasks, e.g. bun tools/gate slot ${label} -- :app:test :app:detekt`);
    return NO_TASKS_EXIT;
  }

  // An off-host failure is a verdict, never a reason to build here instead.
  const elsewhere = await gradleElsewhere({ buildRoot: options.layout.buildRoot, label, args, env });
  if (elsewhere !== undefined) return elsewhere;

  const lock = lockPath(options.layout, env);
  const holderPath = `${lock}.holder`;
  const waitSeconds = Number(env.GRADLE_SLOT_WAIT_S ?? "3600");
  const poll = options.pollMs ?? 50;

  const buildgate = Bun.which("buildgate", { PATH: env.PATH ?? "" });
  const joint = buildgate !== null && supportsJoint(buildgate, options.layout.buildRoot, env);
  let slot: ReturnType<typeof takeExclusive>;
  if (!joint) {
    if (!Number.isFinite(waitSeconds)) {
      console.error(`gradle-slot: GRADLE_SLOT_WAIT_S is how many seconds to wait for the slot, and "${env.GRADLE_SLOT_WAIT_S}" is not a number`);
      return NO_TASKS_EXIT;
    }
    slot = takeExclusive(lock, FAST_PATH_MS, poll);
    if (!slot) {
      console.error(`gradle-slot: waiting (held by: ${holderOf(holderPath)})`);
      slot = takeExclusive(lock, waitSeconds * 1000, Math.max(poll, 250));
      if (!slot) {
        console.error(`gradle-slot: gave up after ${waitSeconds}s (held by: ${holderOf(holderPath)})`);
        return SLOT_TIMEOUT_EXIT;
      }
    }
    try {
      writeFileSync(holderPath, `${label} pid=${process.pid} since=${isoSeconds(new Date())}\n`);
    } catch (error) {
      slot.release();
      throw error;
    }
  }
  const drop = () => {
    try {
      // A legacy run wrote the holder under its own lock, so it removes it. A joint run did not write it: the wrapper that
      // the host started did, then became gradle and left nothing to remove it, so the record outlived every joint build.
      // After our child is gone it removes a record whose process is gone too, and never one a live build wrote.
      if (slot || (existsSync(holderPath) && liveHolder(holderPath) === null)) rmSync(holderPath, { force: true });
    } catch (err) {
      /* the trap in gradle-slot.sh is best-effort too */
      recordHandledError("slot.dropHolder", err);
    }
  };
  process.once("exit", drop);

  // Why the child is orchestrated asynchronously: `Bun.spawnSync` blocks the thread, so a signal
  // that arrives while gradle runs is only DELIVERED once gradle has already finished — the handler
  // then runs after `finally` removed it, or not at all. Measured on the unfixed code: SIGTERM to
  // the gate's own pid left the wrapper alive, still holding the slot, and it exited 0 when the
  // child finished 1.5s later, where checks/gradle-slot.sh was dead in 12ms with 143.
  //
  // So: forward the signal to the JVM, keep the slot and the holder file until the child is
  // genuinely gone — a contender that took the lock while gradle was still shutting down would be
  // the second gradle in one project dir this file exists to prevent — and only then report
  // 128+signum. Handlers go on BEFORE the spawn so a signal landing between the holder write and
  // the first JVM instruction is not the default disposition killing us with the holder on disk.
  let child: Bun.Subprocess | undefined;
  let received: NodeJS.Signals | undefined;
  let escalation: ReturnType<typeof setTimeout> | undefined;
  const graceMs = options.groupGraceMs ?? GROUP_GRACE_MS;
  // A build that ignores the signal must not hold the slot for ever: when the grace is spent its group is killed outright.
  const escalate = () => {
    escalation ??= setTimeout(() => child && signalGroup(child, "SIGKILL"), graceMs);
  };
  const handlers = FORWARDED.map(
    (signal) =>
      [
        signal,
        () => {
          received ??= signal;
          if (child) signalGroup(child, signal);
          escalate();
        },
      ] as const,
  );
  for (const [signal, forward] of handlers) process.on(signal, forward);

  try {
    if (joint) console.error(`gradle-slot: ${label} waits for buildgate admission`);
    else console.error(`gradle-slot: ${label} holds the slot — gradle busy`);
    const machine = (options.machine ?? readMachine)();
    let maxWorkers: number | undefined;
    if (label === PRE_PUSH_LABEL) {
      maxWorkers = prePushWorkers(machine);
      console.error(`gradle-slot: ${label} runs ${maxWorkers} gradle workers (${machine.cores} threads, load ${machine.load.toFixed(1)})`);
    } else if (label === "gate-of-record") {
      maxWorkers = GATE_OF_RECORD_WORKERS;
    }
    // The rehearsal makes five slot calls on one runner (three tag mutants, stage, installer).
    const rehearsal = label === "release-verify";
    const daemon = env.CI ? [rehearsal ? "--daemon" : "--no-daemon"] : localDaemon(label, machine);
    child = spawnGradle(options.layout.buildRoot, [...daemon, ...args], env, buildgate, label, joint ? { lock, label } : undefined, maxWorkers);
    if (received) signalGroup(child, received);
    await child.exited;
    // The first process ending is not the build ending. After a signal, hold the slot until the group is empty.
    if (received) await groupDrained(child.pid, graceMs);
    const rc = received ? exitForSignal(received) : exitStatusOf(child);
    console.error(`gradle-slot: ${label} released — gradle free (exit ${rc})`);
    return rc;
  } finally {
    clearTimeout(escalation);
    for (const [signal, forward] of handlers) process.off(signal, forward);
    process.off("exit", drop);
    drop();
    slot?.release();
  }
}

function spawnGradle(
  buildRoot: string,
  args: readonly string[],
  env: Record<string, string | undefined>,
  buildgate: string | null,
  label: string,
  admission?: { readonly lock: string; readonly label: string },
  maxWorkers?: number,
): Bun.Subprocess {
  // The child inherits the caller's environment, as it does under bash — gradle needs JAVA_HOME,
  // HOME and PATH, and `buildgate` refuses without HOME. `env` is already that merge (runUnderSlot).
  const childEnv: Record<string, string> = {};
  for (const [key, value] of Object.entries(env)) {
    if (typeof value === "string") childEnv[key] = value;
  }
  // THE ENVELOPE THE ROOT WRAPPER LOOKS FOR. `./gradlew` re-executes itself through `gate slot` unless it
  // finds this, which is what makes the slot the only way to start gradle here instead of a convention a
  // session can forget — and one forgot, three times. Set for both the direct and the joint
  // spawn: the joint shim (bin/gradlew) execs the real wrapper with its own environment, minus only the
  // two joint variables, so the marker crosses it. It carries THIS process's pid because a value left
  // exported in a session's shell outlives the run that set it, and a marker naming a dead process is
  // ignored by the wrapper (see its own note), so the stale case routes instead of slipping through.
  childEnv.SPLICE_GRADLE_SLOT = `${label}:${process.pid}`;
  // No `--offline`, locally or on CI. Gradle's cache cleanup deletes a dependency's POM after 30 days without a
  // read (a configuration-cache hit reads none) while its jar stays, and an offline run cannot fetch it again:
  // dependency verification then failed every local build until ~600 POMs were refetched by hand.
  // With pinned versions an online run asks a repository only for a file the cache no longer has.
  // Projects build in parallel on CI only. The runner is the job's alone; a host build wrapper may confine the slot's JVMs
  // to a memory-limited slice, so here one project at a time.
  // The pre-push tree is the exception: its longest tasks (the app and turns test suites, then the kover and detekt
  // tasks of every module the diff reaches) are independent of each other and ran one after another, 395 s of
  // gradle on a catalog push. Its workers overlap them, one per idle core (prePushWorkers), while the build gate's
  // admission still bounds the machine. The full gate keeps one bound on CI and locally without changing local parallelism.
  const parallel = childEnv.CI || label === PRE_PUSH_LABEL ? ["--parallel"] : [];
  if (maxWorkers !== undefined) parallel.push(`--max-workers=${maxWorkers}`);
  // The host build wrapper is resolved against the child's PATH, because it is a machine-local
  // memory-containment wrapper and nothing in the tree provides it. Calling it unconditionally is
  // what took every gradle leg on CI down with `command not found` (gradle-slot.sh:37-42).
  const gradlew = `${buildRoot}/gradlew`;
  if (!existsSync(gradlew)) throw new Error(`gate: no gradle wrapper at ${gradlew}`);
  const gradleArgs = [...parallel, ...args];
  let argv = buildgate ? [buildgate, gradlew, ...gradleArgs] : [gradlew, ...gradleArgs];
  if (buildgate && admission) {
    childEnv.BUILDGATE_LOCK = admission.lock;
    childEnv.SPLICE_GRADLE_REAL = gradlew;
    childEnv.SPLICE_GRADLE_LABEL = admission.label;
    argv = [buildgate, "--exclusive", "--joint", join(import.meta.dir, "../../bin/gradlew"), ...gradleArgs];
  }
  // Bun's detached spawn did not establish a signalable process group on the Linux Bun used by the gate:
  // forwarding SIGTERM/SIGINT then left background Gradle children alive until their natural exit. GNU
  // setsid creates the session before the wrapper executes, so its pid is the group leader that
  // signalGroup addresses. Resolve it from the gate's own PATH because childEnv may be test-restricted.
  // Linux must not silently fall back to the detached spawn whose group forwarding failed.
  const setsid = process.platform === "linux" ? Bun.which("setsid") : null;
  if (process.platform === "linux" && setsid === null) {
    throw new Error("gate: Linux process-group forwarding requires setsid from util-linux; install it before building");
  }
  const command = setsid === null ? argv : [setsid, "--", ...argv];
  return Bun.spawn(command, {
    cwd: buildRoot,
    stdio: ["inherit", "inherit", "inherit"],
    env: childEnv,
    detached: setsid === null,
  });
}
