// Runtime lifecycle for tools/desktop-sandbox (docs/specs/desktop-full.md, outcome 8).
// Starts an isolated X display (Xvfb or Xephyr), a fresh splice daemon on free loopback ports, and the installed
// Claude Desktop under dbus-run-session + --password-store=basic with HOME/XDG_CONFIG_HOME inside the sandbox root.

import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import {
  closeSync,
  existsSync,
  mkdirSync,
  openSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from "node:fs";
import { dirname, join, resolve } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";
import { waitForDaemonHealth } from "../../e2e/src/lib/private-daemon.ts";
import { freePort } from "../../lib/testing/ports.ts";
import { assertContained, assertSafeSandboxRoot } from "./paths.ts";

export const DESKTOP_BIN = "/usr/lib/claude-desktop/claude-desktop";
export const REPO_ROOT = resolve(dirname(import.meta.path), "..", "..", "..");

/** Each pid is kept with when its process began (startOf): the system gives an ended one's number to another. */
export interface SandboxState {
  root: string;
  display: string;
  displayPid: number;
  displayStart: string | undefined;
  controlPort: number;
  headPort: number;
  daemonPid: number;
  daemonStart: string | undefined;
  desktopPid: number | null;
  desktopStart: string | undefined;
  jar: string;
  watch: boolean;
}

export function stateFile(root: string): string {
  return join(root, "sandbox.json");
}

export function readState(root: string): SandboxState {
  const file = stateFile(root);
  if (!existsSync(file)) {
    throw new Error(`no running sandbox state at ${file}; run 'start' first`);
  }
  return JSON.parse(readFileSync(file, "utf8")) as SandboxState;
}

export function writeState(state: SandboxState): void {
  writeFileSync(stateFile(state.root), JSON.stringify(state, null, 2) + "\n", "utf8");
}

/** The folders a start makes in the root, and what is written in them by name. */
const FOLDERS = ["home", "home/.claude", "config", "data", "cache", "runtime", "splice-home", "splice-state", "splice-config", "logs"];
const WRITTEN = [
  ...FOLDERS, "config/Claude", "config/Claude-3p", "splice-config/splice.toml", "sandbox.json",
  "logs/display.log", "logs/daemon.log", "logs/desktop.log",
];

/** The jar :app:shadowJar writes (`archiveFileName` in app/build.gradle.kts). */
const BUILD_JAR = "app-all.jar";

/** Where Claude Code and Claude Desktop read an administrator's managed settings on Linux. Both programs hard-code
 *  these folders: no environment variable or flag moves them or turns them off. */
const HOST_POLICY_DIRS = ["/etc/claude-code", "/etc/claude-desktop"];

/** Locate the splice gateway jar from SPLICE_JAR or app/build/libs. */
export function resolveJar(): string {
  const fromEnv = process.env.SPLICE_JAR?.trim();
  if (fromEnv && existsSync(fromEnv)) return fromEnv;
  const candidate = join(REPO_ROOT, "app", "build", "libs", BUILD_JAR);
  if (existsSync(candidate)) return candidate;
  throw new Error(
    `splice jar not found; set SPLICE_JAR=/path/to/splice.jar or build :app:shadowJar (it writes app/build/libs/${BUILD_JAR})`,
  );
}

/** The managed-settings folders of this machine that the sandboxed Claude would read. */
export function hostPolicyDirs(): string[] {
  return HOST_POLICY_DIRS.filter((dir) => existsSync(dir));
}

/** The two JVM properties that point splice's own reads of managed settings at files inside the sandbox root, where
 *  nothing exists. They move splice's reads only: Claude Code and Desktop need the mount below. */
export function policyJavaArgs(root: string): string[] {
  return [
    `-Dsplice.managedSettingsDir=${join(root, "policy", "claude-code")}`,
    `-Dsplice.desktopManagedFile=${join(root, "policy", "claude-desktop", "managed-settings.json")}`,
  ];
}

/** What launches Desktop, hiding the machine's managed-settings folders behind empty ones when it can. A private mount
 *  namespace (bubblewrap) is the only way: the folders are fixed paths inside the programs. Without bubblewrap the
 *  sandbox cannot hide them, so it says which ones Desktop will read. */
export function desktopLaunchPrefix(dirs: string[] = hostPolicyDirs()): string[] {
  if (dirs.length === 0) return [];
  const bwrap = Bun.which("bwrap");
  if (!bwrap) {
    console.error(
      `sandbox warning: ${dirs.join(" and ")} exist${dirs.length === 1 ? "s" : ""} on this machine and Desktop will ` +
        "read them, so this sandbox is not isolated from that policy. Install bubblewrap (bwrap) and the sandbox hides them.",
    );
    return [];
  }
  return [bwrap, "--bind", "/", "/", "--dev-bind", "/dev", "/dev", ...dirs.flatMap((dir) => ["--tmpfs", dir])];
}

/** Build the completely isolated environment for splice and Desktop inside `root`. */
export function sandboxEnv(root: string, display?: string): Record<string, string> {
  const home = join(root, "home");
  const config = join(root, "config");
  const stateDir = join(root, "splice-state");
  const spliceConfig = join(root, "splice-config");
  const claudeDir = join(home, ".claude");
  const out: Record<string, string> = {
    PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
    HOME: home,
    XDG_CONFIG_HOME: config,
    XDG_DATA_HOME: join(root, "data"),
    XDG_CACHE_HOME: join(root, "cache"),
    XDG_RUNTIME_DIR: join(root, "runtime"),
    CLAUDE_CONFIG_DIR: claudeDir,
    SPLICE_HOME: join(root, "splice-home"),
    SPLICE_STATE_DIR: stateDir,
    SPLICE_CONFIG_DIR: spliceConfig,
    SPLICE_CONFIG: join(spliceConfig, "splice.toml"),
    NO_AT_BRIDGE: "1",
  };
  if (display) out.DISPLAY = display;
  if (process.env.JAVA_HOME) out.JAVA_HOME = process.env.JAVA_HOME;
  return out;
}

/** Pick a free X display number (:50 .. :199). */
function pickDisplay(): string {
  for (let n = 50; n < 200; n++) {
    if (!existsSync(`/tmp/.X${n}-lock`) && !existsSync(`/tmp/.X11-unix/X${n}`)) {
      return `:${n}`;
    }
  }
  throw new Error("no free X display number available in :50..:199");
}

function sleep(ms: number): Promise<void> {
  return new Promise((r) => setTimeout(r, ms));
}

function alive(pid: number | null | undefined): boolean {
  if (!pid || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    if (isErrno(err, "EPERM")) return true;
    throw err;
  }
}

/** When a process began, in clock ticks since boot; undefined once it is gone. */
export function startOf(pid: number): string | undefined {
  let stat: string;
  try {
    stat = readFileSync(`/proc/${pid}/stat`, "utf8");
  } catch (err) {
    if (isErrno(err, "ENOENT", "ESRCH")) return undefined;
    throw err;
  }
  // The 22nd field. The second, the program's name, can hold spaces and brackets of its own.
  return stat.slice(stat.lastIndexOf(")") + 2).split(" ")[19];
}

/** Stops a process of the state file, unless it has ended and its number is another's now. */
export function stopRecorded(pid: number | null, start: string | undefined): void {
  if (pid !== null && startOf(pid) === start) stopProcess(pid);
}

export function stopProcess(pid: number | null | undefined): void {
  if (!alive(pid)) return;
  try {
    process.kill(-pid!, "SIGTERM");
  } catch (groupErr) {
    if (!isErrno(groupErr, "ESRCH", "EPERM")) recordHandledError("desktop-sandbox.sigtermGroup", groupErr);
    try {
      process.kill(pid!, "SIGTERM");
    } catch (procErr) {
      if (!isErrno(procErr, "ESRCH")) recordHandledError("desktop-sandbox.sigtermProcess", procErr);
    }
  }
  const deadline = Date.now() + 3_000;
  while (Date.now() < deadline && alive(pid)) {
    Bun.sleepSync(50);
  }
  if (alive(pid)) {
    try {
      process.kill(-pid!, "SIGKILL");
    } catch (groupErr) {
      if (!isErrno(groupErr, "ESRCH", "EPERM")) recordHandledError("desktop-sandbox.sigkillGroup", groupErr);
      try {
        process.kill(pid!, "SIGKILL");
      } catch (procErr) {
        if (!isErrno(procErr, "ESRCH")) recordHandledError("desktop-sandbox.sigkillProcess", procErr);
      }
    }
  }
}

function startDisplay(root: string, watch: boolean): { display: string; pid: number } {
  const display = pickDisplay();
  const bin = watch ? "Xephyr" : "Xvfb";
  const args = watch
    ? [display, "-screen", "1280x800", "-ac"]
    : [display, "-screen", "0", "1280x800x24", "-ac", "-nolisten", "tcp"];
  const logFd = openSync(join(root, "logs", "display.log"), "a");
  const child = spawn(bin, args, { detached: true, stdio: ["ignore", logFd, logFd] });
  closeSync(logFd);
  child.unref();
  if (!child.pid) throw new Error(`failed to start ${bin} on ${display}`);
  return { display, pid: child.pid };
}

async function waitForDisplay(display: string, pid: number): Promise<void> {
  const num = display.replace(/^:/, "");
  const sock = `/tmp/.X11-unix/X${num}`;
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    if (!alive(pid)) throw new Error(`display server on ${display} exited early`);
    if (existsSync(sock)) return;
    await sleep(100);
  }
  throw new Error(`timed out waiting for X display ${display}`);
}

