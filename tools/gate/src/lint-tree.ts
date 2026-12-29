// ktlint and detekt over the Kotlin files a push changes, on the machine the runner sends them to. Pre-push bundles this file
// into the tree it sends (hook/lint-leg.ts), so the pushed commit is linted the same way whatever gate it carries.
import { readFileSync } from "node:fs";
import { lintTree } from "./lib/lint-staged.ts";

const files = JSON.parse(readFileSync(process.argv[2]!, "utf8")) as string[];
const verdict = await lintTree(process.cwd(), files);
if ("error" in verdict) {
  console.error(`ktlint/detekt could not judge: ${verdict.error}`);
  process.exit(2);
}
for (const finding of verdict.findings) console.error(`${finding.tool}  ${finding.line}`);
console.error(`${verdict.findings.length} finding(s) in ${files.length} changed Kotlin file(s)`);
process.exit(verdict.findings.length === 0 ? 0 : 1);
