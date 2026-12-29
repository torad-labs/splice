// The files a ladder row's command imports, found from its argv. They are inputs of the row without anyone listing them,
// so two pull requests cannot put a list out of step with the imports (on Dec 29, 2026 one added an import, another a test
// that reached it, and main went red). A row's own `inputs` names only what no import can: product sources, fixtures, and
// files a test reads or starts. The gate-ladder Gradle plugin runs this file with a task's name and reads one path a line.
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, normalize } from "node:path";
import { importClosure, tsFiles } from "./lib/import-graph.ts";
import { layout } from "./lib/repo.ts";

export const LADDER = "tools/gate/config/ladder.json";

/** The TypeScript files [command] starts from: the files it names, the tests of a folder it names, the verb of one of the
 *  repository's own CLIs (`bun tools/<cli> <verb>`), or the files of a TypeScript project it checks. */
function entryPoints(root: string, command: readonly string[]): string[] {
  const [bun, first, ...rest] = command;
  if (bun !== "bun" || first === undefined) return [];
  if (first === "test") {
    return rest.filter((arg) => !arg.startsWith("--")).map((arg) => normalize(arg))
      .flatMap((arg) => arg.endsWith(".ts") ? [arg] : tsFiles(root, arg).filter((file) => file.endsWith(".test.ts")));
  }
  const project = rest[rest.indexOf("--project") + 1];
  if (rest.includes("--project") && project !== undefined) return tsFiles(root, dirname(project));
  const verb = join(first, "src/commands", `${rest[0]}.ts`);
  return existsSync(join(root, verb)) ? [verb] : [];
}

/** Every file [command] runs or imports, repo-relative and sorted. */
export function importedInputs(root: string, command: readonly string[]): string[] {
  return importClosure(root, entryPoints(root, command));
}

if (import.meta.main) {
  const { repoRoot } = layout();
  const { legs } = JSON.parse(readFileSync(join(repoRoot, LADDER), "utf8")) as { legs: { task: string; command: string[] }[] };
  const leg = legs.find(({ task }) => task === process.argv[2]);
  if (leg === undefined) throw new Error(`${LADDER} has no row ${process.argv[2]}`);
  console.log(importedInputs(repoRoot, leg.command).join("\n"));
}
