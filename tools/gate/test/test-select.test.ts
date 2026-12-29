// File-level test selection: a changed source runs the test files that import it, and what the graph cannot place runs all.
import { afterEach, describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { readLadder } from "../src/commands/hook.ts";
import type { Leg } from "../src/lib/prepush-scope.ts";
import { layout } from "../src/lib/repo.ts";
import { narrowBunTest } from "../src/lib/test-select.ts";

const LEG: Leg = { task: "gateTests", command: ["bun", "test", "tools/gate"], inputs: ["tools/gate/**", "**/*.ts"] };

const trees: string[] = [];
afterEach(() => {
  for (const root of trees.splice(0)) rmSync(root, { recursive: true, force: true });
});

function tree(): string {
  const root = mkdtempSync(join(tmpdir(), "splice-test-select-"));
  trees.push(root);
  const put = (path: string, text: string): void => {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), text);
  };
  put("tools/gate/src/lib/a.ts", "export const a = 1;\n");
  put("tools/gate/src/lib/b.ts", 'import { a } from "./a.ts";\nexport const b = a;\n');
  put("tools/gate/src/lib/c.ts", "export const c = 1;\n");
  put("tools/gate/test/a.test.ts", 'import { a } from "../src/lib/a.ts";\n');
  put("tools/gate/test/b.test.ts", 'import { b } from "../src/lib/b.ts";\n');
  put("tools/gate/test/c.test.ts", 'import { c } from "../src/lib/c.ts";\n');
  put("tools/e2e/src/x.ts", "export const x = 1;\n");
  return root;
}

describe("narrowBunTest", () => {
  test("a changed source runs the test files that import it, directly or through another source", () => {
    const root = tree();
    expect(narrowBunTest(root, LEG, ["tools/gate/src/lib/a.ts"])?.command).toEqual(["bun", "test", "tools/gate/test/a.test.ts", "tools/gate/test/b.test.ts"]);
    expect(narrowBunTest(root, LEG, ["tools/gate/src/lib/c.ts"])?.command).toEqual(["bun", "test", "tools/gate/test/c.test.ts"]);
    // A deleted source still selects what imports it, with or without the extension: that is what the deletion breaks.
    rmSync(join(root, "tools/gate/src/lib/a.ts"));
    writeFileSync(join(root, "tools/gate/test/c.test.ts"), 'import { a } from "../src/lib/a";\n');
    expect(narrowBunTest(root, LEG, ["tools/gate/src/lib/a.ts"])?.command).toEqual(["bun", "test", "tools/gate/test/a.test.ts", "tools/gate/test/b.test.ts", "tools/gate/test/c.test.ts"]);
  });

  test("a changed test file runs itself", () => {
    expect(narrowBunTest(tree(), LEG, ["tools/gate/test/b.test.ts"])?.command).toEqual(["bun", "test", "tools/gate/test/b.test.ts"]);
  });

  test("a file the leg names as its own input, which no import can name, keeps the whole directory", () => {
    // The allowlist's tests read the committed allowlist from the disk, so a change to it must run them.
    const leg: Leg = { ...LEG, inputs: ["tools/gate/src/**", ".github/secret-scan-allow.txt"] };
    expect(narrowBunTest(tree(), leg, [".github/secret-scan-allow.txt"])).toBe(leg);
    // The graph holds .ts files alone, so a .tsx the leg names is no better known.
    const viewer: Leg = { ...LEG, inputs: ["tools/gate/**", ".claude/**"] };
    expect(narrowBunTest(tree(), viewer, [".claude/view.tsx"])).toBe(viewer);
    // A path that only a match-all pattern covers selects nothing, as it selects no leg.
    expect(narrowBunTest(tree(), { ...LEG, inputs: ["**"] }, ["docs/notes.md"])).toBeUndefined();
  });

  test("a source no test imports leaves the leg nothing to run", () => {
    expect(narrowBunTest(tree(), LEG, ["tools/e2e/src/x.ts"])).toBeUndefined();
  });

  test("a bun test leg outside tools/ is returned whole rather than dropped by the tools/ import graph", () => {
    const modsLeg: Leg = { task: "modContractTests", command: ["bun", "test", "./mods"], inputs: ["mods/**"] };
    expect(narrowBunTest(tree(), modsLeg, ["mods/host/host.ts"])).toBe(modsLeg);
  });
});

// The hook's tests judge the hook against a stub gradle. The probes that
// need the real wrapper check gradle's own declarations, not the hook, so a push that changes the hook, or anything the hook
// imports, runs the hook's tests and starts no real gradle. The probes still run when their own file changes, and in the full gate.
describe("a change to the hook runs its tests on a stub gradle, never the real one", () => {
  const { repoRoot } = layout();
  const gateTests = readLadder(repoRoot).find((leg) => leg.task === "gateTests");
  /** The test files the pre-push gateTests leg runs for a push that changes [changed]. */
  const selected = (changed: readonly string[]): string[] => {
    if (gateTests === undefined) throw new Error("the ladder has no gateTests row");
    return (narrowBunTest(repoRoot, gateTests, changed)?.command ?? []).slice(2).filter((arg) => !arg.startsWith("--"));
  };
  /** A scratch repository reaches the repository's real gradle only through a link to its wrapper. */
  const runsRealGradle = (file: string): boolean => /join\(repoRoot, ["']gradlew["']\)/.test(readFileSync(join(repoRoot, file), "utf8"));

  test("a change to the hook or to what it imports selects the hook's tests, and no test file that runs real gradle", () => {
    for (const source of ["tools/gate/src/commands/hook.ts", "tools/gate/src/lib/prepush-tree.ts", "tools/gate/src/lib/slot.ts"]) {
      const files = selected([source]);
      expect(files, source).toContain("tools/gate/test/git-hooks.test.ts");
      expect(files.filter(runsRealGradle), source).toEqual([]);
    }
  });

  test("the CLI's write-hook tests run once even though they spawn the entry point rather than importing it", () => {
    const hook = "tools/gate/test/hook.test.ts";
    for (const source of ["tools/gate/index.ts", "tools/gate/src/lib/hook.ts", hook]) {
      expect(selected([source]).filter(path => path === hook)).toEqual([hook]);
    }
  });

});
