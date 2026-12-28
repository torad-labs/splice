// The selector against the real module law: what a changed file makes the gate check.
import { describe, expect, test } from "bun:test";
import { gradleModules, moduleOf, readModuleGraph } from "../src/commands/hook.ts";
import { layout } from "../src/lib/repo.ts";
import { select } from "../src/lib/selector.ts";

const { repoRoot } = layout();
const found = gradleModules(repoRoot);
const modules = found.map((m) => m.path);
const graph = readModuleGraph(repoRoot);
const pick = (...changed: string[]) => select({ changed, modules, moduleOf: (file) => moduleOf(found, file), graph });

describe("a changed file selects the checks it affects", () => {
  test("a path the scope file marks full selects every module, and a rule, a lockfile or one module's build file does not", () => {
    for (const path of ["settings.gradle.kts", "build-logic/build.gradle.kts", "build-logic/src/main/kotlin/splice.kotlin-common.gradle.kts"]) {
      const s = pick(path);
      expect(s.full, path).toBe(true);
      expect(s.modules, path).toEqual([...modules].sort());
      expect(s.why, path).toContain(path);
    }
    for (const path of ["quality/detekt/detekt.yml", ".editorconfig", "core/.editorconfig", "features/turns/.editorconfig"]) {
      expect(pick(path), path).toEqual({ modules: [], full: false, docsOnly: false });
    }
    expect(pick("app/src/main/resources/manager-home/.editorconfig").modules).toContain(":app");
    for (const path of ["quality/rules/x.yml", "package.json", "bun.lock", "features/turns/build.gradle.kts", "build-logic/src/test/kotlin/splice/ladder/LadderTableTest.kt"]) {
      const s = pick(path);
      expect(s.full, path).toBe(false);
      expect(s.modules.length, path).toBeLessThan(modules.length);
    }
  });

  test("a push with a catalog entry and a source selects the source's module and the entry's readers", () => {
    const catalog = "gradle/libs.versions.toml";
    const both = select({ changed: [catalog, "features/turns/src/main/kotlin/splice/head/HeadDeps.kt"], modules, moduleOf: (file) => moduleOf(found, file), graph, catalog: { kind: "modules", modules: new Map([[":core", "`guava` changed"]]) } });
    expect(both.modules).toContain(":features-turns");
    expect(both.modules).toContain(":core");
    expect(both.full).toBe(false);
  });

  test("a module the law does not list is not a dependent of every module", () => {
    // Modes consumes the harness; the unrestricted composition root is not in this graph.
    const leaf = pick("features/harness/src/main/kotlin/splice/harness/threads/AgentRounds.kt");
    expect(leaf.modules).not.toContain(":app");
    expect(leaf.modules).toEqual([":features-harness", ":features-modes"]);
  });

});
