import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { calibrate } from "../ci/calibrate.ts";
import { collect, compileClasses, execute, prepare } from "../ci/runner.ts";
import { pullRequestBase } from "../ci/pr-base.ts";
import { layout } from "../lib/repo.ts";
export const usage = "ci plan [base] | plan-pr <head-sha> | classes | test-classes | worker <id> | collect <receipts> | calibrate <artifacts>    candidate-bound parallel CI";
export async function ci(argv: string[]): Promise<number> {
  try {
    const [verb, value] = argv;
    if (verb === "plan-pr" && value && argv.length === 2) return await prepare(pullRequestBase(layout().repoRoot, value));
    if (verb === "plan") return await prepare(value);
    if ((verb === "classes" || verb === "test-classes") && argv.length === 1) return await compileClasses(verb === "test-classes");
    if (verb === "worker" && value) return await execute(value);
    if (verb === "collect" && value) return await collect(value);
    if (verb === "calibrate" && value && argv.length === 2) {
      const { tasks, classes } = calibrate(value), config = join(layout().repoRoot, "tools/gate/config");
      writeFileSync(join(config, "ci-task-durations.json"), `${JSON.stringify(tasks, null, 2)}\n`);
      writeFileSync(join(config, "ci-test-durations.json"), `${JSON.stringify(classes, null, 2)}\n`);
      console.log(`CI: calibrated ${Object.keys(tasks).length} JVM test tasks and ${Object.keys(classes).length} split-suite classes`);
      return 0;
    }
    throw new Error(usage);
  } catch (error) { console.error(`CI: FAIL — ${error instanceof Error ? error.message : String(error)}`); return 1; }
}
