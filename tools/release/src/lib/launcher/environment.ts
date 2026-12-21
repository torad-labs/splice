import { existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { exitStatusOf } from "../../../../gate/src/lib/status.ts";
import { type Daemon } from "./daemon.ts";

/** The selector env vars that mean "a harness's own daemon": the unit is never touched for these.
 *  The same nine the shim's `unitDefaults()` reads. */
export const SELECTORS = [
  "SPLICE_CONFIG", "XDG_CONFIG_HOME", "SPLICE_JAR", "SPLICE_SHARE_DIR", "SPLICE_STATE_DIR",
  "CLAUDEX_STATE_DIR", "SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT", "CONTROL_PORT",
] as const;

export interface Ctx {
  readonly dir: string;
  readonly shim: string;
  readonly daemon: Daemon;
  readonly env: Record<string, string>;
  /** the harness's own daemon: the selectors that aim the shim at this sandbox */
  readonly harness: Record<string, string>;
  readonly captures: { java: string; javaArgv: string; unit: string; unitRestarts: string; pwned: string; bootLog: string };
  readonly stateDir: string;
  readonly daemonState: string;
  /** a memory limit, like systemd's MemoryMax=8G, that the arms sizing by memory run the shim and its JVM under, the
   *  way a container or a unit with MemoryMax holds them; unset, they run under the machine's own memory */
  readonly memoryMax?: string;
  launch(env: Record<string, string | undefined>, argv?: readonly string[], command?: string): Promise<Run>;
  cold(): void;
}

interface Run {
  readonly code: number;
  readonly stderr: string;
  /** stdout and stderr together, as `2>&1` produced */
  readonly output: string;
}

/** One arm of the rehearsal: a name, and a problem string when it fails. ASYNC, and every arm
 *  awaits its launch: the mock daemon serves from THIS process, so a blocking `spawnSync` would
 *  hold the event loop while the shim waits for a /health that can never be answered — measured,
 *  before this was async: 112s of the shim's own timeouts and "<no request>" on the first arm. */
export interface Arm {
  readonly name: string;
  readonly run: (ctx: Ctx) => Promise<string | null>;
}

export const read = (path: string): string => (existsSync(path) ? readFileSync(path, "utf8").trim() : "");

export function selectorValue(selector: string, ctx: Ctx): string {
  switch (selector) {
    case "SPLICE_CONFIG":
      return join(ctx.dir, "home", ".config", "splice", "splice.toml");
    case "XDG_CONFIG_HOME":
      return join(ctx.dir, "home", ".config");
    case "SPLICE_JAR":
      return join(ctx.dir, "home", ".local", "share", "splice", "splice.jar");
    case "SPLICE_SHARE_DIR":
      return join(ctx.dir, "home", ".local", "share", "splice");
    case "SPLICE_STATE_DIR":
    case "CLAUDEX_STATE_DIR":
      return join(ctx.dir, "home", ".splice", "state");
    default:
      return String(ctx.daemon.toml);
  }
}

export function launchContext(
  dir: string, shim: string, daemon: Daemon, bin: string, captures: Ctx["captures"],
  stateDir: string, daemonState: string, memoryMax: string | undefined,
): Ctx {
  // A SCRUBBED environment: this rehearsal runs on a machine with a real splice install, and an
  // ambient SPLICE_* would aim the shim at the operator's own daemon (or, through unitDefaults,
  // decide the unit arms). Only what the harness sets survives.
  const base: Record<string, string> = {};
  for (const [key, value] of Object.entries(Bun.env)) {
    if (typeof value !== "string") continue;
    if (SELECTORS.some((selector) => selector === key) || /^(SPLICE_|CLAUDEX_|CONTROL_|LAUNCHER_)/.test(key)) continue;
    base[key] = value;
  }
  base.HOME = join(dir, "home");
  base.PATH = `${bin}:${Bun.env.PATH ?? ""}`;
  base.SPLICE_HEAD = "test";
  base.LAUNCHER_DAEMON_STATE = daemonState;
  base.LAUNCHER_JAVA_CAPTURE = captures.java;
  base.LAUNCHER_JAVA_ARGV = captures.javaArgv;
  base.LAUNCHER_START_CAPTURE = captures.unit;
  base.LAUNCHER_RESTART_CAPTURE = captures.unitRestarts;
  base.LAUNCHER_UNIT_PRESENT = "1";
  base.LAUNCHER_UNIT_BOOTS = "1";
  base.LAUNCHER_UNIT_HOME = base.HOME;

  return {
    dir,
    shim,
    daemon,
    env: base,
    harness: {
      SPLICE_CONFIG: join(dir, "splice.toml"),
      SPLICE_SHARE_DIR: join(dir, "share"),
      CLAUDEX_STATE_DIR: stateDir,
    },
    captures,
    stateDir,
    daemonState,
    memoryMax,
    async launch(overrides, argv = [], command = shim) {
      const env: Record<string, string> = { ...base };
      for (const [key, value] of Object.entries(overrides)) {
        if (value === undefined) delete env[key];
        else env[key] = value;
      }
      const proc = Bun.spawn([command, ...argv], { cwd: dir, env, stdout: "pipe", stderr: "pipe" });
      const [stdout, stderr] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text()]);
      await proc.exited;
      return { code: exitStatusOf(proc), stderr, output: `${stdout}${stderr}` };
    },
    cold() {
      writeFileSync(daemonState, "down\n");
      rmSync(captures.java, { force: true });
      rmSync(captures.javaArgv, { force: true });
      rmSync(captures.unit, { force: true });
      daemon.forget();
    },
  };
}
