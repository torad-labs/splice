import { readFileSync } from "node:fs";
import { join } from "node:path";
import { gradleModules, moduleOf, readLadder, readModuleGraph } from "../commands/hook.ts";
import { changesSince, git } from "../commands/hook/refs.ts";
import { outsideLawInputs, scanSource } from "./kotlin-source.ts";
import type { GradleModule } from "./modes.ts";
import { APP_CHECK, PACKAGED_TEST } from "./packaged-worker.ts";
import { type OutsideReaders, prePushScope } from "./prepush-scope.ts";
import { kotlinSource, sameCode } from "./same-code.ts";
import { docsRule, fullRule, lintRule, repoScope, type ScopeRules } from "./scope.ts";
import { declaredProjectDeps } from "./project-deps.ts";
import { namesPath, pathNamed } from "./test-impact.ts";

interface BuildScript {
  readonly module: GradleModule;
  readonly path: string;
  readonly text: string;
}

/** Who reads the [changed] paths outside its own folder, as each module's build script names them. A path named for a law task
 *  alone, or only through a literal that names whole modules (`core` in the public-source law's roots), is the law suites' to
 *  judge: the module graph already holds what one module takes from another. So is every path when the script hands its laws
 *  every tracked file. */
function outsideReaders(scripts: readonly BuildScript[], changed: readonly string[], scope: ScopeRules): OutsideReaders {
  const namesModules = (literal: string): boolean => {
    const named = pathNamed(literal);
    return scripts.some(({ module }) => module.dir === named || module.dir.startsWith(`${named}/`));
  };
  const modules = new Map<string, string>();
  let law: string | undefined;
  for (const { module, path: script, text } of scripts) {
    const read = scanSource(text, `${script}.kt`).strings;
    const built = outsideLawInputs(text).filter((literal) => !namesModules(literal));
    const readsTracked = text.includes("splice.lawsuite.ReadSet.trackedProvider(");
    for (const path of changed) {
      if (path.startsWith(`${module.dir}/`) || docsRule(path, scope) !== undefined) continue;
      const why = `${path} is read by ${script}`;
      // The compiler plugin points its detekt task at this config. App and architecture
      // read it as a law input; lawSuites includes :quality-architecture:test.
      const lintOnly = lintRule(path, scope)?.task === "detekt" && [":quality-compiler-plugin", ":quality-architecture", ":app"].includes(module.path);
      if (!lintOnly && namesPath(built, path)) modules.set(module.path, why);
      else if (readsTracked || namesPath(read, path)) law ??= why;
    }
  }
  return { modules, law };
}

/** The planner and the independent platform workflow must agree on what changed. Compare
 *  only known module sources, using regular files in the tested merge and its actual base. */
export function ciChanges(root: string, base: string) {
  const changes = changesSince(root, base);
  const modules = gradleModules(root);
  const blob = (id: string): string | undefined => {
    const result = git(root, ["cat-file", "blob", id]);
    if (result.status === 0) return result.stdout.toString("utf8");
    console.warn(`Cannot compare Kotlin blob ${id}, keeping checks: ${result.stderr.trim()}`);
    return undefined;
  };
  const comments = new Set<string>();
  for (const { path, before, after } of changes) {
    if (!before || !after || !path.endsWith(".kt") || fullRule(path)) continue;
    if (!modules.some((module) => kotlinSource(path, module.dir))) continue;
    if (sameCode(blob(before), blob(after), path)) comments.add(path);
  }
  return { changed: changes.map(({ path }) => path), comments };
}

/** CI must include test/fixture consumers, unrestricted modules such as App, and the modules and laws that read a changed file
 *  from outside its folder. */
export function ciSelection(root: string, changed: readonly string[], comments: ReadonlySet<string> = new Set()) {
  const modules = gradleModules(root);
  // Ordinary test classes are private to their project. Test fixtures are exported;
  // keep the complete dependency graph for them and any mixed or unknown diff.
  const privateTestsOnly = changed.every(file =>
    modules.some(module => file.startsWith(module.dir + "/src/test/kotlin/")),
  );
  const scripts = modules.map((module): BuildScript => {
    const path = `${module.dir}/build.gradle.kts`;
    return { module, path, text: readFileSync(join(root, path), "utf8") };
  });
  const declared = readModuleGraph(root);
  const graph = new Map(scripts.map(({ module, text }) => [module.path, [...new Set([
    ...(declared.get(module.path) ?? []),
    ...declaredProjectDeps(text, true),
  ])]]));
  const scope = repoScope();
  const executionInputs = ["tools/gate/ci.init.gradle", "tools/gate/src/ci/**", "tools/gate/src/ci-coverage/**", "tools/gate/src/commands/ci.ts", "tools/gate/config/ci-*.json", ".github/workflows/ci.yml", ".github/workflows/coverage.yml", ".github/actions/**"];
  const selected = prePushScope({
    scope: { ...scope, full: [...scope.full, ...executionInputs.map((glob) => ({ glob, why: "changes how CI executes module checks" }))] },
    legs: readLadder(root), modules: modules.map((module) => module.path),
    moduleOf: (file) => moduleOf(modules, file), changed, graph: privateTestsOnly ? undefined : graph,
    readers: outsideReaders(scripts, changed, scope),
  });
  // Keep the unfiltered PR suites and every matching ladder row. Only the packaged rerun
  // can be dropped, and never on the narrower pre-push worker-dependency judgement.
  if (selected.gradle.includes(APP_CHECK) && comments.size && changed.every((path) => comments.has(path) || docsRule(path, scope))) {
    return {
      ...selected,
      gradle: [...selected.gradle, `--exclude-task=${PACKAGED_TEST}`],
      summary: `${selected.summary}; ${PACKAGED_TEST} skipped: only comments, spacing and prose changed`,
    };
  }
  return selected;
}
