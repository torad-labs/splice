// `gate rules` — the ast-grep walls, the proof that they are all routed, and the
// rules that guard the rules. `gate rules --stdin pretooluse` is the SAME walls at write time: the
// hook event arrives on stdin and the decision leaves on stdout (src/lib/hook.ts;
// .claude/settings.json routes PreToolUse to it).
//
// In order, and the first that fails ends the run: `ast-grep scan` over the tree, the rules' own cases, then the checks
// ast-grep cannot make. Rule ROUTING (src/lib/routing.ts) is one of those: the walls leg proves the routed rules pass; it
// cannot prove they are ALL routed. Completeness, not conformance.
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

/** The tree checks that share one report, in the order they run. Each runs only when the ones before it passed. */
const TREE_CHECKS: readonly { readonly name: string; readonly problems: (repoRoot: string, changed?: ReadonlySet<string>) => readonly string[] }[] = [
  { name: "static-object-ratchet", problems: staticObjectRatchetProblems },
  { name: "hygiene-ratchets", problems: hygieneRatchetProblems },
  { name: "raw-nul", problems: (repoRoot) => rawNulProblems(repoRoot).map((problem) => `raw-nul: ${problem}`) },
  { name: "no-dead-ends", problems: noDeadEndsProblems },
];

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

  for (const { name, problems } of TREE_CHECKS) {
    const found = problems(repoRoot, changed);
    if (found.length) {
      for (const p of found) console.error(`  ✗ ${p}`);
      console.error(`${name}: FAIL`);
      return 1;
    }
    console.log(`${name}: PASS`);
  }
  const status = Math.max(handBacks([]), tests(changed ? ["--changed"] : []));
  if (changed) console.log(`rules: read the ${changed.size} file(s) this checkout changed. The pull request's checks read the whole tree, as does bun tools/gate rules --all`);
  return status;
}
