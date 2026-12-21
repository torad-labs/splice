// Exercise the shipped shell with real curl against two private loopback listeners. This rehearsal runs
// before release staging, without a jar. The JVM fixture supplies target data, never a second resolver or
// service policy. The packaged launch and private systemd suites cover the other side of that boundary.
import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { shimMarkers } from "./shim.ts";
import { makeSandbox, writeStub } from "./sandbox.ts";
import { exitStatusOf } from "../../../gate/src/lib/status.ts";
import { startDaemon } from "./launcher/daemon.ts";
import { type Arm, type Ctx, SELECTORS, read } from "./launcher/environment.ts";
import { startupArms } from "./launcher/startup.ts";
import { homeArms } from "./launcher/home.ts";
import { launchArms } from "./launcher/launch.ts";

export { SELECTORS } from "./launcher/environment.ts";
export { HEAP_CEILING_ARM } from "./launcher/startup.ts";

/** What one rehearsal runs: `arms` names the arms to run, in their order (all of them when unset), and `memoryMax` is
 *  the memory limit of Ctx.memoryMax. */
export interface RehearsalOptions {
  readonly arms?: readonly string[];
  readonly memoryMax?: string;
}

const ARMS: readonly Arm[] = [...startupArms, ...homeArms, ...launchArms];

/** Every arm's name, in order — the rehearsal's inventory, for a count that cannot drift from it. */
export const ARM_NAMES: readonly string[] = ARMS.map((arm) => arm.name);

/**
 * Run every arm, in order, against `shim`, or only the arms `options` names. Returns the first problem, or null — the
 * script exited at the first failing arm and a later arm's premise is the earlier one's outcome.
 */
export async function launcherRehearsal(shim: string, options: RehearsalOptions = {}): Promise<string | null> {
  const markers = shimMarkers(shim);
  if (markers instanceof Error) return markers.message;
  const arms = options.arms === undefined ? ARMS : ARMS.filter((arm) => options.arms?.includes(arm.name));
  const unknown = options.arms?.filter((name) => !ARM_NAMES.includes(name)) ?? [];
  if (unknown.length > 0) return `launcher test: no arm is named ${JSON.stringify(unknown)}`;

  const sandbox = makeSandbox("release-launcher-");
  const dir = sandbox.dir;
  const stateDir = join(dir, "state");
  mkdirSync(stateDir, { recursive: true });
  const daemonState = join(dir, "daemon-state");
  const captures = {
    javaArgv: join(dir, "java-argv"),
    mutation: join(dir, "forbidden-mutation"),
    pwned: join(dir, "pwned"),
  };
  const daemon = startDaemon(daemonState, markers.gateway, markers.shim, captures.pwned);
  try {
    writeFileSync(join(dir, "share", "splice.jar"), "");
    writeFileSync(join(stateDir, "mgmt-key"), "test-key\n");
    writeFileSync(join(dir, "splice.toml"), `[daemon]\ncontrol_port = ${daemon.toml} # custom\n`);
    writeFileSync(daemonState, "up\n");
    writeMocks(sandbox.bin);

    // The operator's shape: the sandbox HOME carries the same config, jar and mgmt-key at their
    // DEFAULT paths, so the arms with no selector resolve everything from $HOME (V4-189).
    mkdirSync(join(dir, "home", ".config", "splice"), { recursive: true });
    mkdirSync(join(dir, "home", ".local", "share", "splice"), { recursive: true });
    mkdirSync(join(dir, "home", ".splice", "state"), { recursive: true });
    writeFileSync(join(dir, "home", ".config", "splice", "splice.toml"), readFileSync(join(dir, "splice.toml")));
    writeFileSync(join(dir, "home", ".local", "share", "splice", "splice.jar"), "");
    writeFileSync(join(dir, "home", ".splice", "state", "mgmt-key"), "test-key\n");

    // An ambient selector must not aim any probe at a real install.
    const base: Record<string, string> = {};
    // A scoped heap rehearsal needs the user's session bus. No application credentials are inherited.
    if (options.memoryMax) {
      for (const key of ["XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"]) {
        const value = Bun.env[key];
        if (value) base[key] = value;
      }
    }
    base.HOME = join(dir, "home");
    base.PATH = `${sandbox.bin}:${Bun.env.PATH ?? ""}`;
    base.SPLICE_HEAD = "test";
    base.LAUNCHER_DAEMON_STATE = daemonState;
    base.LAUNCHER_PORT = String(daemon.toml);
    base.LAUNCHER_JAVA_ARGV = captures.javaArgv;
    base.LAUNCHER_MUTATION = captures.mutation;
    base.LAUNCHER_UNIT_PRESENT = "1";
    base.LAUNCHER_UNIT_HOME = base.HOME;

    const ctx: Ctx = {
      dir,
      shim,
      daemon,
      env: base,
      harness: {
        SPLICE_CONFIG: join(dir, "splice.toml"),
        SPLICE_SHARE_DIR: join(dir, "share"),
        CLAUDEX_STATE_DIR: stateDir,
        LAUNCHER_PORT: String(daemon.state),
        LAUNCHER_STATE: stateDir,
      },
      captures,
      stateDir,
      daemonState,
      memoryMax: options.memoryMax,
      async launch(overrides, argv = [], command = shim) {
        const env: Record<string, string> = { ...base };
        for (const [key, value] of Object.entries(overrides)) {
          if (value === undefined) delete env[key];
          else env[key] = value;
        }
        env.LAUNCHER_INTENT = JSON.stringify(
          Object.fromEntries([...SELECTORS, "SPLICE_SUPERVISOR_UNIT"].map((key) => [key, env[key] ?? ""])),
        );
        const proc = Bun.spawn([command, ...argv], { cwd: dir, env, stdout: "pipe", stderr: "pipe" });
        const [stdout, stderr] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text()]);
        await proc.exited;
        return { code: exitStatusOf(proc), stderr, output: `${stdout}${stderr}` };
      },
      cold() {
        writeFileSync(daemonState, "down\n");
        rmSync(captures.javaArgv, { force: true });
        daemon.forget();
      },
    };

    for (const arm of arms) {
      // A throw inside an arm (an unparseable recipe body, a capture that is not there) is that
      // arm's RED, not a stack trace out of the rehearsal: `release verify` reports a verdict.
      let problem: string | null;
      try {
        problem = await arm.run(ctx);
      } catch (failure) {
        problem = `threw: ${failure instanceof Error ? failure.message : String(failure)}`;
      }
      if (existsSync(captures.mutation)) return `launcher test: ${arm.name}: shell attempted ${read(captures.mutation)}`;
      if (daemon.lastShutdown) return `launcher test: ${arm.name}: shell sent a shutdown request`;
      if (problem) return `launcher test: ${arm.name}: ${problem}`;
    }
    return null;
  } finally {
    daemon.stop();
    rmSync(sandbox.dir, { recursive: true, force: true });
  }
}

