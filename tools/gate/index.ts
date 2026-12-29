#!/usr/bin/env bun
// tools/gate — the repository's gate CLI. Dispatch only: every verb's behaviour lives in
// src/commands/<verb>.ts, and everything two verbs share lives in src/lib/.
import { layout } from "./src/lib/repo.ts";
import { BUILD_HERE, inChecksGroup } from "./src/lib/elsewhere.ts";
import { placeTreeCheck } from "./src/tree-check.ts";
import { ci, usage as ciUsage } from "./src/commands/ci.ts";
import { allowlist, usage as allowlistUsage } from "./src/commands/allowlist.ts";
import { attribution, usage as attributionUsage } from "./src/commands/attribution.ts";
import { audit, usage as auditUsage } from "./src/commands/audit.ts";
import { batch, usage as batchUsage } from "./src/commands/batch.ts";
import { hook, usage as hookUsage } from "./src/commands/hook.ts";
import { landing, usage as landingUsage } from "./src/commands/landing.ts";
import { moduleLaw, usage as moduleLawUsage } from "./src/commands/module-law.ts";
import { noPython, usage as noPythonUsage } from "./src/commands/no-python.ts";
import { rules, usage as rulesUsage } from "./src/commands/rules.ts";
import { sentinel, usage as sentinelUsage } from "./src/commands/sentinel.ts";
import { run, usage as runUsage } from "./src/commands/run.ts";
import { slot, usage as slotUsage } from "./src/commands/slot.ts";
import { deadEnds, usage as deadEndsUsage } from "./src/commands/dead-ends.ts";
import { tests, usage as testsUsage } from "./src/commands/tests.ts";
import { title, usage as titleUsage } from "./src/commands/title.ts";
import { typecheck, usage as typecheckUsage } from "./src/commands/typecheck.ts";

const VERBS = {
  ci: { usage: ciUsage, exec: (argv: string[]) => ci(argv) },
  run: { usage: runUsage, exec: (argv: string[]) => run(argv) },
  slot: { usage: slotUsage, exec: (argv: string[]) => slot(argv) },
  sentinel: { usage: sentinelUsage, exec: (argv: string[]) => sentinel(argv) },
  rules: { usage: rulesUsage, exec: (argv: string[]) => rules(argv) },
  "dead-ends": { usage: deadEndsUsage, exec: (argv: string[]) => deadEnds(argv) },
  tests: { usage: testsUsage, exec: (argv: string[]) => tests(argv) },
  title: { usage: titleUsage, exec: (argv: string[]) => title(argv) },
  attribution: { usage: attributionUsage, exec: (argv: string[]) => attribution(argv) },
  "no-python": { usage: noPythonUsage, exec: (argv: string[]) => noPython(argv) },
  "module-law": { usage: moduleLawUsage, exec: (argv: string[]) => moduleLaw(argv) },
  typecheck: { usage: typecheckUsage, exec: (argv: string[]) => typecheck(argv) },
  audit: { usage: auditUsage, exec: (argv: string[]) => audit(argv) },
  batch: { usage: batchUsage, exec: (argv: string[]) => batch(argv) },
  hook: { usage: hookUsage, exec: (argv: string[]) => hook(argv) },
  allowlist: { usage: allowlistUsage, exec: (argv: string[]) => allowlist(argv) },
  landing: { usage: landingUsage, exec: (argv: string[]) => landing(argv) },
} satisfies Record<string, { usage: string; exec: (argv: string[]) => number | Promise<number> }>;

/** The checks that read the whole tree in seconds. They run on this machine, in the checks group this checkout names.
 *  (`no-python --guard` judges one proposed write; `run` places its own phases.) */
const TAKES_SECONDS: ReadonlySet<string> = new Set(["typecheck", "tests", "dead-ends", "no-python"]);

const [verb, ...argv] = process.argv.slice(2);

if (!verb || verb === "--help" || verb === "-h" || verb === "help") {
  console.log("usage: bun tools/gate <verb> [args]\n");
  for (const { usage } of Object.values(VERBS)) console.log(`  ${usage}`);
  process.exit(verb ? 0 : 2);
}

const selected = VERBS[verb as keyof typeof VERBS];
if (!selected) {
  console.error(`gate: no such verb "${verb}" — expected one of ${Object.keys(VERBS).join(", ")}`);
  process.exit(2);
}
let status: number | undefined;
if ((verb === "rules" || verb === "tests") && (argv.length === 0 || (argv.length === 1 && argv[0] === "--all"))) {
  const placed = await placeTreeCheck(verb, argv[0] === "--all");
  if (typeof placed === "number") status = placed;
  else argv.splice(0, argv.length, ...placed);
} else if (Bun.env[BUILD_HERE] || (TAKES_SECONDS.has(verb) && argv[0] !== "--guard")) {
  status = await inChecksGroup({ buildRoot: layout().repoRoot, env: Bun.env }, [process.execPath, Bun.main, verb, ...argv]);
}
process.exit(status ?? await selected.exec(argv));
