// `gate rules` — the ast-grep walls, the proof that they are all routed, and the
// rules that guard the rules. `gate rules --stdin pretooluse` is the SAME walls at write time: the
// hook event arrives on stdin and the decision leaves on stdout (src/lib/hook.ts;
// .claude/settings.json routes PreToolUse to it).
//
// Five legs, in order, with `&&` semantics:
//   1. `ast-grep scan` over the tree and 2. `ast-grep test --skip-snapshot-tests` — the two
//      invocations `npm run gate:rules` used to spell (package.json:15); that script is now this
//      verb. (A third leg once ran the dormant .rules/kotlin pack's own cases; it held 0 rule-tests
//      and PR 1 deleted both.)
//   3. rule ROUTING (src/lib/routing.ts): the walls leg proves the routed rules pass; it cannot
//      prove they are ALL routed. Completeness, not conformance.
//   4. SINGLE-SOURCE (src/lib/single-source.ts): a guarded literal has one declaration, not two.
//   5. the CONFIG GUARD (src/lib/configguard.ts): the surface a generator weakens next when the
//      code is walled — the detekt posture, the rule severities, and the Dependabot Kotlin scope.
import { join } from "node:path";
import { existsSync, readFileSync } from "node:fs";
import { FEW_FILES_THREADS, runAstGrep, SCAN_THREADS } from "../lib/astgrep.ts";
import { configGuardProblems } from "../lib/configguard.ts";
import { LIFECYCLES, hook, isLifecycle } from "../lib/hook.ts";
import { layout } from "../lib/repo.ts";
import { routingProblems } from "../lib/routing.ts";
import { mirrorDefinitionProblems, singleSourceProblems } from "../lib/single-source.ts";
import { hygieneRatchetProblems } from "../lib/hygiene-ratchets.ts";
import { noDeadEndsProblems } from "../lib/no-dead-ends.ts";
import { rawNulProblems } from "../lib/raw-nul.ts";
import { staticObjectRatchetProblems } from "../lib/static-objects.ts";
import { deadEnds as handBacks } from "./dead-ends.ts";
import { changedFiles } from "../tree-check.ts";
import { tests } from "./tests.ts";

export const usage =
  "rules [--tests]                      ast-grep walls + rule routing + config guard (--tests: the rules' own cases only)\n" +
  "  rules --all | --changed              over the whole tree, or only the files this checkout changed\n" +
  "  rules --stdin pretooluse             the same walls over a hook event on stdin (the Claude Code hook)";

/** The ast-grep config the walls run against — implicit, because `ast-grep scan` with no --config
 *  walks up to it. It stays at the repository root: ruleDirs and every files:/ignores: glob
 *  resolve relative to ITS directory. */
export const ROUTED_CONFIG = "sgconfig.yml";

const LEGS: readonly (readonly string[])[] = [
  ["scan", ...SCAN_THREADS],
  ["test", "--skip-snapshot-tests"],
];

/** The walls over the files of [changed] that are there. A scan with no file named would read the whole tree. */
function scanOf(repoRoot: string, changed: ReadonlySet<string>): readonly (readonly string[])[] {
  const files = [...changed].filter((file) => existsSync(join(repoRoot, file)));
  return files.length === 0 ? [] : [["scan", ...FEW_FILES_THREADS, ...files]];
}

