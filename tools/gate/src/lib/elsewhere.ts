// A machine sends its Gradle runs to another through a runner it names in this checkout's git config:
// `git config splice.gradleRunnerLinux <command>` for Linux work, `splice.gradleRunnerMacos <command>` for macOS
// work, and optionally `splice.gradleRunnerPortable <command>` for platform-agnostic work (any command
// prefix that runs its arguments on another machine).
// A runner is any command (single binary or binary with arguments) that runs its trailing arguments on that platform
// from a snapshot of the worktree and exits with the command's status. With none set, Gradle runs here.
// Pre-push sends its CPU-heavy legs that need nothing of this machine through the same runner (legsElsewhere), and the
// commands that take minutes of processor time (the whole tree's `rules` and `tests`, the release rehearsal of `run`) go through it whoever starts them
// (commandElsewhere). The checks of seconds (`typecheck`, `dead-ends`, `no-python`, a checkout's changed files, the push's lint) stay here, in the
// checks group the checkout names (checksGroup), and so does everything told to run here. Both settings are opt-in and live
// only in untracked config: with none set, everything runs here, as it always did.
//
// A RUNNER'S EXIT 0 IS NOT A PASS. The remote shell ends its output with a line that carries the command's status
// (RAN_MARK), and only that line says the command ran. Without it a runner that queues the job and returns at once read as a
// green Gradle run: `rig run` does that inside an agent's seat unless it is told `--foreground` (Dec 29, 2026).
import { existsSync, mkdirSync, mkdtempSync, renameSync, rmSync, statSync } from "node:fs";
import { open } from "node:fs/promises";
import { machine, type } from "node:os";
import { dirname, isAbsolute, join } from "node:path";
import { recordHandledError } from "./handled-error.ts";
import { utf8Env } from "./locale.ts";
import { isGitCheckout } from "./repo.ts";
import { exitForSignal, exitStatusOf } from "./status.ts";

export const BUILD_HERE = "SPLICE_GRADLE_HERE";
const NOT_STARTED = 75;
const FORWARDED_SIGNALS = ["SIGINT", "SIGTERM", "SIGHUP"] as const;
const SHADOW_JAR = /^(:app:|:)?shadowJar$/;
const APP_JAR = "app/build/libs/app-all.jar";
const ALL_PLATFORMS = "-Psplice.allPlatforms";
// Only named JVM checks and the console's browser suite have the same meaning on either host.
const JVM_CHECK = /^(?::?[\w-]+:|:)?(?:check|test|compile(?:Test|TestFixtures)?Kotlin|ktlintCheck|detekt|lawSuites|consoleTests)$/;
const MADE_HERE = /(^|:)(jar|installDist|assemble|build|dist\w*|link\w*|publish\w*)$/;
const SYSTEM = `${type()} ${type() === "Linux" && machine() === "aarch64" ? "arm64" : machine()}`;
const LINUX_RUNNER = "splice.gradleRunnerLinux";
const MACOS_RUNNER = "splice.gradleRunnerMacos";
const PORTABLE_RUNNER = "splice.gradleRunnerPortable";
/** For a short job (the legs a push sends, `rules`): a queue can start it beside the builds it would otherwise wait behind. */
const SHORT_RUNNER = "splice.gradleRunnerShort";
/** A command prefix that keeps a check of seconds on this machine inside the limit its owner set, such as a group of
 *  processes that shares a few cores. */
const CHECKS_GROUP = "splice.checksGroup";
/** Set on a command that already runs where it was sent, so it is not sent again. */
const PLACED = "SPLICE_PLACED";
/** What a command sent to another machine is told: build where you are, and send nothing on. */
const THERE = [`${BUILD_HERE}=1`, `${PLACED}=1`];
const SYSTEM_RUNNER = type() === "Darwin" ? MACOS_RUNNER : LINUX_RUNNER;
const OTHER_RUNNER = SYSTEM_RUNNER === LINUX_RUNNER ? MACOS_RUNNER : LINUX_RUNNER;
const NO_RUNNER = `no runner for ${SYSTEM} (git config ${SYSTEM_RUNNER}, found on PATH)`;
const DARWIN_LOCALE = utf8Env("darwin").LC_ALL;
const LINUX_LOCALE = utf8Env("linux").LC_ALL;
const BASE64_CHUNK = /^[A-Za-z0-9+/]*={0,2}$/;

