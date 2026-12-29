import { readFileSync } from "node:fs";
import { join } from "node:path";
import { utf8Env } from "../../lib/locale.ts";
import { BUILD_HERE, legsElsewhere } from "../../lib/elsewhere.ts";
import { type Leg } from "../../lib/prepush-scope.ts";
import { importedInputs, LADDER } from "../../leg-inputs.ts";

const LINES_SHOWN_ON_FAILURE = 60;

/** A child gate process's environment. A hook's GIT_* variables stay out of it: GIT_INDEX_FILE names the commit's
 *  temporary index, and gradle's own git calls must read the worktree. */
export function spawnEnv(extra: Record<string, string>): Record<string, string> {
  const env: Record<string, string> = {};
  for (const [key, value] of Object.entries(Bun.env)) if (typeof value === "string" && !key.startsWith("GIT_")) env[key] = value;
  return { ...env, ...extra, ...utf8Env() };
}

export function seconds(started: number): string {
  return `${((performance.now() - started) / 1000).toFixed(1)} s`;
}

function tailOf(output: string): string {
  return output.split("\n").slice(-LINES_SHOWN_ON_FAILURE).join("\n");
}

/** The ladder's rows, read from the checkout. A missing or malformed ladder throws: pre-push refuses rather than judge a
 *  scope it cannot name. */
export function readLadder(root: string): Leg[] {
  return parseLadder(root, readFileSync(join(root, LADDER), "utf8"));
}

/** The rows of the ladder [text]. A row's inputs are the ones it names and every file its command imports. */
export function parseLadder(root: string, text: string): Leg[] {
  const parsed = JSON.parse(text) as { legs?: unknown };
  if (!Array.isArray(parsed.legs)) throw new Error(`${LADDER} has no legs array`);
  const legs = parsed.legs as Leg[];
  const malformed = legs.filter((leg) => typeof leg?.task !== "string" || !Array.isArray(leg.command));
  if (malformed.length > 0) throw new Error(`${LADDER} has ${malformed.length} row(s) without a task and a command`);
  return legs.map((leg) => leg.inputs ? { ...leg, inputs: [...leg.inputs, ...importedInputs(root, leg.command)] } : leg);
}

/** A `bun test` leg's per-test timeout. Bun's 5 s default fails a test that spawns git or the gate a few times whenever the
 *  pre-push runs it beside gradle on a loaded machine (promote.test.ts and hook.test.ts both timed out so), so every
 *  bun test leg, narrowed or whole, runs with this one bound and no test needs its own. */
const BUN_TEST_TIMEOUT_MS = "30000";

/** The leg's argv as spawned: a `bun test` leg gets [BUN_TEST_TIMEOUT_MS]. */
function legArgv(command: readonly string[]): string[] {
  const [bun, test, ...rest] = command;
  return bun === "bun" && test === "test" ? [bun, test, "--timeout", BUN_TEST_TIMEOUT_MS, ...rest] : [...command];
}

/** Runs each direct leg from the repository root, all at once. A leg that exits nonzero, or cannot start, fails; its
 *  diagnostics are shown only then. [onRed] hears each failing leg the moment it ends, while the others still run. [cancel]
 *  ends the legs that still run. Returns the failed legs. */
export async function runDirectLegs(root: string, legs: readonly Leg[], onRed?: (leg: Leg) => void, cancel?: AbortSignal): Promise<Leg[]> {
  const runs = await Promise.all(
    legs.map(async (leg) => {
      const started = performance.now();
      let status: number;
      let output: string;
      try {
        const proc = Bun.spawn(legArgv(leg.command), { cwd: root, env: spawnEnv({}), stdout: "pipe", stderr: "pipe", signal: cancel });
        const [stdout, stderr, code] = await Promise.all([
          new Response(proc.stdout).text(),
          new Response(proc.stderr).text(),
          proc.exited,
        ]);
        status = code;
        output = stdout + stderr;
      } catch (error) {
        status = 127;
        output = errorText(error);
      }
      if (status !== 0) onRed?.(leg);
      return { leg, status, output, took: seconds(started) };
    }),
  );
  const failed: Leg[] = [];
  for (const run of runs) {
    if (run.status === 0) {
      console.error(`  ✓ ${run.leg.task} — ${run.took}`);
      continue;
    }
    failed.push(run.leg);
    console.error(`  ✗ ${run.leg.task} (exit ${run.status})`);
    // A Bun worker can report an error between tests, hundreds of passing cases before the summary.
    const fullGateLog = run.leg.task === "gateTests" && process.env.GITHUB_ACTIONS === "true";
    console.error(fullGateLog ? run.output : tailOf(run.output));
  }
  return failed;
}

/** What a batch of legs sent to another machine came to: the legs that failed there, and why the runner could not judge
 *  them (not installed, ended early, unreadable result), when it could not. */
export interface ElsewhereVerdict {
  readonly failed: Leg[];
  readonly broken?: string;
}

/** Runs [legs] through the runner this checkout names (elsewhere.ts), in one job, and prints each leg as runDirectLegs
 *  does. A leg that fails there fails here. A runner that ends before the legs report is named as the failure, never as a
 *  leg's red and never as a pass: the push has no verdict on those legs. With no runner named, they run here. [cancel] ends
 *  them wherever they run. */
export async function runLegsElsewhere(root: string, legs: readonly Leg[], native = false, cancel?: AbortSignal): Promise<ElsewhereVerdict> {
  if (legs.length === 0) return { failed: [] };
  const names = legs.map((leg) => leg.task).join(", ");
  const where = await legsElsewhere({ buildRoot: root, env: spawnEnv({}) }, legs.map((leg) => legArgv(leg.command)), native, cancel);
  if (where.kind === "here") return { failed: await runDirectLegs(root, legs, undefined, cancel) };
  if (where.kind === "broken") {
    console.error(`  ✗ ${names} could not run off this machine: ${where.why}. To run them on this machine, set ${BUILD_HERE}=1.`);
    if (where.output !== "") console.error(tailOf(where.output));
    return { failed: [], broken: `${names} could not run off this machine` };
  }
  console.error(`  ran through ${where.through}`);
  const failed: Leg[] = [];
  legs.forEach((leg, index) => {
    const result = where.results[index]!;
    if (result.status === 0) {
      console.error(`  ✓ ${leg.task} — ${result.seconds.toFixed(1)} s`);
      return;
    }
    failed.push(leg);
    console.error(`  ✗ ${leg.task} (exit ${result.status})`);
    console.error(tailOf(result.output));
  });
  return { failed };
}

export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
