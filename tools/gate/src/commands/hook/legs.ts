import { readFileSync } from "node:fs";
import { join } from "node:path";
import { utf8Env } from "../../lib/locale.ts";
import { type Leg } from "../../lib/prepush-scope.ts";

const LADDER = "tools/gate/config/ladder.json";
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
  const parsed = JSON.parse(readFileSync(join(root, LADDER), "utf8")) as { legs?: unknown };
  if (!Array.isArray(parsed.legs)) throw new Error(`${LADDER} has no legs array`);
  const legs = parsed.legs as Leg[];
  const malformed = legs.filter((leg) => typeof leg?.task !== "string" || !Array.isArray(leg.command));
  if (malformed.length > 0) throw new Error(`${LADDER} has ${malformed.length} row(s) without a task and a command`);
  return legs;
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
 *  output tail is shown only then. [onRed] hears each failing leg the moment it ends, while the others still run. Returns
 *  the failed legs. */
export async function runDirectLegs(root: string, legs: readonly Leg[], onRed?: (leg: Leg) => void): Promise<Leg[]> {
  const runs = await Promise.all(
    legs.map(async (leg) => {
      const started = performance.now();
      let status: number;
      let output: string;
      try {
        const proc = Bun.spawn(legArgv(leg.command), { cwd: root, env: spawnEnv({}), stdout: "pipe", stderr: "pipe" });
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
    console.error(tailOf(run.output));
  }
  return failed;
}

export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