export interface GradleRun {
  readonly buildRoot: string;
  readonly label: string;
  readonly args: readonly string[];
  readonly env: Readonly<Record<string, string | undefined>>;
}

type Location = Pick<GradleRun, "buildRoot" | "env">;
type Sink = (text: string) => void | Promise<unknown>;
interface RunOutput {
  readonly cancel?: AbortSignal | undefined;
  readonly log?: Sink;
  /** Takes the runner's stdout apart from its stderr, for a caller that reads a result from stdout alone. */
  readonly stdout?: Sink;
}
/** What a runner came to. [ran] is false when nothing proves the command ran there: [status] is then the runner's own. */
interface RemoteRun {
  readonly status: number;
  readonly ran: boolean;
}
interface ResolvedRunner {
  readonly bin: string;
  readonly prefix: readonly string[];
  readonly display: string;
}

/** Split a configured runner command into argv tokens (whitespace-separated, with simple single/double quotes). */
export function parseRunnerCommand(raw: string): string[] {
  const tokens: string[] = [];
  let current = "";
  let quote: "'" | '"' | null = null;
  let hasToken = false;
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i]!;
    if (quote !== null) {
      if (ch === quote) quote = null;
      else if (quote === '"' && ch === "\\" && i + 1 < raw.length) current += raw[++i]!;
      else current += ch;
    } else if (ch === "'" || ch === '"') {
      quote = ch;
      hasToken = true;
    } else if (/\s/.test(ch)) {
      if (hasToken) {
        tokens.push(current);
        current = "";
        hasToken = false;
      }
    } else if (ch === "\\" && i + 1 < raw.length) {
      current += raw[++i]!;
      hasToken = true;
    } else {
      current += ch;
      hasToken = true;
    }
  }
  if (quote !== null) return [];
  if (hasToken) tokens.push(current);
  return tokens;
}

/** The command this checkout names under [key]; only the repository's own config counts, never a global one. Git answers 1 for a
 *  key that is not there. Any other failure says nothing about the key, so it is never read as "no runner is named". A copy of the
 *  tree without git has no config, and so names nothing. */
function configured(buildRoot: string, env: GradleRun["env"], key: string): string | undefined {
  if (!isGitCheckout(buildRoot)) return undefined;
  const read = Bun.spawnSync(["git", "config", "--local", "--get", key], {
    cwd: buildRoot,
    env: { PATH: env.PATH ?? "", HOME: env.HOME ?? "" },
    stdout: "pipe",
    stderr: "pipe",
  });
  if (read.exitCode !== 0 && read.exitCode !== 1) {
    throw new Error(`gate: git config could not read ${key} in ${buildRoot} (exit ${read.exitCode}): ${read.stderr.toString().trim()}`);
  }
  const name = read.stdout.toString().trim();
  return name === "" ? undefined : name;
}

function resolveRunner(raw: string | undefined, path: { PATH: string }): ResolvedRunner | null {
  if (raw === undefined) return null;
  const tokens = parseRunnerCommand(raw);
  const head = tokens[0];
  if (head === undefined || head === "") return null;
  const bin = Bun.which(head, path);
  if (bin === null) return null;
  const prefix = tokens.slice(1);
  const shownArgs = prefix.at(-1) === "--" ? prefix.slice(0, -1) : prefix;
  const name = bin.split("/").at(-1) ?? head;
  const display = shownArgs.length === 0 ? name : `${name} ${shownArgs.join(" ")}`;
  return { bin, prefix, display };
}

/** Undefined means Gradle runs here, as in a source archive, which has no git config to name a runner in. A runner that is named but not on PATH is missing, never a reason to run here. */
function runnersFor({ buildRoot, env }: Location) {
  if (env.CI || env[BUILD_HERE] || !existsSync(join(buildRoot, "tools", "gate", "index.ts")) || !existsSync(join(buildRoot, ".git"))) return undefined;
  const namedMatching = configured(buildRoot, env, SYSTEM_RUNNER);
  const namedOther = configured(buildRoot, env, OTHER_RUNNER);
  const namedPortable = configured(buildRoot, env, PORTABLE_RUNNER);
  if (namedMatching === undefined && namedOther === undefined && namedPortable === undefined) return undefined;
  const path = { PATH: env.PATH ?? "" };
  return {
    matching: resolveRunner(namedMatching, path),
    other: resolveRunner(namedOther, path),
    portable: resolveRunner(namedPortable, path),
    short: resolveRunner(configured(buildRoot, env, SHORT_RUNNER), path),
  };
}

