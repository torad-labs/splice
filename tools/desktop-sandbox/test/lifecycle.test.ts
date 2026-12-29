// The tool's own commands from start to stop, on stand-ins for the display, Java, Desktop and ffmpeg: which processes it
// ends, what it writes where, and when it says that Desktop asked the door.
import { afterEach, expect, test } from "bun:test";
import { type ChildProcess, spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { text } from "node:stream/consumers";
import type { SandboxState } from "../lib/runtime.ts";

const TOOL = resolve(import.meta.dir, "..", "main.ts");
const linux = test.skipIf(process.platform !== "linux");
const clean: (() => void)[] = [];
afterEach(() => { while (clean.length) clean.pop()!(); });

// Java: the daemon, which answers and logs its health checks, and the CLI, which knows whether Desktop asked the door.
const JAVA = String.raw`
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const root = join(process.env.HOME, "..");
if (process.argv.includes("--json")) console.log(JSON.stringify({ relaunched: existsSync(join(root, "asked")) }));
if (process.argv.includes("daemon")) {
  appendFileSync(join(import.meta.dir, "pids"), process.pid + "\n");
  const port = Number(/control_port = (\d+)/.exec(readFileSync(process.env.SPLICE_CONFIG, "utf8"))[1]);
  writeFileSync(join(root, "splice-state", "mgmt-key"), "synthetic-management-key\n");
  Bun.serve({ hostname: "127.0.0.1", port, fetch(req) {
    console.log(req.method + " " + new URL(req.url).pathname);
    if (req.method === "POST") {
      mkdirSync(join(root, "config/Claude-3p/configLibrary"), { recursive: true });
      writeFileSync(join(root, "config/Claude-3p/configLibrary/_meta.json"), "{}");
      mkdirSync(join(root, "config/Claude-3p/logs"));
      writeFileSync(join(root, "config/Claude-3p/logs/main.log"), "gateway is http://127.0.0.1:" + port + "\n");
    }
    return Response.json({ ok: true, pid: process.pid });
  } });
}
`;

/** Whether a process runs: one that has ended can stand in the table until something collects it. */
function lives(pid: number): boolean {
  if (!existsSync(`/proc/${pid}`)) return false;
  const stat = readFileSync(`/proc/${pid}/stat`, "utf8");
  return stat[stat.lastIndexOf(")") + 2] !== "Z";
}

function rig() {
  const dir = mkdtempSync(join(tmpdir(), "sandbox-lifecycle-"));
  const bin = join(dir, "bin"), person = join(dir, "person"), root = join(dir, "sandbox");
  for (const folder of [bin, person, root]) mkdirSync(folder);
  clean.push(() => {
    const pids = existsSync(join(bin, "pids")) ? readFileSync(join(bin, "pids"), "utf8").trim().split("\n").map(Number) : [];
    // Only a stand-in of this rig, never another process that has its number by now.
    for (const pid of pids) if (lives(pid) && readFileSync(`/proc/${pid}/cmdline`, "utf8").includes(bin)) process.kill(pid, "SIGKILL");
    rmSync(dir, { recursive: true });
  });
  symlinkSync(Bun.which("sleep")!, join(bin, "sleep"));
  writeFileSync(join(bin, "java.ts"), JAVA);
  writeFileSync(join(bin, "app-all.jar"), "");
  const stays = `echo $$ >> '${bin}/pids'; exec '${bin}/sleep' 600`;
  for (const [name, script] of Object.entries({
    Xvfb: `: > "${bin}/X\${1#:}"; ${stays}`,
    "dbus-run-session": stays,
    java: `exec '${process.execPath}' '${bin}/java.ts' "$@"`,
    ffmpeg: 'for out; do :; done; echo png > "$out"',
  })) writeFileSync(join(bin, name), `#!/bin/sh\n${script}\n`, { mode: 0o755 });
  // This machine's displays and managed settings are not looked at, and Desktop counts as installed.
  const preload = join(dir, "machine.ts");
  writeFileSync(preload, `import fs from "node:fs";
    import { mock } from "bun:test";
    const real = fs.existsSync;
    mock.module("node:fs", () => ({ ...fs, existsSync: path => path === "/usr/lib/claude-desktop/claude-desktop" ||
      (!path.startsWith("/etc/claude-") && real(path.replace("/tmp/.X11-unix/X", "${bin}/X").replace("/tmp/.X", "${bin}/X"))) }));`);
  const begin = (...args: string[]) => {
    const child = spawn(process.execPath, ["--preload", preload, TOOL, ...args, "--root", root], {
      // Bun keeps its caches in HOME unless told otherwise, and that is the person's here.
      env: { PATH: bin, HOME: person, SPLICE_JAR: join(bin, "app-all.jar"), BUN_INSTALL: join(dir, "bun"), BUN_RUNTIME_TRANSPILER_CACHE_PATH: "0" },
    });
    clean.push(() => void child.kill("SIGKILL"));
    return child;
  };
  const run = async (...args: string[]) => {
    const child = begin(...args);
    const ended = new Promise<number | null>(done => child.once("exit", done));
    const [out, error, status] = await Promise.all([text(child.stdout), text(child.stderr), ended]);
    return { out, error, status };
  };
  const file = join(root, "sandbox.json");
  const state = (): SandboxState => JSON.parse(readFileSync(file, "utf8"));
  const pids = () => readFileSync(join(bin, "pids"), "utf8").trim().split("\n").map(Number);
  const standIns = () => Bun.spawnSync(["pgrep", "-af", bin]).stdout.toString();
  return { person, root, file, begin, run, state, pids, standIns };
}

linux("a root whose own folders or files are links that lead out of it is refused before anything is written", async () => {
  for (const [path, leads] of [["home", "."], ["config", "."], ["logs", "."], ["sandbox.json", "not-there-yet.json"]] as const) {
    const { person, root, run } = rig();
    symlinkSync(join(person, leads), join(root, path));
    const { status, error } = await run("start", "--no-app");
    expect(status).not.toBe(0);
    expect(error).toContain("sandbox refused: " + join(root, path));
    expect(readdirSync(person)).toEqual([]);
    expect(readdirSync(root)).toEqual([path]);
  }
}, 60_000);

linux("a start that can't keep its record ends the Desktop, the daemon and the display it began", async () => {
  const { file, run, pids, standIns } = rig();
  mkdirSync(file);
  const { status, error } = await run("start");
  expect(status).not.toBe(0);
  expect(error).toContain("EISDIR");
  // Desktop can be ended before its stand-in wrote its number, so what still runs is asked of the system.
  expect(pids().length).toBeGreaterThanOrEqual(2);
  expect(standIns()).toBe("");
}, 60_000);

linux("stop and relaunch end only processes they started, and a stopped sandbox keeps no record of them", async () => {
  const { file, run, state } = rig();
  expect(await run("start")).toMatchObject({ status: 0 });
  // Its number is now what an ended process of the sandbox had.
  const bystander: ChildProcess = spawn("sleep", ["600"], { stdio: "ignore" });
  clean.push(() => void bystander.kill("SIGKILL"));
  const reused = (which: "desktopPid" | "daemonPid") => {
    const now = state();
    process.kill(now[which]!, "SIGKILL");
    writeFileSync(file, JSON.stringify({ ...now, [which]: bystander.pid }));
  };

  reused("desktopPid");
  expect(await run("relaunch")).toMatchObject({ status: 0 });
  expect([bystander.exitCode, bystander.signalCode]).toEqual([null, null]);
  const { desktopPid, displayPid } = state();
  expect([desktopPid!, displayPid].map(lives)).toEqual([true, true]);

  reused("daemonPid");
  expect(await run("stop")).toMatchObject({ status: 0, out: "stopped\n" });
  expect([bystander.exitCode, bystander.signalCode]).toEqual([null, null]);
  expect([desktopPid!, displayPid].map(lives)).toEqual([false, false]);
  expect(existsSync(file)).toBe(false);
}, 60_000);

linux("check says that Desktop asked the door once it has, not for a health check or an address in a log", async () => {
  const { root, begin } = rig();
  const child = begin("check");
  let out = "";
  child.stdout.on("data", chunk => { out += chunk; });
  const error = text(child.stderr);
  const ended = new Promise<number | null>(done => child.once("exit", done));
  while (!existsSync(join(root, "logs/desktop.log")) && child.exitCode === null) await Bun.sleep(50);
  await Bun.sleep(2_000);
  expect(out).toBe("step: configuration applied\n");
  expect(readFileSync(join(root, "logs/daemon.log"), "utf8")).toContain("GET /health");
  writeFileSync(join(root, "asked"), "");
  expect([await ended, await error]).toEqual([0, ""]);
  expect(out).toContain("step: Desktop asked the door\n");
  expect(out).toContain("PASS\n");
}, 60_000);
