// Where `gate rules` and `gate tests` run, and over how much. Over the whole tree they take minutes when
// a few sessions start them at once, as they share the checks group's cores. So a checkout that names a runner
// (lib/elsewhere.ts) judges here only the files it changed, and sends the whole tree to the runner when a changed file can turn
// an unchanged one red. CI names no runner and always reads the whole tree.
import { dirtyPaths } from "./commands/hook/pre-commit.ts";
import { pathsSince } from "./commands/hook/refs.ts";
import { BUILD_HERE, commandElsewhere, inChecksGroup, keptOffThisMachine } from "./lib/elsewhere.ts";
import { layout } from "./lib/repo.ts";

export type TreeCheck = "rules" | "tests";

/** What decides the verdict on a file nobody touched: the rules, the program that applies them, and the versions it runs on. */
const JUDGES_EVERY_FILE = /^(?:quality\/rules\/|sgconfig\.yml$|tools\/gate\/|package\.json$|bun\.lock$)/;

/** The files this checkout changes: its commits since it left origin/main, and what is not committed yet. */
export function changedFiles(repoRoot: string): ReadonlySet<string> {
  return new Set([...pathsSince(repoRoot, "origin/main"), ...dirtyPaths(repoRoot)]);
}

/** Runs [check] where it belongs and returns its exit status, or the options the caller runs it with in this process. */
export async function placeTreeCheck(check: TreeCheck, all: boolean): Promise<number | readonly string[]> {
  const { repoRoot } = layout();
  const run = { buildRoot: repoRoot, env: Bun.env };
  const here = async (extent: string) => (await inChecksGroup(run, [process.execPath, Bun.main, check, extent])) ?? [extent];
  if (!keptOffThisMachine(run)) return here("--all");
  const judge = [...changedFiles(repoRoot)].find((file) => JUDGES_EVERY_FILE.test(file));
  if (!all && judge === undefined) return here("--changed");
  if (!all) console.error(`gate: ${judge} changed, which can turn any file red, so ${check} reads the whole tree`);
  console.error(`gate: to read it on this machine instead: ${BUILD_HERE}=1 bun tools/gate ${check} --all`);
  return (await commandElsewhere(run, ["bun", "tools/gate", check, "--all"], { typed: `bun tools/gate ${check} --all` })) ?? ["--all"];
}
