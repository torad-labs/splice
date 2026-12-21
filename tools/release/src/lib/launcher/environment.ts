import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { type Daemon } from "./daemon.ts";

/** Passed through unchanged. Only lifecycle knows when a state selector repeats the unit's own root. */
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
  readonly captures: { javaArgv: string; mutation: string; pwned: string };
  readonly stateDir: string;
  readonly daemonState: string;
  /** a memory limit, like systemd's MemoryMax=8G, that the arms sizing by memory run the shim and its JVM under, the
   *  way a container or a unit with MemoryMax holds them; unset, they run under the machine's own memory */
  readonly memoryMax?: string;
  launch(env: Record<string, string | undefined>, argv?: readonly string[], command?: string): Promise<Run>;
  cold(): void;
}

export interface Run {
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

export function javaRuns(ctx: Ctx): string[][] {
  return read(ctx.captures.javaArgv).split("\n").filter(Boolean).map((line) => JSON.parse(line) as string[]);
}

export function delegated(ctx: Ctx, run: Run, port: number): string | null {
  if (run.code !== 0) return `the delegated launch failed: ${run.output}`;
  if (!javaRuns(ctx).some((args) => args.includes("ensure-launch"))) return "the launcher did not delegate to ensure-launch";
  const launch = ctx.daemon.lastLaunch;
  if (launch?.url !== `http://127.0.0.1:${port}/launch/test` || launch.authorization !== "Bearer test-key") {
    return `expected an authenticated launch at the returned port ${port}, got ${launch?.url ?? "<no request>"}`;
  }
  return null;
}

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
