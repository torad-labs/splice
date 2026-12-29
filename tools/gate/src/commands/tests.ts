// `gate tests` — finds the tests that cannot catch a bug a person would meet (src/lib/test-worth.ts), and rejects new ones.
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { baseCommit, filesAt, readAt } from "../lib/base-commit.ts";
import { changedFiles } from "../tree-check.ts";
import { layout } from "../lib/repo.ts";
import { baselineOf, isTestSource, readIn, type TestFinding, TEST_WORTH_BASELINE, testSourcesOf, testWorthProblems, worthlessTests } from "../lib/test-worth.ts";

export const usage =
  "tests                                reject new tests that catch nothing a person would meet\n" +
  "  tests --all | --changed              over the whole tree, or only the files this checkout changed\n" +
  "  tests --list [text]                  name every such test, or those whose file or fault holds the text\n" +
  "  tests --shrink                       record that there are fewer; it never records more";

export function tests(argv: readonly string[]): number {
  const [option, text = ""] = argv;
  if (option !== undefined && !["--all", "--changed", "--list", "--shrink"].includes(option)) {
    console.error(`gate tests: unknown argument ${option}`);
    return 2;
  }
  if (argv.length > (option === "--list" ? 2 : 1)) {
    console.error(`gate tests: ${option} does not take ${argv.slice(option === "--list" ? 2 : 1).join(" ")}`);
    return 2;
  }
  const { repoRoot } = layout();
  const changed = option === "--changed" ? changedFiles(repoRoot) : undefined;
  const files = testSourcesOf(repoRoot), read = readIn(repoRoot);
  const { findings, tests: total } = worthlessTests(files, read, changed);
  if (option === "--list") {
    for (const { fault, file, line, name, why } of findings) {
      const row = `${fault}\t${file}:${line}\t${name}\t${why}`;
      if (row.includes(text)) console.log(row);
    }
    return 0;
  }
  const path = join(repoRoot, TEST_WORTH_BASELINE);
  const start = startedFrom(repoRoot, files, read, findings, changed);
  const problems = testWorthProblems(findings, readFileSync(path, "utf8"), start.findings, start.files);
  if (option === "--shrink" && problems.length === 0) {
    writeFileSync(path, baselineOf(findings));
    console.log(`test-worth: ${findings.length} of ${total} tests left`);
    return 0;
  }
  if (problems.length > 0) return report(problems);
  console.log(`test-worth: PASS (${findings.length} of ${total} older tests still to replace${changed ? " in the files this checkout changed" : ""})`);
  return 0;
}

/** The test sources of the commit this change starts from, and the faults in them, or in those of [changed]. */
function startedFrom(repoRoot: string, files: readonly string[], read: (file: string) => string, now: readonly TestFinding[], changed?: ReadonlySet<string>): { files: ReadonlySet<string>; findings: readonly TestFinding[] } {
  const commit = baseCommit(repoRoot);
  if (commit === undefined) return { files: new Set(), findings: [] };
  const texts = readAt(repoRoot, commit, filesAt(repoRoot, commit).filter(isTestSource));
  const unchanged = texts.size === files.length && files.every((file) => texts.get(file) === read(file));
  return { files: new Set(texts.keys()), findings: unchanged ? now : worthlessTests([...texts.keys()], (file) => texts.get(file)!, changed).findings };
}

function report(problems: readonly string[]): number {
  for (const problem of problems) console.error(`  ✗ ${problem}`);
  console.error("test-worth: FAIL");
  return 1;
}
