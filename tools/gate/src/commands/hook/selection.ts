import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { type ModuleGraph, parseModuleGraph } from "../../lib/selector.ts";
import { modeFolders } from "../../lib/modes.ts";
import { confineTo, type ImpactInput, testImpact, type TestImpact } from "../../lib/test-impact.ts";
import { type CatalogText } from "../../lib/catalog-scope.ts";
import { fullRule, repoScope } from "../../lib/scope.ts";
import { ZERO_SHA, git, type PushedRef, judgedBase } from "./refs.ts";
import { errorText } from "./legs.ts";

export const KOTLIN = /\.kts?$/;
/** A root script: configuration evaluates it, so the `help` task checks it. */
const ROOT_SCRIPT = /^[^/]+\.gradle\.kts$/;
/** build-logic's own sources: main is what its compile checks, test is what its test compile checks, and its build
 *  scripts are checked by the configuration pass. Any other path under build-logic has no check. */
const BUILD_LOGIC_MAIN = /^build-logic\/src\/main\//;
const BUILD_LOGIC_TEST = /^build-logic\/src\/test\//;
const BUILD_LOGIC_SCRIPT = /^build-logic\/[^/]+\.gradle\.kts$/;
const ROOT_SCRIPT_TASKS = ["help"];

export interface GradleModule {
  readonly path: string;
  readonly dir: string;
}

