// Shared Splice daemon process launcher, health/readiness polling, and shutdown helpers.
import { spawn, type ChildProcess, type StdioOptions } from "node:child_process";
import { closeSync, existsSync, fstatSync, openSync, readdirSync, readFileSync, readSync } from "node:fs";
import { isErrno, recordHandledError } from "../gate/src/lib/handled-error";

export interface DaemonHealthBody {
  readonly ok?: boolean;
  readonly pid?: number;
  readonly readyHeads?: number;
  readonly process?: { readonly pid?: number };
  readonly [key: string]: unknown;
}

export type DaemonStartFailureReason = "spawn" | "early_exit" | "timeout";

export class DaemonStartError extends Error {
  constructor(
    message: string,
    readonly reason: DaemonStartFailureReason,
    readonly elapsedMs: number,
    readonly logTail: string,
    readonly exitCode: number | null = null,
    readonly signalCode: NodeJS.Signals | null = null,
  ) {
    super(message);
    this.name = "DaemonStartError";
  }
}

export interface WaitForReadyOptions {
  /** Predicate returning true once the daemon is ready to accept traffic. */
  readonly isReady: () => Promise<boolean> | boolean;
  /** Optional early-exit check; return a failure reason string if the process died before readiness. */
  readonly checkExited?: () => string | null;
  /** Optional hook called at the top of each poll iteration (e.g. throw on SIGINT). */
  readonly beforePoll?: () => void;
  /** Total readiness budget in ms (default 30_000). */
  readonly timeoutMs?: number;
  /** Delay between polls in ms (default 150). */
  readonly pollIntervalMs?: number;
  /** Optional custom clock returning elapsed ms (defaults to `performance.now`). */
  readonly now?: () => number;
  /** Optional custom sleep function (defaults to `Bun.sleep`). */
  readonly sleep?: (ms: number) => Promise<void>;
  /** Human-readable label included in timeout errors (default `"splice daemon"`). */
  readonly label?: string;
  /** Supplies a bounded diagnostic tail when throwing `DaemonStartError`. */
  readonly getLogTail?: () => string;
}

export interface StartDaemonOptions {
  /** Exact argv (`[program, ...args]`). Either `command` or `jar` must be provided. */
  readonly command?: readonly string[];
  /** Convenience: builds `[javaBin ?? "java", ...jvmArgs, "-jar", jar, "daemon", ...daemonArgs]`. */
  readonly jar?: string;
  readonly javaBin?: string;
  readonly jvmArgs?: readonly string[];
  readonly daemonArgs?: readonly string[];
  readonly cwd?: string;
  readonly env?: NodeJS.ProcessEnv;
  /** Spawn in its own process group and unref so the parent CLI may exit. */
  readonly detached?: boolean;
  /** Redirect stdout and stderr to this file path (ignored if `stdio` is also specified). */
  readonly logFile?: string;
  /** File open mode when `logFile` is set (default `"a"`). */
  readonly logMode?: "a" | "w";
  /** Explicit Node `child_process.spawn` stdio option (overrides `logFile` / default pipes). */
  readonly stdio?: StdioOptions;
  /** Stream callback invoked for piped stdout/stderr chunks. */
  readonly onOutput?: (chunk: Buffer, stream: "stdout" | "stderr") => void;
  /** Invoked immediately after spawn, before readiness polling starts. */
  readonly onSpawn?: (proc: ChildProcess) => void;
  /** Control port for default `GET http://127.0.0.1:<port>/health` readiness polling. */
  readonly controlPort?: number;
  /** Optional validator over the parsed `/health` JSON body. */
  readonly checkHealth?: (body: DaemonHealthBody, proc: ChildProcess) => boolean;
  /** Custom readiness predicate; replaces default `/health` polling when provided. */
  readonly isReady?: (proc: ChildProcess) => Promise<boolean> | boolean;
  /** Called at the top of each poll iteration; throw to abort startup. */
  readonly beforePoll?: (proc: ChildProcess) => void;
  /** Total readiness budget in ms (default 30_000). */
  readonly timeoutMs?: number;
  /** Delay between polls in ms (default 150). */
  readonly pollIntervalMs?: number;
  /** Per-probe fetch timeout for default `/health` check in ms (default 1_500). */
  readonly probeTimeoutMs?: number;
  /** Operation label passed to `recordHandledError` during transient health poll failures. */
  readonly errorTag?: string;
  /** Stop the spawned process if readiness fails before returning (default `true`). */
  readonly stopOnFailure?: boolean;
  /** Human-readable label for timeout/early-exit diagnostics. */
  readonly label?: string;
  /** Max trailing characters kept for error messages (default 3_000); 0 keeps none. */
  readonly logTailChars?: number;
}

