/**
 * `e2e matrix [--table | --json]` — 5-axis 2-way pairwise convention & drift matrix
 * plus real Linux `systemd --user` socket-activated supervisor & continuity suite.
 *
 *   --table   Print the deterministic 2-way covering array, legal-pair coverage proof, and host
 *             namespace/supervisor isolation capabilities without booting the packaged jar.
 *   --json    Emit the covering array and capabilities as JSON.
 *   (default) Execute `pict-generator.test.ts`, `convention-matrix.test.ts`,
 *             `systemd-supervisor-e2e.test.ts`, and `macos-host-conventions.test.ts`.
 */
import { join } from "node:path";
import { layout } from "../../../gate/src/lib/repo.ts";
import { exitStatusOf } from "../../../gate/src/lib/status.ts";
import { detectLinuxCapabilities } from "../matrix/cell-runner.ts";
import {
  generateSpliceConventionMatrix,
  isValidSpliceConventionRow,
  SPLICE_CONVENTION_AXES,
  verifyPairwiseCoverage,
} from "../matrix/pict-generator.ts";

export const usage = "matrix [--table | --json]   convention matrix and systemd supervisor E2E";

export async function matrix(argv: string[]): Promise<number> {
  let tableOnly = false;
  let jsonOnly = false;
  for (const arg of argv) {
    if (arg === "--table") tableOnly = true;
    else if (arg === "--json") jsonOnly = true;
    else if (arg === "--help" || arg === "-h") {
      console.log(`usage: bun tools/e2e ${usage}`);
      return 0;
    } else {
      console.error(`e2e matrix: unknown argument "${arg}" (expected --table or --json)`);
      return 2;
    }
  }

  if (!tableOnly && !jsonOnly) {
    const { repoRoot } = layout();
    const proc = Bun.spawn(
      [
        process.execPath,
        "test",
        join(repoRoot, "tools/e2e/test/pict-generator.test.ts"),
        join(repoRoot, "tools/e2e/test/convention-matrix.test.ts"),
        join(repoRoot, "tools/e2e/test/systemd-supervisor-e2e.test.ts"),
        join(repoRoot, "tools/e2e/test/macos-host-conventions.test.ts"),
      ],
      {
        cwd: repoRoot,
        stdout: "inherit",
        stderr: "inherit",
      },
    );
    await proc.exited;
    return exitStatusOf(proc);
  }

  const rows = generateSpliceConventionMatrix();
  const coverage = verifyPairwiseCoverage(
    SPLICE_CONVENTION_AXES,
    rows,
    isValidSpliceConventionRow,
  );
  const caps = detectLinuxCapabilities();

  if (jsonOnly) {
    console.log(
      JSON.stringify(
        {
          kind: "selection",
          platform: process.platform,
          capabilities: caps,
          coverage,
          rowCount: rows.length,
          rows: rows.map((row, index) => ({ id: "host." + index, ...row })),
        },
        null,
        2,
      ),
    );
    return 0;
  }

  console.log(
    `Splice convention matrix selection (not run): ${rows.length} of ${coverage.totalCartesian} valid layouts; ` +
      `${coverage.coveredPairCount}/${coverage.reachablePairCount} reachable 2-way pairs represented`,
  );
  console.log(
    `Isolation capabilities (${process.platform}): bwrapNetns=${String(caps.canUnshareNet)}, ` +
      `privateSystemdPrerequisites=${String(caps.canPrivateSystemdUser)}\n`,
  );
  for (const [idx, row] of rows.entries()) {
    console.log(
      `  ${("host." + idx).padEnd(7)} ${row.footprint.padEnd(30)} | ` +
        `${row.configLayout.padEnd(22)} | ${row.shellEnv.padEnd(25)} | ` +
        `${row.systemPolicy.padEnd(23)} | ${row.surface}`,
    );
  }
  return 0;
}