/** The gradle projects of settings.gradle.kts, each with its directory, the modes its folder listing includes among them. */
export function gradleModules(root: string): GradleModule[] {
  const settings = join(root, "settings.gradle.kts");
  if (!existsSync(settings)) return [];
  const re = /project\("([^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g;
  const modules: GradleModule[] = [];
  for (const m of readFileSync(settings, "utf8").matchAll(re)) {
    modules.push({ path: m[1] ?? "", dir: (m[2] ?? "").replace(/\/$/, "") });
  }
  for (const folder of modeFolders(root)) modules.push({ path: `:modes-${folder}`, dir: `modes/${folder}` });
  return modules;
}

/** The gradle project a repo-relative file belongs to: the module with the longest directory prefix. */
export function moduleOf(modules: readonly GradleModule[], file: string): string | undefined {
  let best: GradleModule | undefined;
  for (const m of modules) {
    if (file.startsWith(`${m.dir}/`) && (best === undefined || m.dir.length > best.dir.length)) best = m;
  }
  return best?.path;
}

/** The gradle tasks that check one Kotlin file, or undefined when no check covers it. */
export function checksFor(modules: readonly GradleModule[], file: string): string[] | undefined {
  const module = moduleOf(modules, file);
  if (module !== undefined) return [`${module}:compileKotlin`, `${module}:compileTestKotlin`, `${module}:detekt`, `${module}:ktlintCheck`];
  if (BUILD_LOGIC_MAIN.test(file)) return ["build-logic:compileKotlin"];
  if (BUILD_LOGIC_TEST.test(file)) return ["build-logic:compileTestKotlin"];
  if (BUILD_LOGIC_SCRIPT.test(file)) return ["build-logic:help"];
  if (file.startsWith("build-logic/")) return undefined;
  if (ROOT_SCRIPT.test(file)) return [...ROOT_SCRIPT_TASKS];
  return undefined;
}

const SHA = /^[0-9a-f]{40}$/;
const RESERVED_BRANCH = /^(?:main|master|prod(?:uction)?|releases?|gh-readonly-queue|v?\d+)(?:[\/._-]|$)/i;

/** The hook may leave only a narrowed dependent suite to PR CI. CI checks the net change against main, not
 *  just the last push: a revert can disappear from that diff, or an earlier commit can touch the dependent. */
export function deferredUnits(
  root: string,
  ref: PushedRef | undefined,
  modules: readonly GradleModule[],
  changed: readonly string[],
  impact: TestImpact | undefined,
): string[] {
  if (!ref?.singleCanonical || impact?.mode !== "selected" || !changed.length) return [];
  const branch = ref.remoteRef.replace(/^refs\/heads\//, "");
  if (!branch || branch === ref.remoteRef || RESERVED_BRANCH.test(branch) || git(root, ["check-ref-format", ref.remoteRef]).status !== 0) return [];
  if (!SHA.test(ref.tip) || !SHA.test(ref.remote) || ref.remote === ref.tip) return [];
  const explicit = /^[0-9a-f]{7,40}$/.test(ref.local) && ref.tip.startsWith(ref.local);
  if (!explicit && ref.local !== "HEAD" && (!ref.local.startsWith("refs/heads/") || RESERVED_BRANCH.test(ref.local.slice("refs/heads/".length)))) return [];

  const bases = git(root, ["merge-base", "--all", "refs/remotes/origin/main", ref.tip]);
  const main = bases.stdout.toString().trim();
  if (bases.status !== 0 || !SHA.test(main)) return [];
  const base = judgedBase(root, ref).sha;
  if (ZERO_SHA.test(ref.remote)) {
    if (base !== main) return [];
  } else if (base !== ref.remote || git(root, ["merge-base", "--is-ancestor", ref.remote, ref.tip]).status !== 0) return [];

  let net = changed;
  if (main !== base) {
    const diff = git(root, ["diff", "--name-only", "--no-renames", "-z", main, ref.tip]);
    if (diff.status !== 0) return [];
    net = diff.stdout.toString().split("\0").filter(Boolean);
    if (!changed.every((path) => net.includes(path))) return [];
  }
  const touched = new Set<string>();
  const rules = repoScope();
  for (const path of net) {
    const owner = moduleOf(modules, path);
    const module = modules.find((m) => m.path === owner);
    if (!module || fullRule(path, rules) || !/^src\/(main|test)\/kotlin\/.+\.kt$/.test(path.slice(module.dir.length + 1))) return [];
    touched.add(module.path);
  }
  const deferred: string[] = [];
  for (const [module, plan] of impact.modules) {
    if (plan.kind === "all") return [];
    if (plan.kind === "classes" && !plan.keeper && !touched.has(module)) deferred.push(module);
  }
  return deferred;
}

/**
 * The unit test classes this push can affect, read from the build tree: the pushed commit is checked out there, and each changed
 * path's text before the push comes from the commit the push is judged against. The answer is confined to the modules whose check
 * the scope requests, so the selection narrows the test run the gate already does and never adds to it (test-impact.ts).
 *
 * A tree the selection cannot read falls back to the full suite and says so: a push runs more tests than it needs, never fewer.
 */
export function testSelection(
  tree: string,
  repoRoot: string,
  refs: readonly PushedRef[],
  modules: readonly GradleModule[],
  graph: ModuleGraph,
  changed: readonly string[],
  checked: readonly string[],
): TestImpact {
  try {
    const listed = git(tree, ["ls-files", "-sz"]);
    if (listed.status !== 0) throw new Error(`git ls-files in the build tree failed: ${listed.stderr.toString().trim()}`);
    const paths: string[] = [];
    for (const entry of listed.stdout.toString("utf8").split("\0")) {
      const at = entry.indexOf("\t");
      // A gitlink is another repository's commit, not a text: its mode is 160000 and its path is a directory here.
      if (at > 0 && !entry.startsWith("160000")) paths.push(entry.slice(at + 1));
    }
    const input: ImpactInput = {
      modules,
      graph,
      changed,
      tree: {
        paths,
        read: (path) => readFileSync(join(tree, path), "utf8"),
        before: (path) => textBefore(repoRoot, refs, path),
      },
    };
    return confineTo(testImpact(input), checked);
  } catch (error) {
    return { mode: "full", why: `the selection could not read the build tree: ${errorText(error)}` };
  }
}

/** A path's text in the commit a pushed ref moves from, for a path the push deleted; undefined when no ref's base holds it. */
export function textBefore(root: string, refs: readonly PushedRef[], path: string): string | undefined {
  for (const ref of refs) {
    const shown = git(root, ["show", `${judgedBase(root, ref).sha}:${path}`]);
    if (shown.status === 0) return shown.stdout.toString("utf8");
  }
  return undefined;
}

/** The build texts of the judged tree: every gradle script outside a source set's resources, and build-logic's sources, each with
 *  the module it configures (undefined for the root build, settings and build-logic). The same set test-impact.ts scans. */
export function buildTextsIn(root: string, modules: readonly GradleModule[]): CatalogText[] {
  const listed = git(root, ["ls-files", "-z"]);
  if (listed.status !== 0) throw new Error(`git ls-files in the build tree failed: ${listed.stderr.trim()}`);
  const texts: CatalogText[] = [];
  for (const path of listed.stdout.toString("utf8").split("\0")) {
    if (path === "") continue;
    const script = /\.gradle(\.kts)?$/.test(path) && !/(^|\/)src\/[^/]+\/resources\//.test(path);
    const logic = /^(build-logic|buildSrc)\//.test(path) && /\.(kt|kts|java)$/.test(path);
    if (!script && !logic) continue;
    texts.push({ path, module: logic ? undefined : moduleOf(modules, path), text: readFileSync(join(root, path), "utf8") });
  }
  return texts;
}

/** The module law, read from the file the build enforces. */
export function readModuleGraph(root: string): ReturnType<typeof parseModuleGraph> {
  return parseModuleGraph(readFileSync(join(root, "gradle", "module-law.txt"), "utf8"));
}
