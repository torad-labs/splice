// THE LAUNCH SHIM'S REHEARSAL — checks/release/launcher-test.sh, arm for arm, against a real
// loopback daemon, a mocked JVM and a mocked supervisor unit.
//
// The mock daemon's "current" version is DERIVED from the shim under test, never hardcoded — a
// snapshot literal goes stale on the first version bump and flips every "up" daemon to "stale",
// sending the launcher down the replace path against the mock (found by the v0.2.0 bump: the
// hardcoded 0.1.1 made this test fail on exactly the commit that mattered). src/lib/shim.ts is the
// one reader of the markers, so this file and `release accept` cannot disagree about them.
//
// The arms run IN ORDER in ONE sandbox, as the script's did — several depend on what the previous
// one left in the daemon-state file.

import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { shimMarkers } from "./shim.ts";
import { makeSandbox, writeStub } from "./sandbox.ts";
import { type Arm, launchContext } from "./launcher/environment.ts";
import { startDaemon } from "./launcher/daemon.ts";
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
    java: join(dir, "java-spawns"),
    javaArgv: join(dir, "java-argv"),
    unit: join(dir, "unit-starts"),
    unitRestarts: join(dir, "unit-restarts"),
    pwned: join(dir, "pwned"),
    // the shim's LOGS_DIR is <state dir>/../logs
    bootLog: join(dir, "logs", "daemon-boot.log"),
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
    const ctx = launchContext(dir, shim, daemon, sandbox.bin, captures, stateDir, daemonState, options.memoryMax);

    for (const arm of arms) {
      // A throw inside an arm (an unparseable recipe body, a capture that is not there) is that
      // arm's RED, not a stack trace out of the rehearsal: `release verify` reports a verdict.
      let problem: string | null;
      try {
        problem = await arm.run(ctx);
      } catch (failure) {
        problem = `threw: ${failure instanceof Error ? failure.message : String(failure)}`;
      }
      if (problem) return `launcher test: ${arm.name}: ${problem}`;
    }
    return null;
  } finally {
    daemon.stop();
    rmSync(sandbox.dir, { recursive: true, force: true });
  }
}

/** The two processes the shim genuinely spawns: the JVM and the supervisor. */
function writeMocks(bin: string): void {
  writeStub(
    join(bin, "java"),
    'import { appendFileSync, writeFileSync } from "node:fs";\n' +
      // The short ownership writer is not a daemon boot or an administrative CLI invocation.
      'if (process.argv.includes("record-launch")) process.exit(0);\n' +
      // fail-closed boot: the new jar's findings pass, asked before the stale daemon is stopped.
      'if (process.argv.includes("check-config")) {\n' +
      '  if (process.env.LAUNCHER_CONFIG_REFUSES === "1") { process.stdout.write("splice: splice.toml has 1 finding: heads.one.provider (line 9)\\n"); process.exit(3); }\n' +
      // A jar that cannot give a verdict (an older build's unknown verb exits 2, as does a crash).
      '  if (process.env.LAUNCHER_CONFIG_UNCHECKABLE === "1") { process.stderr.write("usage: splice <command>\\n"); process.exit(2); }\n' +
      "  process.exit(0);\n" +
      "}\n" +
      'if (process.env.LAUNCHER_JAVA_BOOT_FAILS === "1") {\n' +
      // JW-01: a boot-dead daemon — the stack trace goes to stderr, which the shim must be
      // redirecting into daemon-boot.log (pre-fix it went to /dev/null).
      '  process.stderr.write("Exception in thread main: kaboom-at-boot\\n");\n' +
      "  process.exit(1);\n" +
      "}\n" +
      'if (process.env.LAUNCHER_JAVA_ARGV) appendFileSync(process.env.LAUNCHER_JAVA_ARGV, JSON.stringify(process.argv.slice(2)) + "\\n");\n' +
      'if (process.env.LAUNCHER_JAVA_CAPTURE) appendFileSync(process.env.LAUNCHER_JAVA_CAPTURE, "spawned\\n");\n' +
      // The captures are written before the daemon answers, as a real JVM's argv is fixed before it can: the shim
      // returns at its first good health read, and on Oct 25, under a load of 150, it returned before the mock
      // that had already answered wrote its argv, so an arm read "java never ran the daemon".
      'writeFileSync(process.env.LAUNCHER_DAEMON_STATE, "new\\n");\n',
  );
  // V4-189: the supervisor unit, mocked. `cat <unit>` answers "the unit exists" only when
  // LAUNCHER_UNIT_PRESENT=1; `start <unit>` records the unit name and, when LAUNCHER_UNIT_BOOTS=1,
  // brings the mock daemon up the way the real unit would.
  writeStub(
    join(bin, "systemctl"),
    'import { appendFileSync, writeFileSync } from "node:fs";\n' +
      "const argv = process.argv.slice(2);\n" +
      'if (argv[0] !== "--user") { process.stderr.write(`unexpected systemctl args: ${argv.join(" ")}\\n`); process.exit(2); }\n' +
      'if (process.env.XDG_RUNTIME_DIR?.endsWith("isolated-runtime") || process.env.DBUS_SESSION_BUS_ADDRESS?.includes("synthetic-dead-bus")) process.exit(1);\n' +
      'if (argv[1] === "cat") process.exit(process.env.LAUNCHER_UNIT_PRESENT === "1" ? 0 : 1);\n' +
      'if (argv[1] === "show-environment") {\n' +
      '  process.stdout.write(`HOME=${process.env.LAUNCHER_UNIT_HOME}\\n`);\n' +
      '  if (process.env.LAUNCHER_UNIT_STATE_DIR) process.stdout.write(`SPLICE_STATE_DIR=${process.env.LAUNCHER_UNIT_STATE_DIR}\\n`);\n' +
      '  process.exit(0);\n' +
      '}\n' +
      // `restart <unit>` is recorded apart from a start, and brings the next daemon up as a start does
      'if (argv[1] === "restart") {\n' +
      '  appendFileSync(process.env.LAUNCHER_RESTART_CAPTURE, `${argv[2] ?? ""}\\n`);\n' +
      '  if (process.env.LAUNCHER_UNIT_BOOTS === "1") { writeFileSync(process.env.LAUNCHER_DAEMON_STATE, "new\\n"); process.exit(0); }\n' +
      "  process.exit(1);\n" +
      "}\n" +
      'if (argv[1] === "start") {\n' +
      '  appendFileSync(process.env.LAUNCHER_START_CAPTURE, `${argv[2] ?? ""}\\n`);\n' +
      '  if (process.env.LAUNCHER_UNIT_BOOTS === "1") { writeFileSync(process.env.LAUNCHER_DAEMON_STATE, "new\\n"); process.exit(0); }\n' +
      "  process.exit(1);\n" +
      "}\n" +
      'process.stderr.write(`unexpected systemctl verb: ${argv.join(" ")}\\n`);\n' +
      "process.exit(2);\n",
  );
}
