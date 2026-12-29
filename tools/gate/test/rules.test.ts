// `gate rules` is the ONE entry for the ast-grep walls: package.json's gate:rules is this verb, so
// there is no second spelling of the legs to drift from. The two ast-grep invocations the npm script
// used to spell are pinned here literally, as the pinned ast-grep receives them.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { astGrepBin } from "../src/lib/astgrep.ts";
import { layout } from "../src/lib/repo.ts";
import { standInScanner } from "./gate-checkout.ts";

const { repoRoot } = layout();
const made: string[] = [];
afterAll(() => made.forEach((dir) => rmSync(dir, { recursive: true, force: true })));
function checkout(...args: Parameters<typeof standInScanner>) {
  const one = standInScanner(...args);
  made.push(one.dir);
  return one;
}

const CONFIG = "ruleDirs:\n  - quality/rules/kotlin\nutilDirs:\n  - quality/rules/utils\n";
const rule = (id: string) => `id: ${id}\nlanguage: kotlin\nseverity: error\nmessage: m\nrule:\n  pattern: neverCalled()\n`;

describe("gate rules", () => {
  test("runs the two ast-grep invocations the npm script used to spell, in order", () => {
    // The cases fail here, so the run ends after both; the scan fails too once the file scan-fails exists.
    const { dir, gate } = checkout({ "sgconfig.yml": CONFIG }, 'echo "$*" >> calls\n[ "$1" = scan ] && [ ! -e scan-fails ]');
    const calls = (...args: string[]): string[] => {
      rmSync(join(dir, "calls"), { force: true });
      expect(gate("rules", ...args).status).toBe(1);
      return existsSync(join(dir, "calls")) ? readFileSync(join(dir, "calls"), "utf8").trim().split("\n") : [];
    };
    expect(calls()).toEqual(["scan --threads 4", "test --skip-snapshot-tests"]);
    expect(calls("--tests")).toEqual(["test --skip-snapshot-tests"]);
    writeFileSync(join(dir, "scan-fails"), "");
    expect(calls()).toEqual(["scan --threads 4"]);
  });

  // Root lists anything, so the arm needs a user.
  test.skipIf(process.getuid?.() === 0)("a rule directory that cannot be listed fails the run by name, not as one with no rules", () => {
    const { dir, gate } = checkout({ "sgconfig.yml": CONFIG, "quality/rules/kotlin/a.yml": rule("kt-a"), "quality/rules/locked/b.yml": rule("kt-b") });
    const locked = join(dir, "quality/rules/locked");
    chmodSync(locked, 0o000);
    try {
      const ran = gate("rules");
      expect(ran.status).not.toBe(0);
      expect(ran.stderr).toContain("quality/rules/locked");
      expect(ran.stdout).not.toContain("rule-routing: PASS");
    } finally {
      chmodSync(locked, 0o755);
    }
  });

  test("a single-source rule counts wherever ast-grep loads it from: a subdirectory, and the second document of a file", () => {
    const util = "quality/rules/utils/single-source-declaration.yml";
    const guarded = `id: kt-no-guarded
language: kotlin
severity: error
message: guarded
rule:
  all:
    - kind: string_literal
    - has:
        kind: string_content
        regex: '^guarded$'
    - not:
        inside:
          matches: single-source-declaration
          stopBy: end
`;
    const { gate } = checkout({
      "sgconfig.yml": CONFIG,
      [util]: readFileSync(join(repoRoot, util), "utf8"),
      "quality/rules/kotlin/nested/two.yml": `${rule("kt-first")}---\n${guarded}`,
      "src/A.kt": 'const val A = "guarded"\n',
      "src/B.kt": 'const val B = "guarded"\n',
    }, `[ "$1" = test ] || PATH="${process.env.PATH}" exec "${astGrepBin(repoRoot)}" "$@"`);
    const ran = gate("rules");
    expect(ran.stderr).toMatch(/kt-no-guarded: .* is declared 2 times \(src\/A\.kt:1, src\/B\.kt:1\)/);
    expect(ran.stderr).toContain("single-source: FAIL");
    expect(ran.status).toBe(1);
  });
});