/** The answers are fixtures, not a reimplementation of config, ownership, or service policy. */
function writeMocks(bin: string): void {
  writeStub(
    join(bin, "java"),
    String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const env = process.env;
const argv = process.argv.slice(2);
const jar = argv.indexOf("-jar");
if (jar < 0) process.exit(2);
const [verb, ...args] = argv.slice(jar + 2);
if (verb === "record-launch") process.exit(0);
appendFileSync(env.LAUNCHER_JAVA_ARGV, JSON.stringify(argv) + "\n");
if (verb === "daemon" && env.SPLICE_HEAD !== "splice") {
  appendFileSync(env.LAUNCHER_MUTATION, "raw daemon spawn\n");
  process.exit(1);
}
if (verb === "target" || verb === "ensure-launch") {
  const fail = (reason) => { console.error(reason); process.exit(1); };
  if (verb === "target" && args.join(" ") !== "--lines") fail("expected target --lines");
  if (verb === "ensure-launch") {
    if (args.length) fail("ensure-launch takes no head arguments");
    for (const [key, value] of Object.entries(JSON.parse(env.LAUNCHER_INTENT))) {
      if ((env[key] ?? "") !== value) fail("changed selector: " + key);
    }
    if (env.LAUNCHER_REFUSAL) fail(env.LAUNCHER_REFUSAL);
    if (env.LAUNCHER_FIRST_BOOT) writeFileSync(join(env.HOME, ".splice", "state", "mgmt-key"), "test-key\n", { flag: "wx" });
    const state = readFileSync(env.LAUNCHER_DAEMON_STATE, "utf8").trim();
    if (state === "down" || state === "old") writeFileSync(env.LAUNCHER_DAEMON_STATE, "new\n");
  }
  const owner = env.LAUNCHER_OWNER_CONFIG && env.HOME === env.LAUNCHER_UNIT_HOME;
  if (owner && env.SPLICE_CONFIG !== env.LAUNCHER_OWNER_CONFIG) fail("missing recorded owner config");
  console.log(owner ? env.LAUNCHER_OWNER_PORT : env.LAUNCHER_PORT);
  const manager = env.LAUNCHER_UNIT_CONFIG && env.SPLICE_CONFIG === env.LAUNCHER_UNIT_CONFIG;
  const state = env.LAUNCHER_STATE ?? (env.SPLICE_STATE_DIR || join(env.HOME, ".splice", "state"));
  console.log(manager ? env.LAUNCHER_SELECTED_STATE : state);
}
`,
  );
  // Read-only manager discovery for a wrapped HOME is distinct from starting its service.
  writeStub(
    join(bin, "systemctl"),
    String.raw`
import { appendFileSync } from "node:fs";
const env = process.env;
const [scope, verb] = process.argv.slice(2);
if (scope !== "--user" || !["cat", "show-environment"].includes(verb)) {
  appendFileSync(env.LAUNCHER_MUTATION, "systemctl " + process.argv.slice(2).join(" ") + "\n");
  process.exit(1);
}
if (env.XDG_RUNTIME_DIR?.endsWith("isolated-runtime") || env.DBUS_SESSION_BUS_ADDRESS?.includes("synthetic-dead-bus")) process.exit(1);
if (verb === "cat") process.exit(env.LAUNCHER_UNIT_PRESENT === "1" ? 0 : 1);
console.log("HOME=" + env.LAUNCHER_UNIT_HOME);
if (env.LAUNCHER_UNIT_STATE_DIR) console.log("SPLICE_STATE_DIR=" + env.LAUNCHER_UNIT_STATE_DIR);
if (env.LAUNCHER_UNIT_CONFIG) console.log("SPLICE_CONFIG=" + env.LAUNCHER_UNIT_CONFIG);
`,
  );
}
