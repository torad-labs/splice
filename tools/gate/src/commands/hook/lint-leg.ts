import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { lintable } from "../../lib/lint-staged.ts";
import { type Leg } from "../../lib/prepush-scope.ts";

/** In the pre-push build tree, beside the pushed commit's own files. The tree goes when its gate ends. */
const FOLDER = ".splice-lint";

/** The leg that runs ktlint and detekt over the Kotlin files of [changed] that the pushed tree at [root] still holds, or
 *  undefined when it holds none. On a machine that names a runner, pre-commit starts neither linter, so this is where a
 *  finding stops the commit from leaving. The leg carries this gate's linter as one bundled file and its list of files
 *  beside it: the pushed commit's own gate may be older, and a merge can change more files than one argument holds. */
export async function lintLeg(root: string, changed: readonly string[]): Promise<Leg | undefined> {
  const files = changed.filter((path) => lintable(path) && existsSync(join(root, path)));
  if (files.length === 0) return undefined;
  const built = await Bun.build({ entrypoints: [join(import.meta.dir, "../../lint-tree.ts")], target: "bun" });
  mkdirSync(join(root, FOLDER), { recursive: true });
  await Bun.write(join(root, FOLDER, "run.js"), built.outputs[0]!);
  writeFileSync(join(root, FOLDER, "files.json"), JSON.stringify(files));
  return { task: "ktlint, detekt", command: ["bun", `${FOLDER}/run.js`, `${FOLDER}/files.json`] };
}