export interface StartedDaemon {
  readonly proc: ChildProcess;
  readonly pid: number;
  readonly logFile?: string;
  readonly logTail: () => string;
  readonly stop: (graceMs?: number) => Promise<void>;
}

/** Returns true when `pid` refers to a live (non-zombie) OS process. */
export function isProcessAlive(pid: number | null | undefined): boolean {
  if (!pid || pid <= 0) return false;
  try {
    process.kill(pid, 0);
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    if (isErrno(err, "EPERM")) return true;
    throw err;
  }
  if (process.platform === "linux") {
    try {
      const status = readFileSync(`/proc/${pid}/status`, "utf8");
      if (/^State:\s+Z\b/m.test(status)) return false;
    } catch (err) {
      if (isErrno(err, "ENOENT", "ESRCH")) return false;
      if (!isErrno(err, "EACCES", "EPERM")) recordHandledError("tools-lib.daemon.procStatus", err);
    }
  }
  return true;
}

/** Returns true while the process group `pgid` has a live (non-zombie) member this user may signal. */
function isGroupAlive(pgid: number): boolean {
  try {
    process.kill(-pgid, 0);
  } catch (err) {
    // macOS answers EPERM for a group of nothing but zombies.
    if (isErrno(err, "ESRCH", "EPERM")) return false;
    throw err;
  }
  // Linux also signals zombies, and a leader this process has not reaped yet is one.
  if (process.platform !== "linux" || isProcessAlive(pgid)) return true;
  return readdirSync("/proc").some((entry) => {
    if (!/^\d+$/.test(entry)) return false;
    try {
      const stat = readFileSync(`/proc/${entry}/stat`, "utf8");
      const [state, , pgrp] = stat.slice(stat.lastIndexOf(")") + 2).split(" ");
      return Number(pgrp) === pgid && state !== "Z";
    } catch (err) {
      if (isErrno(err, "ENOENT", "ESRCH")) return false;
      throw err;
    }
  });
}

/**
 * What a stop signals and waits for, as `process.kill` takes it: the group `pid` leads (negative), else `pid` alone.
 * Chosen once, before the first signal: a group outlives its leader, and the leader's own pid may be reused.
 */
function stopTarget(pid: number): number | null {
  if (isGroupAlive(pid)) return -pid;
  return isProcessAlive(pid) ? pid : null;
}

function isTargetAlive(target: number): boolean {
  return target < 0 ? isGroupAlive(-target) : isProcessAlive(target);
}

function signalTarget(target: number, signal: NodeJS.Signals, tag: string): void {
  try {
    process.kill(target, signal);
  } catch (err) {
    if (!isErrno(err, "ESRCH")) recordHandledError(tag, err);
  }
}

function survivedKill(target: number): Error {
  return new Error(`${target < 0 ? "process group" : "process"} ${Math.abs(target)} is still running after SIGKILL`);
}

/**
 * Synchronously stops a PID (or its whole process group when it leads one): SIGTERM, wait up to `graceMs`, then
 * SIGKILL. Throws if anything is still running after that.
 */
export function stopProcessSync(pid: number | null | undefined, graceMs = 3_000): void {
  if (!pid) return;
  const target = stopTarget(pid);
  if (target === null) return;
  const waitUntilGone = (ms: number): boolean => {
    const deadline = Date.now() + ms;
    while (isTargetAlive(target)) {
      if (Date.now() >= deadline) return false;
      Bun.sleepSync(50);
    }
    return true;
  };
  signalTarget(target, "SIGTERM", "tools-lib.daemon.sigtermSync");
  if (waitUntilGone(graceMs)) return;
  signalTarget(target, "SIGKILL", "tools-lib.daemon.sigkillSync");
  if (!waitUntilGone(3_000)) throw survivedKill(target);
}

async function stopPid(pid: number, graceMs: number): Promise<void> {
  const target = stopTarget(pid);
  if (target === null) return;
  const waitUntilGone = async (ms: number): Promise<boolean> => {
    const deadline = Date.now() + ms;
    while (isTargetAlive(target)) {
      if (Date.now() >= deadline) return false;
      await Bun.sleep(50);
    }
    return true;
  };
  signalTarget(target, "SIGTERM", "tools-lib.daemon.sigtermPid");
  if (await waitUntilGone(graceMs)) return;
  signalTarget(target, "SIGKILL", "tools-lib.daemon.sigkillPid");
  if (!(await waitUntilGone(3_000))) throw survivedKill(target);
}

/**
 * Gracefully stops a ChildProcess, or a PID with the process group it leads: SIGTERM, wait up to `graceMs`, then
 * SIGKILL. For a PID it throws if anything is still running after that.
 */