export function runSpliceCli(
  root: string,
  jar: string,
  args: string[],
  display?: string,
): { code: number; stdout: string; stderr: string } {
  const r = spawnSync("java", [...policyJavaArgs(root), "-jar", jar, ...args], {
    env: sandboxEnv(root, display),
    encoding: "utf8",
    timeout: 60_000,
  });
  return { code: r.status ?? -1, stdout: r.stdout ?? "", stderr: r.stderr ?? "" };
}

/** Ends a child this process spawned. Waiting for its exit event reaps it: a zombie still answers signal 0, so
 *  `stopProcess` alone would wait out its whole grace period on a child of this very process. */
async function endOwnedChild(child: ChildProcess): Promise<void> {
  if (child.pid && child.exitCode === null && child.signalCode === null) {
    const exited = new Promise<void>((ok) => child.once("exit", () => ok()));
    try {
      process.kill(-child.pid, "SIGTERM");
    } catch (err) {
      if (!isErrno(err, "ESRCH", "EPERM")) recordHandledError("desktop-sandbox.sigtermOwnedChild", err);
    }
    await Promise.race([exited, sleep(5_000)]);
  }
  stopProcess(child.pid);
}

/** Starts the sandbox daemon in its own process group and returns its pid once its control port answers as that very
 *  child. The port was released by freePort, so a stranger may hold it; the management key goes to that port later
 *  (desktopOn), so a stranger's answer is never accepted. A child that does not get there is stopped here. */
