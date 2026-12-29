// Which files a TypeScript file imports, read from its text. Test selection (test-select.ts) and the ladder's inputs
// (leg-inputs.ts) both follow it, so they agree on what a change reaches.
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { dirname, join, normalize } from "node:path";

const IMPORT = /(?:from|import)\s*\(?\s*["'](\.{1,2}\/[^"']+)["']/g;

/** Every .ts file under [dir] (relative to [root]), as repo-relative paths. */
export function tsFiles(root: string, dir: string): string[] {
  const out: string[] = [];
  const walk = (rel: string): void => {
    for (const name of readdirSync(join(root, rel))) {
      if (name === "node_modules" || name === "build" || name.startsWith(".")) continue;
      const next = join(rel, name);
      // A link whose target is gone (a run's `latest` in an ignored receipts folder) names no file to select.
      const stat = statSync(join(root, next), { throwIfNoEntry: false });
      if (stat === undefined) continue;
      if (stat.isDirectory()) walk(next);
      else if (name.endsWith(".ts")) out.push(next);
    }
  };
  if (existsSync(join(root, dir))) walk(dir);
  return out;
}

/** The repo-relative file each relative import in [file] names, whether or not it still exists: a file that imports a deleted
 *  one is what the deletion breaks. An import without an extension names a .ts file. */
export function importsOf(root: string, file: string): string[] {
  return [...readFileSync(join(root, file), "utf8").matchAll(IMPORT)].flatMap(([, spec]) => {
    const target = normalize(join(dirname(file), spec!));
    return [target, `${target}.ts`];
  });
}

/** [entries] and every file they import that exists, directly or through another. */
export function importClosure(root: string, entries: readonly string[]): string[] {
  const seen = new Set<string>();
  const todo = [...entries];
  for (let file = todo.pop(); file !== undefined; file = todo.pop()) {
    if (seen.has(file)) continue;
    seen.add(file);
    if (/\.tsx?$/.test(file)) todo.push(...importsOf(root, file).filter((path) => statSync(join(root, path), { throwIfNoEntry: false })?.isFile()));
  }
  return [...seen].sort();
}
