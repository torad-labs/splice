// How `gate typecheck` and `gate no-python` print a wall's report and turn it into an exit code. Both fail closed: a census
// that could not run exits with its own status, never as a pass.

import type { WallReport } from "./no-python.ts";

/** Runs [wall] and prints it as the [label] wall. [CensusError] is what it throws when a census could not run. */
export function reportWall(
  label: string,
  wall: () => WallReport,
  CensusError: new (message: string) => Error & { readonly exit: number },
): number {
  try {
    const report = wall();
    for (const line of report.lines) console.log(line);
    if (report.problems.length) {
      console.error(`\nFAIL: ${label} wall — ${report.problems.length} problem(s):`);
      for (const p of report.problems) console.error("  x " + p);
      return 1;
    }
    console.log(`\n${report.summary}`);
    return 0;
  } catch (e) {
    if (e instanceof CensusError) {
      console.error(e.message);
      return e.exit;
    }
    throw e;
  }
}