export async function startDaemon(
  root: string,
  jar: string,
  controlPort: number,
  headPort: number,
  upstreamUrl?: string,
): Promise<number> {
  const cfgDir = join(root, "splice-config");
  const baseUrl = upstreamUrl ?? "http://127.0.0.1:1";
  const toml = [
    "[daemon]",
    `control_port = ${controlPort}`,
    "",
    "[providers.sandbox]",
    'dialect = "openai-chat"',
    `base_url = "${baseUrl}"`,
    'auth = { kind = "api-key", env = "SPLICE_SANDBOX_KEY" }',
    "[[providers.sandbox.models]]",
    'id = "sandbox-model"',
    "context_window = 200000",
    "",
    "[heads.sandbox]",
    'provider = "sandbox"',
    `port = ${headPort}`,
    'discovery_prefix = "claude-sandbox--"',
    'pinned_model = "sandbox-model"',
    "[heads.sandbox.claude]",
    'command = "claude-sandbox"',
    "",
  ].join("\n");
  writeFileSync(join(cfgDir, "splice.toml"), toml, "utf8");
  const logFd = openSync(join(root, "logs", "daemon.log"), "a");
  const child = spawn("java", [...policyJavaArgs(root), "-jar", jar, "daemon", "--foreground"], {
    env: { ...sandboxEnv(root), SPLICE_SANDBOX_KEY: "sandbox-key" },
    detached: true,
    stdio: ["ignore", logFd, logFd],
  });
  closeSync(logFd);
  child.unref();
  if (!child.pid) throw new Error("failed to spawn splice daemon");

  try {
    await waitForDaemonHealth(child, controlPort, 30_000);
  } catch (err) {
    await endOwnedChild(child);
    throw new Error(`${err instanceof Error ? err.message : "splice daemon did not start"} (log: ${join(root, "logs", "daemon.log")})`);
  }
  return child.pid;
}

export function launchDesktop(root: string, display: string): number {
  if (!existsSync(DESKTOP_BIN)) {
    throw new Error(`Claude Desktop binary not found at ${DESKTOP_BIN}`);
  }
  const env = sandboxEnv(root, display);
  const logFd = openSync(join(root, "logs", "desktop.log"), "a");
  const [launcher, ...launcherArgs] = [...desktopLaunchPrefix(), "dbus-run-session"];
  const child = spawn(
    launcher!,
    [
      ...launcherArgs,
      "--",
      DESKTOP_BIN,
      "--password-store=basic",
      "--no-sandbox",
      "--disable-gpu",
      `--user-data-dir=${join(root, "config", "Claude")}`,
    ],
    {
      env,
      detached: true,
      stdio: ["ignore", logFd, logFd],
    },
  );
  closeSync(logFd);
  child.unref();
  if (!child.pid) throw new Error("failed to start Claude Desktop in sandbox");
  return child.pid;
}

