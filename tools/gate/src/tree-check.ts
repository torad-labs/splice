// Where `gate rules` and `gate tests` run, and over how much. Over the whole tree they take minutes of processor time, and a few
// sessions that started them at once took every core of the machine they share (Dec 29, 2026). So a checkout that names a runner
// (lib/elsewhere.ts) judges here only the files it changed, and sends the whole tree to the runner when a changed file can turn
// an unchanged one red. CI names no runner and always reads the whole tree.
import { join } from "node:path";
import { dirtyPaths } from "./commands/hook/pre-commit.ts";
import { gitText, pathsSince } from "./commands/hook/refs.ts";
import { BUILD_HERE, commandElsewhere, inChecksGroup, isPlaced, keptOffThisMachine } from "./lib/elsewhere.ts";
import { takeExclusive } from "./lib/flock.ts";
import { layout } from "./lib/repo.ts";

export type TreeCheck = "rules" | "tests";

/** What decides the verdict on a file nobody touched: the rules, the program that applies them, and the versions it runs on. */
const JUDGES_EVERY_FILE = /^(?:quality\/rules\/|sgconfig\.yml$|tools\/gate\/|package\.json$|bun\.lock$)/;

/** The files this checkout changes: its commits since it left origin/main, and what is not committed yet. */
export function changedFiles(repoRoot: string): ReadonlySet<string> {
  return new Set([...pathsSince(repoRoot, "origin/main"), ...dirtyPaths(repoRoot)]);
}

/** One whole-tree check at a time on this machine, over every worktree of the repository. The others wait for their turn, which
 *  lasts until this process ends. */
function takeTurn(repoRoot: string, check: TreeCheck): void {
  const lock = join(gitText(repoRoot, ["rev-parse", "--path-format=absolute", "--git-common-dir"]), "splice-tree-check.lock");
  if (takeExclusive(lock, 0)) return;
  console.error(`gate: ${check} starts when the whole-tree check that is running on this machine ends`);
  takeExclusive(lock, Infinity);
}

/** Runs [check] where it belongs and returns its exit status. Undefined means the caller runs it, over the whole tree. */
export async function placeTreeCheck(check: TreeCheck, all: boolean): Promise<number | undefined> {
  const { repoRoot } = layout();
  const run = { buildRoot: repoRoot, env: Bun.env };
  const here = (...args: string[]) => inChecksGroup(run, [process.execPath, Bun.main, check, ...args]);
  if (Bun.env[BUILD_HERE] && !isPlaced(run)) {
    takeTurn(repoRoot, check);
    return here("--all");
  }
  if (!keptOffThisMachine(run)) return undefined;
  const judge = [...changedFiles(repoRoot)].find((file) => JUDGES_EVERY_FILE.test(file));
  if (!all && judge === undefined) return here("--changed");
  if (!all) console.error(`gate: ${judge} changed, which can turn any file red, so ${check} reads the whole tree`);
  return commandElsewhere(run, ["bun", "tools/gate", check, "--all"], { typed: `bun tools/gate ${check} --all` });
}
