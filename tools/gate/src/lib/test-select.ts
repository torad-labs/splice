// File-level test selection for a ladder leg that is one `bun test <dir>` run: the test files a change can affect, found
// from the import graph, so a change to one gate source file runs the test files that import it (directly or through
// others) and not the whole suite. Anything the graph cannot place, such as a config file, a fixture or a non-TypeScript
// path under the directory, keeps the whole directory: the selection narrows only when it can prove the narrowing. So
// does a file outside the directory that the leg names as its own input and that is no .ts file: a test reads such a
// file from the disk (the secret-scan allowlist), and no import says which test. Until Nov 21, 2026 such a change ran
// no test at all, so a push that changed the allowlist passed here and failed its test in CI.
import { join, relative } from "node:path";
import { importsOf, tsFiles } from "./import-graph.ts";
import type { Leg } from "./prepush-scope.ts";
import { isMatchAll, matchesAny } from "./scope.ts";

const TEST_FILE = /\.test\.ts$/;

/** The leg narrowed to the test files [changed] affects, or `undefined` when none is affected so the leg has nothing to run.
 *  A leg that is not a single `bun test <dir>` run is returned as it is. */
export function narrowBunTest(root: string, leg: Leg, changed: readonly string[]): Leg | undefined {
  const [bun, test, ...args] = leg.command;
  const flags = args.filter((arg) => arg.startsWith("--"));
  const [dir, ...rest] = args.filter((arg) => !arg.startsWith("--"));
  if (bun !== "bun" || test !== "test" || dir === undefined || rest.length > 0 || !dir.startsWith("tools/")) return leg;
  const underDir = (path: string): boolean => path === dir || path.startsWith(`${dir}/`);
  // A path the import graph cannot speak for keeps the whole directory: one under it that is no .ts file, and one
  // anywhere that the leg names as an input and that is no .ts file, which the graph does not hold.
  const named = (leg.inputs ?? []).filter((pattern) => !isMatchAll(pattern));
  const readFromDisk = (path: string): boolean => !path.endsWith(".ts") && matchesAny(named, path);
  if (changed.some((path) => (underDir(path) && !path.endsWith(".ts")) || readFromDisk(path))) return leg;

  const files = tsFiles(root, "tools");
  const importedBy = new Map<string, string[]>();
  for (const file of files) {
    for (const target of importsOf(root, file)) importedBy.set(target, [...(importedBy.get(target) ?? []), file]);
  }
  const reached = new Set<string>();
  const queue = changed.filter((path) => path.endsWith(".ts"));
  while (queue.length > 0) {
    const next = queue.pop() as string;
    if (reached.has(next)) continue;
    reached.add(next);
    queue.push(...(importedBy.get(next) ?? []));
  }
  // The write-hook suite starts the CLI in a subprocess, so it has no import edge to the entry point.
  if (reached.has("tools/gate/index.ts")) reached.add("tools/gate/test/hook.test.ts");
  const tests = [...reached].filter((file) => TEST_FILE.test(file) && underDir(file)).sort();
  if (tests.length === 0) return undefined;
  return { ...leg, command: ["bun", "test", ...flags, ...tests.map((file) => relative(root, join(root, file)))] };
}
