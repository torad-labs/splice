// `gate dead-ends` — finds messages that hand the work back to the person (src/lib/no-dead-ends.ts), and rejects new ones.
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { DEAD_ENDS_BASELINE, deadEndsAllowed, deadEndsBaselineOf, goneHandBacks, handBacks, newHandBacks } from "../lib/no-dead-ends.ts";
import { layout } from "../lib/repo.ts";

export const usage =
  "dead-ends                            reject new messages that refuse, or hand the work back to the person\n" +
  "  dead-ends --list                     name every such message\n" +
  "  dead-ends --shrink                   record that there are fewer; it never records more";

export function deadEnds(argv: readonly string[]): number {
  const [option] = argv;
  if (option !== undefined && option !== "--list" && option !== "--shrink") {
    console.error(`gate dead-ends: unknown argument ${option}`);
    return 2;
  }
  if (argv.length > 1) {
    console.error(`gate dead-ends: takes one option at a time, not ${argv.join(" ")}`);
    return 2;
  }
  const { repoRoot } = layout();
  const hits = handBacks(repoRoot);
  if (option === "--list") {
    for (const { file, line, message } of hits) console.log(`${file}:${line}\t${message}`);
    return 0;
  }
  const allowed = deadEndsAllowed(repoRoot);
  const added = newHandBacks(hits, allowed);
  const gone = option === "--shrink" ? [] : goneHandBacks(hits, allowed);
  for (const { file, line, message } of added) console.error(`  ✗ ${file}:${line}: ${message}`);
  for (const file of gone) console.error(`  ✗ ${file} has fewer than recorded: run \`bun tools/gate dead-ends --shrink\` to keep it there`);
  if (added.length + gone.length > 0) {
    console.error("dead-ends: FAIL");
    return 1;
  }
  if (option === "--shrink") writeFileSync(join(repoRoot, DEAD_ENDS_BASELINE), deadEndsBaselineOf(hits));
  console.log(`dead-ends: PASS (${hits.length} older messages still to replace)`);
  return 0;
}
