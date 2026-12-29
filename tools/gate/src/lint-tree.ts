// ktlint and detekt over the Kotlin files a push changes (hook/lint-leg.ts), in a process of its own so it can run inside the
// checkout's checks group. It judges the folder it is started in.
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