export async function startSandbox(opts: {
  root: string;
  watch?: boolean;
  launchApp?: boolean;
  upstreamUrl?: string;
}): Promise<SandboxState> {
  const safeRoot = assertSafeSandboxRoot(opts.root);
  assertContained(safeRoot, WRITTEN);
  const jar = resolveJar();
  for (const sub of FOLDERS) {
    mkdirSync(join(safeRoot, sub), { recursive: true, mode: 0o700 });
  }
  const controlPort = await freePort();
  const headPort = await freePort();
  const disp = startDisplay(safeRoot, Boolean(opts.watch));
  // No state file names these processes until the start finishes, so `stop` could not find them: a start that fails
  // takes down what it began.
  const started = [disp.pid];
  try {
    await waitForDisplay(disp.display, disp.pid);
    const daemonPid = await startDaemon(safeRoot, jar, controlPort, headPort, opts.upstreamUrl);
    started.push(daemonPid);
    const desktopPid = opts.launchApp === false ? null : launchDesktop(safeRoot, disp.display);
    if (desktopPid !== null) started.push(desktopPid);
    const state: SandboxState = {
      root: safeRoot,
      display: disp.display,
      displayPid: disp.pid,
      displayStart: startOf(disp.pid),
      controlPort,
      headPort,
      daemonPid,
      daemonStart: startOf(daemonPid),
      desktopPid,
      desktopStart: desktopPid === null ? undefined : startOf(desktopPid),
      jar,
      watch: Boolean(opts.watch),
    };
    writeState(state);
    return state;
  } catch (err) {
    for (const pid of started.reverse()) stopProcess(pid);
    throw err;
  }
}

export function captureShot(state: SandboxState, outPath: string): string {
  const abs = resolve(outPath);
  mkdirSync(dirname(abs), { recursive: true });
  const r = spawnSync(
    "ffmpeg",
    ["-y", "-loglevel", "error", "-f", "x11grab", "-video_size", "1280x800", "-i", state.display, "-frames:v", "1", abs],
    { env: sandboxEnv(state.root, state.display), encoding: "utf8", timeout: 20_000 },
  );
  if (r.status !== 0 || !existsSync(abs) || statSync(abs).size === 0) {
    throw new Error(`screenshot failed: ${r.stderr || r.stdout}`);
  }
  return abs;
}

export function runXdotool(state: SandboxState, args: string[]): void {
  const r = spawnSync("xdotool", args, {
    env: sandboxEnv(state.root, state.display),
    encoding: "utf8",
    timeout: 15_000,
  });
  if (r.status !== 0) {
    throw new Error(`xdotool ${args.join(" ")} failed: ${r.stderr || r.stdout}`);
  }
}

export function stopSandbox(root: string, removeRoot = false): void {
  const file = stateFile(root);
  if (existsSync(file)) {
    const state = readState(root);
    stopRecorded(state.desktopPid, state.desktopStart);
    stopRecorded(state.daemonPid, state.daemonStart);
    stopRecorded(state.displayPid, state.displayStart);
    // They are gone, so the record of them goes too.
    rmSync(file);
  }
  if (removeRoot && existsSync(root)) {
    rmSync(root, { recursive: true, force: true });
  }
}

/** The sandbox uses the host runtime on PATH and its own daemon and management key. */
export async function desktopOn(state: SandboxState, model: string): Promise<void> {
  // The management key goes only to the daemon this sandbox started, never to whatever holds the port now.
  await waitForDaemonHealth({ pid: state.daemonPid, exitCode: null, signalCode: null }, state.controlPort, 10_000);
  const key = readFileSync(join(state.root, "splice-state", "mgmt-key"), "utf8").trim();
  const res = await fetch(`http://127.0.0.1:${state.controlPort}/api/desktop/on`, {
    method: "POST",
    headers: { Authorization: `Bearer ${key}`, "Content-Type": "application/json" },
    body: JSON.stringify({ model, replace_default: true }),
  });
  if (!res.ok) throw new Error(`desktop on failed (${res.status}): ${await res.text()}`);
}
