// Red-green proof for the typecheck wall (src/lib/typecheck.ts).
//
// Every arm builds a fixture repository, asserts its SETUP took (the file is tracked, the error is
// really there), then grades it with the real native compiler this repository pins. An arm that
// grades a mutation it did not make is the failure this wall family exists to catch.
import { describe, expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { type TypecheckConfig, WallError, loadConfig, trackedSources, wall } from "../src/lib/typecheck.ts";
import { layout } from "../src/lib/repo.ts";
import { git } from "./git.ts";

const COMPILER = loadConfig(layout().repoRoot).compiler;
const TSCONFIG = JSON.stringify({ compilerOptions: { strict: true, noEmit: true, types: [], lib: ["ESNext"] }, include: ["src/**/*.ts"] });
const CLEAN = "export const n: number = 1;\n";
const BROKEN = 'export const n: number = "one";\n'; // exactly one TS2322

function write(root: string, path: string, text: string) {
  mkdirSync(dirname(join(root, path)), { recursive: true });
  writeFileSync(join(root, path), text);
}

function fixture(files: Record<string, string>): string {
  const root = mkdtempSync(join(tmpdir(), "typecheck-"));
  git(root, "init", "-q");
  // The wall runs the compiler by its command (bunx --no-install tsc), which resolves from the tree's node_modules: the
  // fixture borrows this repository's, so it grades with the compiler the repository pins, and git ignores the link.
  symlinkSync(join(layout().repoRoot, "node_modules"), join(root, "node_modules"));
  write(root, ".gitignore", "node_modules\n");
  write(root, "tsconfig.json", TSCONFIG);
  for (const [p, t] of Object.entries(files)) write(root, p, t);
  git(root, "add", "-A");
  return root;
}

function config(over: Partial<TypecheckConfig> = {}): TypecheckConfig {
  return { compiler: COMPILER, programs: ["tsconfig.json"], excused: {}, baseline: {}, ...over };
}

function grade(files: Record<string, string>, over: Partial<TypecheckConfig>, setupOk: (root: string) => boolean) {
  const root = fixture(files);
  try {
    expect(setupOk(root), "SETUP did not take; the arm would grade nothing").toBe(true);
    return wall(root, config(over));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

const tracks = (...paths: string[]) => (root: string) => paths.every((p) => trackedSources(root).includes(p));

describe("typecheck wall", () => {
  test("the same file excused with a reason -> green; excused with no reason -> red", () => {
    const files = { "src/a.ts": CLEAN, "other/b.ts": CLEAN };
    expect(grade(files, { excused: { "other/b.ts": "generated" } }, tracks("other/b.ts")).problems).toEqual([]);
    expect(grade(files, { excused: { "other/b.ts": " " } }, tracks("other/b.ts")).problems.join("\n")).toContain("carries no reason");
  });

  test("an excuse for a file a program now loads -> red (stale)", () => {
    const r = grade({ "src/a.ts": CLEAN }, { excused: { "src/a.ts": "was outside" } }, tracks("src/a.ts"));
    expect(r.problems.join("\n")).toContain("stale excuse src/a.ts");
  });

  test("a new type error -> red, with the diagnostic printed", () => {
    const r = grade({ "src/a.ts": BROKEN }, {}, tracks("src/a.ts"));
    const text = r.problems.join("\n");
    expect(text).toContain("new type errors in src/a.ts: 1 (baseline 0)");
    expect(text).toContain("TS2322");
  });

  test("the error at its baseline -> green; one more than the baseline -> red", () => {
    const two = BROKEN + 'export const m: string = 2;\n';
    expect(grade({ "src/a.ts": BROKEN }, { baseline: { "src/a.ts": 1 } }, tracks("src/a.ts")).problems).toEqual([]);
    expect(grade({ "src/a.ts": two }, { baseline: { "src/a.ts": 1 } }, tracks("src/a.ts")).problems.join("\n"))
      .toContain("new type errors in src/a.ts: 2 (baseline 1)");
  });

  test("fewer errors than the baseline -> red until the baseline is lowered (it may only shrink)", () => {
    const r = grade({ "src/a.ts": CLEAN }, { baseline: { "src/a.ts": 1 } }, tracks("src/a.ts"));
    expect(r.problems.join("\n")).toContain("ratchet src/a.ts: 0 errors, baseline 1");
  });

  test("a baseline entry for a file that is gone -> red (stale)", () => {
    const r = grade({ "src/a.ts": CLEAN }, { baseline: { "src/gone.ts": 3 } }, tracks("src/a.ts"));
    expect(r.problems.join("\n")).toContain("stale baseline src/gone.ts");
  });

  test("an untracked scratch file with errors is not the gate's business", () => {
    const root = fixture({ "src/a.ts": CLEAN });
    try {
      write(root, "src/scratch.ts", BROKEN);
      expect(trackedSources(root)).not.toContain("src/scratch.ts");
      expect(wall(root, config()).problems).toEqual([]);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("a compiler that ran on another machine lists that machine's copy of the tree, and its files still count", () => {
    const root = fixture({ "src/a.ts": CLEAN, "other/b.ts": CLEAN });
    try {
      // The host's bunx may send tsc to another machine, which lists each file under its own copy of the tree.
      rmSync(join(root, "node_modules"));
      const elsewhere = "node_modules/.bin/elsewhere-tsc";
      write(root, elsewhere, "#!/bin/sh\necho /Users/someone/remote-builds/tree-0123/src/a.ts\n");
      chmodSync(join(root, elsewhere), 0o755);
      expect(trackedSources(root)).toEqual(["other/b.ts", "src/a.ts"]);
      const problems = wall(root, config({ compiler: "elsewhere-tsc" })).problems.join("\n");
      expect(problems).not.toContain("src/a.ts");
      expect(problems).toContain("uncovered other/b.ts");
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("an error that machine reports under its own copy of the tree is this tree's error, counted once", () => {
    const root = fixture({ "src/a.ts": CLEAN });
    try {
      rmSync(join(root, "node_modules"));
      const elsewhere = "node_modules/.bin/elsewhere-tsc";
      // Two programs load the file, each compiled in a copy of its own; an installed library's error is nobody's here.
      write(root, elsewhere, `#!/bin/sh
for last; do :; done
copy="/Users/someone/remote-builds/$last"
echo "$copy/src/a.ts(1,14): error TS2322: Type 'string' is not assignable to type 'number'."
echo "$copy/node_modules/x/src/a.ts(1,1): error TS1005: ';' expected."
echo "$copy/src/a.ts"
exit 2
`);
      chmodSync(join(root, elsewhere), 0o755);
      const { problems } = wall(root, config({ compiler: "elsewhere-tsc", programs: ["one", "two"] }));
      expect(problems).toHaveLength(1);
      expect(problems[0]).toContain("new type errors in src/a.ts: 1 (baseline 0)");
      expect(problems[0]).toContain("TS2322");
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("a census that cannot run is exit 2, never a pass", () => {
    for (const over of [{ programs: ["missing/tsconfig.json"] }, { compiler: "no-such-typescript-compiler" }]) {
      const root = fixture({ "src/a.ts": CLEAN });
      try {
        expect(() => wall(root, config(over))).toThrow(WallError);
      } finally {
        rmSync(root, { recursive: true, force: true });
      }
    }
  });

  // Every program's tsc over the whole tree: 4.2 s of CPU and 7.9 s of wall at load 56 (2026-09-24),
  // past bun's 5 s default, so the budget is stated rather than inherited.
  test("this repository: every tracked .ts is covered and no file is above its baseline", () => {
    const r = wall(layout().repoRoot);
    expect(r.problems).toEqual([]);
  }, 60_000);
});