export async function rules(argv: readonly string[]): Promise<number> {
  if (argv[0] === "--stdin") {
    const lifecycle = argv[1];
    if (argv.length !== 2 || !isLifecycle(lifecycle)) {
      console.error(`gate rules --stdin: expected exactly one lifecycle, one of ${LIFECYCLES.join(", ")}`);
      return 2;
    }
    return hook(readFileSync(0, "utf8"));
  }

  // `--tests` is the pre-commit form: a commit that changes a rule runs the rules' own cases and nothing else. The scan over
  // the whole tree, the routing, the single-source and the config guard judge the pushed commit, in pre-push's build tree.
  const testsOnly = argv.length === 1 && argv[0] === "--tests";
  if (argv.length > 1 || (argv.length === 1 && !["--tests", "--all", "--changed"].includes(argv[0]!))) {
    console.error(`gate rules: takes --tests, --all or --changed, not ${argv.join(" ")}`);
    return 2;
  }

  const { repoRoot } = layout();
  // A config that is not there would make both legs a silent no-op. Name it instead.
  if (!existsSync(join(repoRoot, ROUTED_CONFIG))) {
    console.error(`gate rules: ${ROUTED_CONFIG} is missing — a leg with no config passes without checking anything`);
    return 2;
  }

  const changed = argv[0] === "--changed" ? changedFiles(repoRoot) : undefined;
  const legs = changed !== undefined ? scanOf(repoRoot, changed) : testsOnly ? LEGS.filter((leg) => leg[0] === "test") : LEGS;
  for (const leg of legs) {
    const code = runAstGrep(repoRoot, leg);
    if (code !== 0) return code;
  }
  if (testsOnly) return 0;

  const routing = routingProblems({ repoRoot, sgconfigPath: join(repoRoot, ROUTED_CONFIG) });
  if (routing.length) {
    for (const p of routing) console.error(`  ✗ ${p}`);
    console.error("rule-routing: FAIL");
    return 1;
  }
  console.log("rule-routing: PASS");

  // Two declarations of one literal can sit in any two files, so only the whole tree answers this one.
  const duplicates = changed ? [] : singleSourceProblems(repoRoot, join(repoRoot, ROUTED_CONFIG));
  if (duplicates.length) {
    for (const p of duplicates) console.error(`  ✗ ${p}`);
    console.error("single-source: FAIL");
    return 1;
  }
  if (!changed) console.log("single-source: PASS");

  const mirrors = changed ? [] : mirrorDefinitionProblems(repoRoot, join(repoRoot, ROUTED_CONFIG));
  if (mirrors.length) {
    for (const problem of mirrors) console.error(`  ✗ ${problem}`);
    console.error("mirror-definition: FAIL");
    return 1;
  }
  const guard = configGuardProblems(repoRoot);
  if (guard.length) {
    for (const p of guard) console.error(p.startsWith("  ✗") ? p : `  ✗ ${p}`);
    console.error("config-guard: FAIL");
    return 1;
  }
  console.log("config-guard: PASS");

  const staticObjects = staticObjectRatchetProblems(repoRoot, changed);
  if (staticObjects.length) {
    for (const p of staticObjects) console.error(`  ✗ ${p}`);
    console.error("static-object-ratchet: FAIL");
    return 1;
  }
  console.log("static-object-ratchet: PASS");

  const hygiene = hygieneRatchetProblems(repoRoot, changed);
  if (hygiene.length) {
    for (const p of hygiene) console.error(`  ✗ ${p}`);
    console.error("hygiene-ratchets: FAIL");
    return 1;
  }
  console.log("hygiene-ratchets: PASS");

  const rawNul = rawNulProblems(repoRoot);
  if (rawNul.length) {
    for (const p of rawNul) console.error(`  ✗ raw-nul: ${p}`);
    console.error("raw-nul: FAIL");
    return 1;
  }
  console.log("raw-nul: PASS");

  const deadEnds = noDeadEndsProblems(repoRoot, changed);
  if (deadEnds.length) {
    for (const p of deadEnds) console.error(`  ✗ ${p}`);
    console.error("no-dead-ends: FAIL");
    return 1;
  }
  console.log("no-dead-ends: PASS");
  const status = Math.max(handBacks([]), tests(changed ? ["--changed"] : []));
  if (changed) console.log(`rules: read the ${changed.size} file(s) this checkout changed. The pull request's checks read the whole tree, as does bun tools/gate rules --all`);
  return status;
}