export function keptOffThisMachine(run: Location): boolean {
  return runnersFor(run) !== undefined;
}

/** Whether this checkout names a runner at all, even for a run told to stay here. */
export function namesRunner(run: Location): boolean {
  return keptOffThisMachine({ ...run, env: { ...run.env, [BUILD_HERE]: undefined } });
}

/** What to put in front of a command to run it in this checkout's checks group: nothing when none is named or it is there. */
export function checksGroup({ buildRoot, env }: Location): string[] {
  const named = env.CI || env[PLACED] ? undefined : configured(buildRoot, env, CHECKS_GROUP);
  return named === undefined ? [] : [...parseRunnerCommand(named), "env", `${PLACED}=1`];
}

/** Runs [command] in this checkout's checks group with this process's own streams. Undefined means no group is named, or this
 *  process is in it, so the caller does the work itself. */
export async function inChecksGroup(run: Location, command: readonly string[]): Promise<number | undefined> {
  const group = checksGroup(run);
  if (group.length === 0) return undefined;
  const child = Bun.spawn([...group, ...command], { stdio: ["inherit", "inherit", "inherit"] });
  for (const signal of FORWARDED_SIGNALS) process.on(signal, () => child.kill(signal));
  await child.exited;
  return exitStatusOf(child);
}

/** Pure JVM and browser Gradle runs are portable across platforms; native modules, packaged host/OS E2E legs,
 *  and explicit single-platform jars require the matching host OS/arch. An empty arg list is treated as non-portable. */
export function portableGradleRun(args: readonly string[]): boolean {
  let sawTask = false;
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]!;
    if (arg === "--tests") {
      if (!args[++i] || args[i]!.startsWith("-")) return false;
      continue;
    }
    if (arg === ALL_PLATFORMS || arg.startsWith(`${ALL_PLATFORMS}=`)) {
      if (arg !== `${ALL_PLATFORMS}=true`) return false;
      continue;
    }
    if (arg.startsWith("-")) continue;
    if (/^:?integrations-mcp-hub(:|$)/.test(arg) || (!JVM_CHECK.test(arg) && !SHADOW_JAR.test(arg))) return false;
    sawTask = true;
  }
  return sawTask;
}

/** Only a known missing runner is unrun. A runner's nonzero status might be a failed check, not unavailability. */
export function noMachineFor(run: Location, args: readonly string[] = []): string | undefined {
  const runners = runnersFor(run);
  if (runners === undefined) return undefined;
  if (portableGradleRun(args)) {
    return runners.portable === null && runners.matching === null && runners.other === null ? NO_RUNNER : undefined;
  }
  return runners.matching === null ? NO_RUNNER : undefined;
}

/** Starts the line REMOTE_SLOT ends the command's stdout with: its status. */
const RAN_MARK = "\nsplice-ran: ";

