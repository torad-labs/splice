import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { checksGroup } from "../../lib/elsewhere.ts";
import { lintable } from "../../lib/lint-staged.ts";
import { type Leg } from "../../lib/prepush-scope.ts";

/** In the pre-push build tree, beside the pushed commit's own files. The tree goes when its gate ends. */
const FOLDER = ".splice-lint";
const LINTER = join(import.meta.dir, "../../lint-tree.ts");

/** The leg that runs ktlint and detekt over the Kotlin files of [changed] that the pushed tree at [root] still holds, or
 *  undefined when it holds none. On a machine that names a runner, pre-commit starts neither linter, so this is where a
 *  finding stops the commit from leaving. It runs this gate's linter, as the pushed commit's own gate may be older, in the
 *  checks group [checkout] names. The files are a list on disk: a merge can change more than one argument holds. */
export function lintLeg(checkout: string, root: string, changed: readonly string[]): Leg | undefined {
  const files = changed.filter((path) => lintable(path) && existsSync(join(root, path)));
  if (files.length === 0) return undefined;
  mkdirSync(join(root, FOLDER), { recursive: true });
  const list = join(root, FOLDER, "files.json");
  writeFileSync(list, JSON.stringify(files));
  return { task: "ktlint, detekt", command: [...checksGroup({ buildRoot: checkout, env: Bun.env }), "bun", LINTER, list] };
}