export async function stopProcess(target: ChildProcess | number, graceMs = 5_000): Promise<void> {
  if (typeof target === "number") return stopPid(target, graceMs);

  if (target.exitCode !== null || target.signalCode !== null) return;
  const exited = new Promise<void>((resolve) => {
    target.once("exit", () => resolve());
  });
  try {
    target.kill("SIGTERM");
  } catch (err) {
    if (!isErrno(err, "ESRCH")) recordHandledError("tools-lib.daemon.sigtermChild", err);
  }
  await Promise.race([exited, Bun.sleep(graceMs)]);
  if (target.exitCode === null && target.signalCode === null) {
    try {
      target.kill("SIGKILL");
    } catch (err) {
      if (!isErrno(err, "ESRCH")) recordHandledError("tools-lib.daemon.sigkillChild", err);
    }
    await Promise.race([exited, Bun.sleep(3_000)]);
  }
}

/**
 * Probes `GET http://127.0.0.1:<controlPort>/health`, returning the parsed JSON body on HTTP 2xx. Null for any other
 * status, no answer, or a body that is not JSON.
 */
export async function probeHealth(
  controlPort: number,
  timeoutMs = 1_500,
  errorTag = "tools-lib.daemon.healthPoll",
): Promise<DaemonHealthBody | null> {
  try {
    const res = await fetch(`http://127.0.0.1:${controlPort}/health`, {
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (!res.ok) return null;
    try {
      return (await res.json()) as DaemonHealthBody;
    } catch (parseErr) {
      recordHandledError(`${errorTag}.json`, parseErr);
      return null;
    }
  } catch (err) {
    recordHandledError(errorTag, err);
    return null;
  }
}

/**
 * Polls `isReady` until it returns true, the process exits early (`checkExited`), or `timeoutMs` elapses.
 * Throws `DaemonStartError` on early exit or timeout. The budget covers `isReady` itself, which is not waited for past
 * it, and a process that exits while `isReady` runs is not ready whatever it answers.
 */
export async function waitForReady(options: WaitForReadyOptions): Promise<void> {
  const timeoutMs = options.timeoutMs ?? 30_000;
  const pollIntervalMs = options.pollIntervalMs ?? 150;
  const now = options.now ?? (() => performance.now());
  const sleep = options.sleep ?? ((ms: number) => Bun.sleep(ms));
  const label = options.label ?? "splice daemon";
  const tail = () => options.getLogTail?.() ?? "";

  const started = now();
  const deadline = started + timeoutMs;
  const throwIfExited = () => {
    const exitReason = options.checkExited?.();
    if (exitReason === null || exitReason === undefined) return;
    const log = tail();
    const suffix = log ? `\n${log}` : "";
    throw new DaemonStartError(`${label} exited early (${exitReason})${suffix}`, "early_exit", now() - started, log);
  };
  for (;;) {
    options.beforePoll?.();
    throwIfExited();
    const budget = Promise.withResolvers<false>();
    const timer = setTimeout(() => budget.resolve(false), deadline - now());
    let ready: boolean;
    try {
      ready = await Promise.race([options.isReady(), budget.promise]);
    } finally {
      clearTimeout(timer);
    }
    throwIfExited();
    if (ready && now() <= deadline) return;
    if (now() >= deadline) {
      const log = tail();
      const suffix = log ? `\n${log}` : "";
      throw new DaemonStartError(
        `timed out waiting for ${label} after ${Math.round(now() - started)}ms${suffix}`,
        "timeout",
        now() - started,
        log,
      );
    }
    await sleep(Math.min(pollIntervalMs, deadline - now()));
  }
}

/** The last `chars` characters of `file`, read from its end: a daemon log can be any size. */
function readTail(file: string, chars: number): string {
  const fd = openSync(file, "r");
  try {
    const { size } = fstatSync(fd);
    // At most 3 UTF-8 bytes per UTF-16 unit; the fourth leaves room for a character cut at the start.
    const bytes = Buffer.alloc(Math.min(size, chars * 4));
    const read = readSync(fd, bytes, 0, bytes.length, size - bytes.length);
    return bytes.toString("utf8", 0, read).slice(-chars);
  } finally {
    closeSync(fd);
  }
}

function buildArgv(options: StartDaemonOptions): readonly string[] {
  if (options.command && options.command.length > 0) return options.command;
  if (!options.jar) {
    throw new Error("startDaemon requires either `command` or `jar`");
  }
  const java = options.javaBin ?? "java";
  const jvmArgs = options.jvmArgs ?? [];
  const daemonArgs = options.daemonArgs ?? [];
  return [java, ...jvmArgs, "-jar", options.jar, "daemon", ...daemonArgs];
}

/**
 * Spawns a Splice daemon process and waits until it reports ready (via `/health` on `controlPort` or
 * a custom `isReady` predicate). Cleans up the spawned child on startup failure by default.
 */
export async function startDaemon(options: StartDaemonOptions): Promise<StartedDaemon> {
  const argv = buildArgv(options);
  const [program, ...args] = argv;
  if (!program) throw new Error("startDaemon command argv must not be empty");
  if (!options.isReady && options.controlPort === undefined) {
    throw new Error("startDaemon requires either `controlPort` or `isReady`");
  }

  const maxTailChars = options.logTailChars ?? 3_000;
  let capturedOutput = "";
  const appendCaptured = (chunk: Buffer) => {
    if (maxTailChars === 0) return;
    capturedOutput = (capturedOutput + chunk.toString("utf8")).slice(-maxTailChars);
  };

  const logFile = options.stdio === undefined ? options.logFile : undefined;
  let openedLogFd: number | undefined;
  let stdio: StdioOptions;
  if (options.stdio !== undefined) {
    stdio = options.stdio;
  } else if (logFile !== undefined) {
    openedLogFd = openSync(logFile, options.logMode ?? "a");
    stdio = ["ignore", openedLogFd, openedLogFd];
  } else {
    stdio = ["ignore", "pipe", "pipe"];
  }

  let proc: ChildProcess;
  try {
    proc = spawn(program, args, {
      cwd: options.cwd,
      env: options.env,
      detached: options.detached,
      stdio,
    });
  } catch (err) {
    if (openedLogFd !== undefined) closeSync(openedLogFd);
    throw err;
  }
  if (openedLogFd !== undefined) closeSync(openedLogFd);

  let spawnError: Error | null = null;
  proc.once("error", (err) => {
    spawnError = err;
  });

  if (proc.stdout) {
    proc.stdout.on("data", (chunk: Buffer) => {
      appendCaptured(chunk);
      options.onOutput?.(chunk, "stdout");
    });
  }
  if (proc.stderr) {
    proc.stderr.on("data", (chunk: Buffer) => {
      appendCaptured(chunk);
      options.onOutput?.(chunk, "stderr");
    });
  }

  if (options.detached) proc.unref();

  const pid = proc.pid;
  if (!pid) {
    throw new DaemonStartError(`failed to spawn ${program}`, "spawn", 0, capturedOutput);
  }

  const logTail = (): string => {
    if (maxTailChars > 0 && logFile !== undefined && existsSync(logFile)) {
      try {
        return readTail(logFile, maxTailChars);
      } catch (err) {
        recordHandledError("tools-lib.daemon.readLogTail", err);
      }
    }
    return capturedOutput;
  };

  const label = options.label ?? (options.controlPort !== undefined ? `splice daemon on :${options.controlPort}` : "splice daemon");
  const isReady = options.isReady
    ? () => options.isReady!(proc)
    : async () => {
        const body = await probeHealth(options.controlPort!, options.probeTimeoutMs ?? 1_500, options.errorTag);
        if (body === null) return false;
        return options.checkHealth ? options.checkHealth(body, proc) : true;
      };

  const stop = async (graceMs = 5_000): Promise<void> => {
    if (options.detached) {
      await stopProcess(pid, graceMs);
    } else {
      await stopProcess(proc, graceMs);
    }
  };

  try {
    options.onSpawn?.(proc);
    await waitForReady({
      isReady,
      beforePoll: options.beforePoll ? () => options.beforePoll!(proc) : undefined,
      checkExited: () => {
        if (spawnError) return `spawn error: ${spawnError.message}`;
        if (proc.exitCode !== null || proc.signalCode !== null) {
          return proc.signalCode ? `signal ${proc.signalCode}` : `exit ${proc.exitCode}`;
        }
        if (options.detached && !isProcessAlive(pid)) return "process exited";
        return null;
      },
      timeoutMs: options.timeoutMs ?? 30_000,
      pollIntervalMs: options.pollIntervalMs ?? 150,
      label,
      getLogTail: logTail,
    });
  } catch (err) {
    if (options.stopOnFailure !== false) {
      try {
        await stop(3_000);
      } catch (cleanupErr) {
        recordHandledError("tools-lib.daemon.cleanupOnFailure", cleanupErr);
      }
    }
    if (err instanceof DaemonStartError) {
      throw new DaemonStartError(
        err.message,
        err.reason,
        err.elapsedMs,
        err.logTail,
        proc.exitCode,
        proc.signalCode,
      );
    }
    throw err;
  }

  return { proc, pid, logFile, logTail, stop };
}
