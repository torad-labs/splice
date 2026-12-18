// A machine sends its Gradle runs to another through a runner it names in this checkout's git config:
// `git config splice.gradleRunnerLinux <command>` for Linux work and `splice.gradleRunnerMacos <command>` for macOS work.
// A runner is any command that runs its arguments on that platform from a snapshot of the worktree, serializes its
// remote runs, and exits with the command's status. With neither key set, Gradle runs here.
import { createWriteStream, existsSync, mkdirSync, mkdtempSync, renameSync, rmSync, statSync } from "node:fs";
import { machine, type } from "node:os";
import { dirname, isAbsolute, join } from "node:path";
import { pipeline } from "node:stream/promises";
import { portableConsoleRun } from "./console-assets.ts";
import { utf8Env } from "./locale.ts";
import { exitForSignal, exitStatusOf } from "./status.ts";

export const BUILD_HERE = "SPLICE_GRADLE_HERE";
const NOT_STARTED = 75;
const FORWARDED_SIGNALS = ["SIGINT", "SIGTERM", "SIGHUP"] as const;
const SHADOW_JAR = /^(:app:|:)?shadowJar$/;
const APP_JAR = "app/build/libs/app-all.jar";
const ALL_PLATFORMS = "-Psplice.allPlatforms";
const MADE_HERE = /(^|:)(jar|installDist|assemble|build|dist\w*|link\w*|publish\w*)$/;
const SYSTEM = `${type()} ${machine()}`;
const LINUX_RUNNER = "splice.gradleRunnerLinux";
const MACOS_RUNNER = "splice.gradleRunnerMacos";
const SYSTEM_RUNNER = type() === "Darwin" ? MACOS_RUNNER : LINUX_RUNNER;
const OTHER_RUNNER = SYSTEM_RUNNER === LINUX_RUNNER ? MACOS_RUNNER : LINUX_RUNNER;
const NO_RUNNER = `no runner for ${SYSTEM} (git config ${SYSTEM_RUNNER}, found on PATH)`;

export interface GradleRun {
  readonly buildRoot: string;
  readonly label: string;
  readonly args: readonly string[];
  readonly env: Readonly<Record<string, string | undefined>>;
}

type Location = Pick<GradleRun, "buildRoot" | "env">;
interface RunOutput {
  readonly cancel?: AbortSignal | undefined;
  readonly log?: (text: string) => void;
}

/** The command this checkout names under [key]; only the repository's own config counts, never a global one. */
function configured(buildRoot: string, env: GradleRun["env"], key: string): string | undefined {
  const read = Bun.spawnSync(["git", "config", "--local", "--get", key], {
    cwd: buildRoot,
    env: { PATH: env.PATH ?? "", HOME: env.HOME ?? "" },
    stdout: "pipe",
    stderr: "ignore",
  });
  const name = read.exitCode === 0 ? read.stdout.toString().trim() : "";
  return name === "" ? undefined : name;
}

/** Undefined means Gradle runs here. A runner that is named but not on PATH is missing, never a reason to run here. */
function runnersFor({ buildRoot, env }: Location) {
  if (env.CI || env[BUILD_HERE] || !existsSync(join(buildRoot, "tools", "gate", "index.ts"))) return undefined;
  const named = [configured(buildRoot, env, SYSTEM_RUNNER), configured(buildRoot, env, OTHER_RUNNER)];
  if (named.every((name) => name === undefined)) return undefined;
  const path = { PATH: env.PATH ?? "" };
  const [matching, other] = named.map((name) => (name === undefined ? null : Bun.which(name, path)));
  return { matching: matching ?? null, other: other ?? null };
}

export function keptOffThisMachine(run: Location): boolean {
  return runnersFor(run) !== undefined;
}

/** Only a known missing runner is unrun. A runner's nonzero status might be a failed check, not unavailability. */
export function noMachineFor(run: Location, args: readonly string[] = []): string | undefined {
  return !portableConsoleRun(args) && runnersFor(run)?.matching === null ? NO_RUNNER : undefined;
}

// Check the actual host before judging anything; a runner may send the run to another machine than it says. Keep jar bytes on
// stdout and build logs on stderr so the same locked checkout makes and returns the artifact. EOF on the
// runner's input cancels the slot without relying on SSH forwarding a signal.
const REMOTE_SLOT = `
system=$1 artifact=$2
shift 2
if [ -n "$system" ]; then
  actual=$(uname -sm) || exit
  if [ "$actual" != "$system" ]; then
    printf 'gradle-slot: expected %s, got %s; Gradle did not run.\\n' "$system" "$actual" >&2
    exit 75
  fi
fi
exec 3<&0
if [ -n "$artifact" ]; then
  "$@" >&2 &
else
  "$@" &
fi
slot=$!
( IFS= read -r _ || kill -TERM "$slot" 2>/dev/null ) <&3 &
watcher=$!
wait "$slot"
status=$?
kill "$watcher" 2>/dev/null
[ "$status" -eq 0 ] || exit "$status"
if [ -n "$artifact" ]; then
  exec cat "$artifact"
fi
`;

