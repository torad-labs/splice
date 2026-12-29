// Where a capture script leaves its pictures.
import { mkdirSync, readdirSync, rmSync } from "node:fs";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { ROOT } from "./deck.ts";

/** The folder --out names in this checkout, or [own] when none is named, ready for a new run. Only what an earlier run
 *  left is cleared from it, its report and the pictures whose names start with one of [names]: --out can name any folder. */
export function pictures(own: string, names: readonly string[]): string {
  const { values } = parseArgs({ options: { out: { type: "string", default: own } } });
  const dir = join(ROOT, values.out);
  mkdirSync(dir, { recursive: true });
  const ours = new RegExp(`^(report\\.txt|(${names.join("|")})-[a-z0-9-]+\\.png)$`);
  for (const f of readdirSync(dir)) if (ours.test(f)) rmSync(join(dir, f));
  return dir;
}