// Check the actual host before judging anything; a runner may send the run to another machine than it says. Derive
// the remote UTF-8 locale from the host's own uname so portable runners work across Linux and macOS. Base64-encode
// artifact bytes on stdout (with build logs on stderr) so both raw-byte SSH transports and UTF-8 daemon transports
// that re-encode as UTF-8 return jars bit-for-bit. Probe stdin with a one-line handshake: stdin-forwarding runners (SSH) arm
// EOF cancellation without relying on remote signal forwarding, while non-stdin runners (daemon-backed ones) rely
// on SIGTERM forwarding without falsely killing the slot on an immediate /dev/null EOF.
const REMOTE_SLOT = `
system=$1 artifact=$2
shift 2
if [ -n "$system" ]; then
  actual=$(uname -sm) || exit
  # Bun reports Linux arm64 for the architecture uname calls aarch64.
  case "$actual" in "Linux aarch64") actual="Linux arm64" ;; esac
  if [ "$actual" != "$system" ]; then
    printf 'gradle-slot: expected %s, got %s; Gradle did not run.\\n' "$system" "$actual" >&2
    exit 75
  fi
fi
case "$(uname -s 2>/dev/null || true)" in
  Darwin) locale=${DARWIN_LOCALE} ;;
  *) locale=${LINUX_LOCALE} ;;
esac
export LC_ALL="$locale" LANG="$locale"
exec 3<&0
watch_eof=0
if IFS= read -r _ <&3; then
  watch_eof=1
fi
if [ -n "$artifact" ]; then
  "$@" </dev/null >&2 &
else
  "$@" </dev/null &
fi
slot=$!
trap 'kill -TERM "$slot" 2>/dev/null' TERM INT HUP
watcher=
if [ "$watch_eof" -eq 1 ]; then
  ( IFS= read -r _ || kill -TERM "$slot" 2>/dev/null ) <&3 &
  watcher=$!
fi
wait "$slot"
status=$?
if [ "$status" -gt 128 ] && kill -0 "$slot" 2>/dev/null; then
  wait "$slot"
  status=$?
fi
exec 3<&-
[ -n "$watcher" ] && kill "$watcher" 2>/dev/null
if [ -z "$artifact" ]; then
  printf '\\nsplice-ran: %s\\n' "$status"
fi
[ "$status" -eq 0 ] || exit "$status"
if [ -n "$artifact" ]; then
  [ -r "$artifact" ] || { printf 'gradle-slot: missing artifact %s\\n' "$artifact" >&2; exit 1; }
  exec base64 < "$artifact"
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
  const platforms = run.args.find((arg) => arg.startsWith(ALL_PLATFORMS));
  const portable = portableGradleRun(run.args);
  const portableJar = artifact !== undefined && portable;
  // Use an explicit portable runner when configured; otherwise prefer the native runner so Linux builds don't crowd
  // out Mac-only checks.
  const runner = portable ? (runners.portable ?? runners.matching ?? runners.other) : runners.matching;
  if (runner === null) {
    console.error(`gradle-slot: ${run.label} did not run: ${NO_RUNNER}. Nothing ran here in its place. To run it on this machine, set ${BUILD_HERE}=1.`);
    return NOT_STARTED;
  }
  if (output.cancel?.aborted) return exitForSignal("SIGTERM");
  const args = portableJar && platforms === undefined ? [...run.args, `${ALL_PLATFORMS}=true`] : run.args;
  console.error(`gradle-slot: ${run.label} goes through ${runner.display}${portable ? "" : ` (${SYSTEM})`}`);
  const argv = [
    runner.bin, ...runner.prefix, "sh", "-c", REMOTE_SLOT, "splice-gradle", portable ? "" : SYSTEM, artifact ?? "",
    "env", ...THERE, "bun", "tools/gate", "slot", run.label, "--", ...args,
  ];
  const { status, ran } = await runRemote(run, argv, output, artifact === undefined ? undefined : join(run.buildRoot, artifact));
  if (ran || status !== 0) return status;
  console.error(`gradle-slot: ${run.label} has no verdict: ${runner.display} exited 0 before Gradle reported a result. To run it on this machine, set ${BUILD_HERE}=1.`);
  return NOT_STARTED;
}

export interface CommandElsewhere {
  /** What a person types to run it, for the message that says how to run it on this machine. */
  readonly typed: string;
  /** The command needs this machine's system: it runs or packs native binaries. */
  readonly native?: boolean;
}

/** Installs the tree's pinned dependencies when the runner's snapshot carries none, then becomes the command. */
const WITH_DEPENDENCIES = '[ -d node_modules ] || bun install --frozen-lockfile --ignore-scripts >&2 || exit; exec "$@"';

/** Runs one of the gate's own commands through the runner this checkout names: its output and its exit status come back as if
 *  it had run here. Undefined means no runner is named, or this run was told to stay, so the caller runs it. */
export async function commandElsewhere(run: Location, command: readonly string[], { typed, native }: CommandElsewhere): Promise<number | undefined> {
  const runners = runnersFor(run);
  if (runners === undefined) return undefined;
  const runner = native ? runners.matching : (runners.short ?? runners.portable ?? runners.matching ?? runners.other);
  const here = `To run it on this machine: ${BUILD_HERE}=1 ${typed}`;
  if (runner === null) {
    console.error(`gate: ${typed} did not run: ${native ? NO_RUNNER : NO_LEGS_RUNNER}. ${here}`);
    return NOT_STARTED;
  }
  console.error(`gate: ${typed} runs through ${runner.display}`);
  const argv = [
    runner.bin, ...runner.prefix, "sh", "-c", REMOTE_SLOT, "splice-gate", native ? SYSTEM : "", "",
    "env", ...THERE, "sh", "-c", WITH_DEPENDENCIES, "splice-gate", ...command,
  ];
  const { status, ran } = await runRemote({ ...run, label: typed, args: [] }, argv, {});
  if (!ran) {
    console.error(`gate: ${typed} has no verdict: ${runner.display} exited ${status} before it reported a result. ${here}`);
    return status === 0 ? NOT_STARTED : status;
  }
  return status;
}

/** One ladder leg's result as the machine that ran it reports it. */
export interface LegResult {
  readonly status: number;
  readonly output: string;
  readonly seconds: number;
}

/** Where a batch of ladder legs ran. `here`: no runner is named, so they run on this machine by policy. `broken`: a runner
 *  is named and the legs have no verdict, because it is not installed, ended before they reported, or returned a result
 *  that cannot be read. `ran`: each leg's own result, in the order asked. */
export type LegsElsewhere =
  | { readonly kind: "here" }
  | { readonly kind: "broken"; readonly why: string; readonly output: string }
  | { readonly kind: "ran"; readonly through: string; readonly results: readonly LegResult[] };

const LEGS_MARK = "splice-legs: ";
/** The remote shell's $0. It prefixes the shell's own errors, so it must never read as [LEGS_MARK]. */
const LEGS_SHELL = "legs-slot";
const NO_LEGS_RUNNER = `the runner this checkout names is not on PATH (git config ${PORTABLE_RUNNER}, else ${SYSTEM_RUNNER} or ${OTHER_RUNNER})`;
const LEG_OUTPUT_LINES = 200;
/** What runs on the other machine: every leg at once, as runDirectLegs runs them here, and one line on stdout carrying each
 *  leg's status, output tail and seconds. The line is the only proof the legs ran: a runner that ends without it (no worker,
 *  a lost connection, a snapshot that failed) has judged nothing. Self-contained, so it does not depend on the gate version
 *  the pushed tree carries. A runner's snapshot carries no node_modules, so the tree's pinned dependencies (the ast-grep the
 *  walls are written for) are installed from its lockfile first; an install that fails has judged nothing either. */
const REMOTE_LEGS = `
const commands = JSON.parse(process.argv.at(-1));
if (!require("node:fs").existsSync("node_modules")) {
  const install = Bun.spawnSync(["bun", "install", "--frozen-lockfile", "--ignore-scripts"], { stdin: "ignore", stdout: "pipe", stderr: "pipe" });
  if (install.exitCode !== 0) {
    process.stderr.write(install.stdout.toString() + install.stderr.toString() + "\\nbun install failed (exit " + install.exitCode + ")\\n");
    process.exit(1);
  }
}
const tail = (text) => text.split("\\n").slice(-${LEG_OUTPUT_LINES}).join("\\n");
const results = await Promise.all(commands.map(async (argv) => {
  const started = performance.now();
  try {
    const proc = Bun.spawn(argv, { stdin: "ignore", stdout: "pipe", stderr: "pipe" });
    const [out, err, status] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text(), proc.exited]);
    return { status, output: tail(out + err), seconds: (performance.now() - started) / 1000 };
  } catch (error) {
    return { status: 127, output: String(error && error.message || error), seconds: (performance.now() - started) / 1000 };
  }
}));
process.stdout.write("\\n${LEGS_MARK}" + Buffer.from(JSON.stringify(results)).toString("base64") + "\\n");
`;

/** Runs ladder legs (each an argv, from the tree's root) through the portable runner this checkout names, in ONE job, so a
 *  push sends one snapshot however many legs it has. Undefined runners mean the legs run here (`here`). */
export async function legsElsewhere(run: Location, commands: readonly (readonly string[])[], native = false, cancel?: AbortSignal): Promise<LegsElsewhere> {
  const runners = runnersFor(run);
  if (runners === undefined) return { kind: "here" };
  const runner = native ? runners.matching : (runners.short ?? runners.portable ?? runners.matching ?? runners.other);
  // A named runner that is not installed judges nothing. These legs block a push when they run here, so a push that
  // could not send them fails and names the runner; it is never let through as sent.
  if (runner === null) return { kind: "broken", why: native ? NO_RUNNER : NO_LEGS_RUNNER, output: "" };
  // The result is read from stdout alone: a runner's own notices on stderr can land inside a long line when the two
  // streams share a buffer, and the leg's real verdict would then read as a runner failure.
  let stdout = "";
  let stderr = "";
  const label = "legs";
  const argv = [runner.bin, ...runner.prefix, "sh", "-c", REMOTE_SLOT, LEGS_SHELL, native ? SYSTEM : "", "", "env", ...THERE, "bun", "-e", REMOTE_LEGS, JSON.stringify(commands)];
  const { status } = await runRemote(
    { buildRoot: run.buildRoot, env: run.env, label, args: [] },
    argv,
    { cancel, stdout: (text) => void (stdout += text), log: (text) => void (stderr += text) },
  );
  const line = stdout.split("\n").findLast((text) => text.startsWith(LEGS_MARK));
  const rest = [stdout.split("\n").filter((text) => !text.startsWith(LEGS_MARK)).join("\n").trim(), stderr.trim()].filter((text) => text !== "").join("\n");
  if (line === undefined) return { kind: "broken", why: `${runner.display} exited ${status} before the legs reported a result`, output: rest };
  // A complete result line is the legs' verdict even when the runner then exits nonzero: the line is written last.
  const results = legResults(line.slice(LEGS_MARK.length).trim(), commands.length);
  if (results !== undefined) return { kind: "ran", through: runner.display, results };
  return { kind: "broken", why: `${runner.display} returned a legs result that cannot be read (exit ${status})`, output: rest };
}

/** The legs' results from the result line's payload, or undefined when it is not exactly [count] well-formed results:
 *  a short, truncated or malformed payload has judged nothing, and a missing leg is never a pass. */
function legResults(payload: string, count: number): LegResult[] | undefined {
  try {
    const parsed: unknown = JSON.parse(Buffer.from(payload, "base64").toString("utf8"));
    if (!Array.isArray(parsed) || parsed.length !== count) return undefined;
    const results: LegResult[] = [];
    for (const entry of parsed as unknown[]) {
      if (typeof entry !== "object" || entry === null) return undefined;
      const { status, output, seconds } = entry as Record<string, unknown>;
      if (!Number.isInteger(status) || typeof output !== "string" || typeof seconds !== "number" || !Number.isFinite(seconds)) return undefined;
      results.push({ status: status as number, output, seconds });
    }
    return results;
  } catch (error) {
    recordHandledError("elsewhere.legsResult", error);
    return undefined;
  }
}

async function pump(stream: ReadableStream<Uint8Array> | undefined, log: Sink | undefined): Promise<void> {
  if (!stream || log === undefined) return;
  const decoder = new TextDecoder();
  for await (const chunk of stream) await log(decoder.decode(chunk, { stream: true }));
  await log(decoder.decode());
}

/** Passes the command's stdout to [sink] as it arrives, without the line REMOTE_SLOT ends it with. */
class RanReader {
  #held = "";
  #proof: string | undefined;

  constructor(private readonly sink: Sink) {}

  async take(text: string): Promise<void> {
    if (this.#proof !== undefined) {
      this.#proof += text;
      return;
    }
    const seen = this.#held + text;
    const at = seen.indexOf(RAN_MARK);
    if (at >= 0) {
      this.#proof = seen.slice(at + RAN_MARK.length);
      this.#held = "";
      await this.sink(seen.slice(0, at));
      return;
    }
    // The end of what has arrived may be the start of the mark: keep it until the next chunk settles it.
    let kept = Math.min(seen.length, RAN_MARK.length - 1);
    while (!RAN_MARK.startsWith(seen.slice(seen.length - kept))) kept--;
    this.#held = seen.slice(seen.length - kept);
    await this.sink(seen.slice(0, seen.length - kept));
  }

  /** The command's own status, or undefined when the mark never came. */
  async end(): Promise<number | undefined> {
    await this.sink(this.#held);
    const status = /^(\d+)\n/.exec(this.#proof ?? "")?.[1];
    return status === undefined ? undefined : Number(status);
  }
}

/** Decode base64-encoded artifact bytes streamed on stdout into [file] in constant memory. */
async function writeBase64Artifact(stream: ReadableStream<Uint8Array>, file: string): Promise<void> {
  const out = await open(file, "w");
  const decoder = new TextDecoder();
  let carry = "";
  let sawPadding = false;
  try {
    for await (const raw of stream) {
      const clean = (carry + decoder.decode(raw, { stream: true })).replace(/\s+/g, "");
      const usable = clean.length - (clean.length % 4);
      carry = clean.slice(usable);
      if (usable === 0) continue;
      const slice = clean.slice(0, usable);
      if (sawPadding || !BASE64_CHUNK.test(slice)) {
        throw new Error("runner returned invalid base64 artifact data");
      }
      if (slice.includes("=")) sawPadding = true;
      await out.writeFile(Buffer.from(slice, "base64"));
    }
    // Every whole group of four was written above, so what is left is a group cut short.
    if (carry + decoder.decode() !== "") throw new Error("runner returned truncated base64 artifact data");
  } finally {
    await out.close();
  }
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

async function runRemote(run: GradleRun, argv: string[], output: RunOutput, target?: string): Promise<RemoteRun> {
  if (target !== undefined) mkdirSync(dirname(target), { recursive: true });
  const temp = target === undefined ? undefined : mkdtempSync(join(dirname(target), ".splice-jar-"));
  const file = temp === undefined ? undefined : join(temp, "app-all.jar");
  try {
    const child = Bun.spawn(argv, {
      cwd: run.buildRoot,
      env: remoteEnv(run.env),
      stdin: "pipe",
      stdout: "pipe",
      stderr: output.log !== undefined ? "pipe" : "inherit",
    });
    const endStdin = (): void => {
      try {
        child.stdin.end();
      } catch (error) {
        recordHandledError("elsewhere.stdinEnd", error);
      }
    };
    try {
      child.stdin.write("open\n");
      void Promise.resolve(child.stdin.flush()).catch((error: unknown) => {
        recordHandledError("elsewhere.stdinHandshake", error);
      });
    } catch (error) {
      recordHandledError("elsewhere.stdinHandshake", error);
    }
    let interrupted: NodeJS.Signals | undefined;
    const stop = (signal: NodeJS.Signals): void => {
      if (interrupted !== undefined) return;
      interrupted = signal;
      endStdin();
      child.kill(signal);
    };
    const abort = () => stop("SIGTERM");
    for (const signal of FORWARDED_SIGNALS) process.on(signal, stop);
    output.cancel?.addEventListener("abort", abort, { once: true });
    const reader = new RanReader(output.stdout ?? output.log ?? ((text) => new Promise((done) => process.stdout.write(text, done))));
    try {
      const artifact = file !== undefined
        ? writeBase64Artifact(child.stdout, file).then(() => undefined, (error: unknown) => {
          child.kill("SIGTERM");
          return error;
        })
        : pump(child.stdout, (text) => reader.take(text));
      const [, writeError] = await Promise.all([child.exited, artifact, pump(child.stderr, output.log)]);
      if (interrupted !== undefined) return { status: exitForSignal(interrupted), ran: true };
      if (writeError !== undefined) throw writeError;
      const status = exitStatusOf(child);
      if (status === 0 && file !== undefined && target !== undefined) {
        if (statSync(file).size === 0) throw new Error("runner returned an empty jar");
        renameSync(file, target);
      }
      if (file !== undefined) return { status, ran: true };
      const proof = await reader.end();
      return proof === undefined ? { status, ran: false } : { status: proof, ran: true };
    } finally {
      endStdin();
      output.cancel?.removeEventListener("abort", abort);
      for (const signal of FORWARDED_SIGNALS) process.off(signal, stop);
    }
  } catch (error) {
    console.error(`gradle-slot: ${run.label} could not complete off-host: ${error instanceof Error ? error.message : error}. Nothing ran here in its place.`);
    return { status: NOT_STARTED, ran: false };
  } finally {
    if (temp !== undefined) rmSync(temp, { recursive: true, force: true });
  }
}