/** Undefined means this is a local run by policy, not that an attempted off-host run failed. */
export async function gradleElsewhere(run: GradleRun, output: RunOutput = {}): Promise<number | undefined> {
  const runners = runnersFor(run);
  if (runners === undefined) return undefined;
  const local = run.args.find((arg) => MADE_HERE.test(arg) || isAbsolute(arg.replace(/^--?[\w-]+=/, "")));
  if (local !== undefined) {
    console.error(`gradle-slot: ${run.label}: ${local} requires this machine; set ${BUILD_HERE}=1 explicitly to run it here.`);
    return NOT_STARTED;
  }

  const artifact = run.args.some((arg) => SHADOW_JAR.test(arg)) ? APP_JAR : undefined;
  const jarOnly = artifact !== undefined && run.args.every((arg) => arg.startsWith("-") || SHADOW_JAR.test(arg));
  const platforms = run.args.find((arg) => arg.startsWith(ALL_PLATFORMS));
  const portableJar = jarOnly && (platforms === undefined || platforms === `${ALL_PLATFORMS}=true`);
  const portable = portableJar || portableConsoleRun(run.args);
  // Prefer the native runner even for portable work: Linux builds must not crowd out Mac-only checks.
  const runner = runners.matching ?? (portable ? runners.other : null);
  if (runner === null) {
    console.error(`gradle-slot: ${run.label} did not run: ${NO_RUNNER}. Nothing ran here in its place.`);
    return NOT_STARTED;
  }
  if (output.cancel?.aborted) return exitForSignal("SIGTERM");
  const args = portableJar && platforms === undefined ? [...run.args, `${ALL_PLATFORMS}=true`] : run.args;
  console.error(`gradle-slot: ${run.label} goes through ${runner.split("/").at(-1)}${portable ? "" : ` (${SYSTEM})`}`);
  const remotePlatform = runner === runners.matching ? process.platform : process.platform === "darwin" ? "linux" : "darwin";
  const locale = utf8Env(remotePlatform);
  const argv = [
    runner, "sh", "-c", REMOTE_SLOT, "splice-gradle", portable ? "" : SYSTEM, artifact ?? "",
    "env", `LC_ALL=${locale.LC_ALL}`, `LANG=${locale.LANG}`, `${BUILD_HERE}=1`, "bun", "tools/gate", "slot", run.label, "--", ...args,
  ];
  return runRemote(run, argv, output, artifact === undefined ? undefined : join(run.buildRoot, artifact));
}

async function pump(stream: ReadableStream<Uint8Array> | undefined, log: RunOutput["log"]): Promise<void> {
  if (!stream || log === undefined) return;
  const decoder = new TextDecoder();
  for await (const chunk of stream) log(decoder.decode(chunk, { stream: true }));
  log(decoder.decode());
}

/** The runner process's environment without the caller's locale: ssh forwards LANG and LC_* to the remote host,
 *  and the remote command sets the locale of the platform it runs on itself. */
function remoteEnv(env: GradleRun["env"]): Record<string, string> {
  const kept: Record<string, string> = {};
  for (const [key, value] of Object.entries(env)) {
    if (typeof value === "string" && key !== "LANG" && !key.startsWith("LC_")) kept[key] = value;
  }
  return kept;
}

async function runRemote(run: GradleRun, argv: string[], output: RunOutput, target?: string): Promise<number> {
  if (target !== undefined) mkdirSync(dirname(target), { recursive: true });
  const temp = target === undefined ? undefined : mkdtempSync(join(dirname(target), ".splice-jar-"));
  const file = temp === undefined ? undefined : join(temp, "app-all.jar");
  try {
    const child = Bun.spawn(argv, {
      cwd: run.buildRoot,
      env: remoteEnv(run.env),
      stdin: "pipe",
      stdout: file !== undefined || output.log !== undefined ? "pipe" : "inherit",
      stderr: output.log !== undefined ? "pipe" : "inherit",
    });
    let interrupted: NodeJS.Signals | undefined;
    const stop = (signal: NodeJS.Signals): void => {
      if (interrupted !== undefined) return;
      interrupted = signal;
      child.stdin.end();
      child.kill(signal);
    };
    const abort = () => stop("SIGTERM");
    for (const signal of FORWARDED_SIGNALS) process.on(signal, stop);
    output.cancel?.addEventListener("abort", abort, { once: true });
    try {
      const artifact = file !== undefined && child.stdout
        ? pipeline(child.stdout, createWriteStream(file)).then(() => undefined, (error: unknown) => {
          child.kill("SIGTERM");
          return error;
        })
        : pump(child.stdout, output.log);
      const [, writeError] = await Promise.all([child.exited, artifact, pump(child.stderr, output.log)]);
      if (interrupted !== undefined) return exitForSignal(interrupted);
      if (writeError !== undefined) throw writeError;
      const status = exitStatusOf(child);
      if (status === 0 && file !== undefined && target !== undefined) {
        if (statSync(file).size === 0) throw new Error("runner returned an empty jar");
        renameSync(file, target);
      }
      return status;
    } finally {
      output.cancel?.removeEventListener("abort", abort);
      for (const signal of FORWARDED_SIGNALS) process.off(signal, stop);
    }
  } catch (error) {
    console.error(`gradle-slot: ${run.label} could not complete off-host: ${error instanceof Error ? error.message : error}. Nothing ran here in its place.`);
    return NOT_STARTED;
  } finally {
    if (temp !== undefined) rmSync(temp, { recursive: true, force: true });
  }
}
