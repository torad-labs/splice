// NEW: Oct 10, 2026 — the commit's own ktlint and detekt: which files they take, what they print, and that the real
// linters, at the catalog's versions, refuse a staged file the module checks would refuse.
import { describe, expect, test } from "bun:test";
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { lintable, lintVerdict, stagedLinters } from "../src/lib/lint-staged.ts";
import { layout } from "../src/lib/repo.ts";
import { exitStatusOf } from "../src/lib/status.ts";

describe("which staged files the linters take", () => {
  test("module Kotlin and module scripts, not a root script or other files", () => {
    expect(lintable("core/src/main/kotlin/A.kt")).toBe(true);
    expect(lintable("build-logic/src/main/kotlin/splice.kotlin-common.gradle.kts")).toBe(true);
    expect(lintable("build.gradle.kts")).toBe(false);
    expect(lintable("README.md")).toBe(false);
  });

});

describe("what the linters' exits come to", () => {
  const quiet = { status: 0, output: "" };
  const long = "core/A.kt:3:1: Exceeded max line length (120) (standard:max-line-length)";

  test("a findings exit with findings under the mirror is those findings", () => {
    expect(lintVerdict({ status: 1, output: `/m/${long}\n` }, quiet, "/m")).toEqual({ findings: [{ tool: "ktlint", line: long }] });
  });

  test("a findings exit that names no finding under the mirror is a linter that did not judge, never a pass", () => {
    // The Mac's commit-time ktlint printed its findings under /private/var/… for a mirror under /var/…, and passed.
    expect(lintVerdict({ status: 1, output: `/private/m/${long}\n` }, quiet, "/m")).toHaveProperty("error");
    expect(lintVerdict(quiet, { status: 2, output: "/elsewhere/core/A.kt:3:1: too long [MaxLineLength]\n" }, "/m")).toHaveProperty("error");
  });
});

describe("the real linters over a mirrored file", () => {
  const root = layout().repoRoot;
  const mirrored = (source: string): { dir: string; file: string } => {
    const dir = mkdtempSync(join(tmpdir(), "splice-lint-test-"));
    const file = "core/src/main/kotlin/splice/core/Probe.kt";
    mkdirSync(dirname(join(dir, file)), { recursive: true });
    writeFileSync(join(dir, file), source);
    copyFileSync(join(root, ".editorconfig"), join(dir, ".editorconfig"));
    return { dir, file };
  };

  test("a clean file passes both, a long line and a blank-line run are named", async () => {
    const clean = mirrored("package splice.core\n\npublic class Probe {\n    public fun ok(value: Int): Int = value + 1\n}\n");
    const bad = mirrored(`package splice.core\n\n\n\npublic class Probe {\n    public val long: String = "${"x".repeat(120)}"\n}\n`);
    try {
      const lint = stagedLinters(root);
      expect(await lint(clean.dir, [clean.file])).toEqual({ findings: [] });
      const verdict = await lint(bad.dir, [bad.file]);
      if ("error" in verdict) throw new Error(verdict.error);
      const text = verdict.findings.map((f) => `${f.tool} ${f.line}`).join("\n");
      expect(text).toContain("max-line-length");
      expect(text).toContain("no-consecutive-blank-lines");
      expect(text).toContain("MaxLineLength");
    } finally {
      rmSync(clean.dir, { recursive: true, force: true });
      rmSync(bad.dir, { recursive: true, force: true });
    }
  }, 60_000);
});

describe("the linters over a tree, run as a process with a stand-in java", () => {
  const src = join(import.meta.dir, "..", "src");
  /** A tree whose catalog is [catalog], and a JDK 21 home whose java names one ktlint finding for each file it is handed. */
  const linted = (catalog: string, script: readonly string[]): { status: number; stdout: string; stderr: string } => {
    const home = mkdtempSync(join(tmpdir(), "splice-lint-java-"));
    try {
      const tree = join(home, "tree");
      mkdirSync(join(tree, "gradle"), { recursive: true });
      mkdirSync(join(home, "jdk", "bin"), { recursive: true });
      writeFileSync(join(tree, "gradle", "libs.versions.toml"), catalog);
      writeFileSync(join(tree, "files.json"), '["core/A.kt"]');
      writeFileSync(
        join(home, "jdk", "bin", "java"),
        '#!/bin/sh\nif [ "$1" = -version ]; then echo \'openjdk version "21.0.4"\' >&2; exit 0; fi\nshift 2\nfor file in "$@"; do echo "$PWD/$file:1:1: named"; done\nexit 1\n',
        { mode: 0o755 },
      );
      writeFileSync(join(home, "jdk", "bin", "javac"), "#!/bin/sh\n", { mode: 0o755 });
      const proc = Bun.spawnSync([process.execPath, ...script], {
        cwd: tree,
        env: { ...process.env, JAVA_HOME: join(home, "jdk") },
        stdout: "pipe",
        stderr: "pipe",
      });
      return { status: exitStatusOf(proc), stdout: proc.stdout.toString(), stderr: proc.stderr.toString() };
    } finally {
      rmSync(home, { recursive: true, force: true });
    }
  };

  test("a linter's version is the one [versions] names, in either quote, never another table's entry of that name", () => {
    const catalog = '[libraries]\nktlint = "group:artifact:1"\ndetekt = "group:artifact:2"\n\n[versions]\ndetekt = \'9.9.8\'\nktlint = \'9.9.9\'\n';
    const { status, stderr } = linted(catalog, [join(src, "lint-tree.ts"), "files.json"]);
    expect(stderr).toContain("the catalog names ktlint 9.9.9, which has no sha256");
    expect(status).toBe(2);
    expect(linted('[libraries]\nktlint = "group:artifact:1"\n', [join(src, "lint-tree.ts"), "files.json"]).stderr).toContain("names no ktlint or no detekt version");
  });

  test("a push that changes more Kotlin paths than one spawn can hold still has every one of them linted", () => {
    // 1,600 paths of 4,000 bytes: past Linux's largest argument list, which is 6 MiB whatever the stack limit.
    const script = `
      import { ktlintOver } from ${JSON.stringify(join(src, "lib", "lint-staged.ts"))};
      const files = Array.from({ length: 1600 }, (_, n) => \`core/\${String(n).padStart(3992, "a")}.kt\`);
      const verdict = await ktlintOver(process.cwd(), files);
      console.log("error" in verdict ? verdict.error.slice(0, 200) : new Set(verdict.findings.map((finding) => finding.line)).size);
    `;
    expect(linted('[versions]\nktlint = "1.8.0"\n', ["-e", script]).stdout.trim()).toBe("1600");
  }, 60_000);
});
