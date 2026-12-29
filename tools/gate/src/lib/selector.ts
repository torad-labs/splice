// The selector: one changed-file set in, the modules it affects out. Pre-commit, pre-push and the pull-request run all
// ask this file, so "what does this change touch" has one answer. Pure: callers read the diff, the module list, the
// module law and tools/gate/config/scope.json, and nothing here starts a process.
//
// A module is selected when a changed path is one of its files, or when it depends on a selected module. The edges are
// the module law, plus the main project dependencies an unlisted module's build script declares (project-deps.ts):
// :app is unlisted, and it is a dependent of the modules it names, not of every module. A path scope.json marks `full`
// selects every module, because every module's build reads it. A version catalog (scope.json `catalog`) selects the
// modules whose build scripts read the entries the push changed, as the caller read them (catalog-scope.ts); given no
// reading, it selects every module, since what changed in it is unknown. A module whose build script reads a changed path of
// another folder is selected when the caller read the scripts (ci-selection.ts). A push whose every path is `docs` selects none.

import type { CatalogImpact } from "./catalog-scope.ts";
import { catalogRule, docsRule, fullRule, lintRule, type ScopeRules, repoScope } from "./scope.ts";

/** The module law as a graph: each module to the project modules its main configurations may depend on. */
export type ModuleGraph = ReadonlyMap<string, readonly string[]>;

/**
 * The module law as read: a line whose module ends in `*` (`:modes-*`) governs every module whose path starts with what
 * comes before it, unless the law names that module exactly. Every lookup resolves that rule, so a mode is a module of
 * the law the moment its folder exists, with no line of its own.
 */
class LawGraph extends Map<string, readonly string[]> {
  override get(module: string): readonly string[] | undefined {
    const exact = super.get(module);
    if (exact !== undefined) return exact;
    for (const [key, deps] of this) if (key.endsWith("*") && module.startsWith(key.slice(0, -1))) return deps;
    return undefined;
  }

  override has(module: string): boolean {
    return this.get(module) !== undefined;
  }
}

/** The module that owns [path]: the one with the longest directory prefix. */
export function ownerOf<M extends { readonly dir: string }>(modules: readonly M[], path: string): M | undefined {
  let best: M | undefined;
  for (const module of modules) {
    if (path.startsWith(`${module.dir}/`) && (best === undefined || module.dir.length > best.dir.length)) best = module;
  }
  return best;
}

/** Parses gradle/module-law.txt, whose lines are `<module> -> <dep> <dep>`; `#` lines and blanks are skipped. */
export function parseModuleGraph(text: string): ModuleGraph {
  const graph = new LawGraph();
  for (const raw of text.split("\n")) {
    const line = raw.trim();
    if (line === "" || line.startsWith("#")) continue;
    const arrow = line.indexOf("->");
    if (arrow < 0) continue;
    graph.set(line.slice(0, arrow).trim(), line.slice(arrow + 2).trim().split(/\s+/).filter((dep) => dep !== ""));
  }
  return graph;
}

/** [changed] and every module that depends on one of them, directly or through others. A module the graph does not
 *  list depends on nothing: the caller adds the edges its build script declares before asking. */
export function withDependents(changed: ReadonlySet<string>, modules: readonly string[], graph: ModuleGraph): string[] {
  const selected = new Set(changed);
  let grew = changed.size > 0;
  while (grew) {
    grew = false;
    for (const module of modules) {
      if (selected.has(module)) continue;
      const deps = graph.get(module);
      if (deps !== undefined && deps.some((dep) => selected.has(dep))) {
        selected.add(module);
        grew = true;
      }
    }
  }
  return [...selected].sort();
}

export interface Selection {
  /** The modules whose `check` the change affects, sorted. */
  readonly modules: readonly string[];
  /** True when a scope.json `full` path changed, so every module is selected. */
  readonly full: boolean;
  /** True when every changed path is prose no law reads, so no gradle module runs. */
  readonly docsOnly: boolean;
  /** Why [full] is set: the path and the rule's reason. Absent otherwise. */
  readonly why?: string;
  /** The modules selected for what their build script reads, a changed catalog entry or a path outside them, each with why. */
  readonly reasons?: ReadonlyMap<string, string>;
}

export interface SelectInput {
  readonly changed: readonly string[];
  readonly modules: readonly string[];
  readonly moduleOf: (path: string) => string | undefined;
  readonly graph: ModuleGraph;
  /** The scope rules. The committed file when omitted. */
  readonly scope?: ScopeRules;
  /** What the changed version catalog makes the push run, read by the caller (catalog-scope.ts). Absent when no catalog changed, or
   *  when the caller did not read it: then a changed catalog selects every module. */
  readonly catalog?: CatalogImpact;
  /** The modules whose build script reads a changed path outside them, each with why, as the caller read the scripts. */
  readonly readers?: ReadonlyMap<string, string>;
}

/** The modules [changed] affects. */
export function select(input: SelectInput): Selection {
  const scope = input.scope ?? repoScope();
  const { changed } = input;
  const fullHit = changed.map((path) => ({ path, rule: fullRule(path, scope) })).find((hit) => hit.rule !== undefined);
  const docsOnly = changed.length > 0 && changed.every((path) => docsRule(path, scope) !== undefined);
  const every = (why: string): Selection => ({ modules: [...input.modules].sort(), full: true, docsOnly: false, why });
  if (fullHit?.rule !== undefined) return every(`${fullHit.path} ${fullHit.rule.why}`);
  const reasons = new Map(input.readers);
  const touched = new Set(reasons.keys());
  for (const path of changed) {
    if (lintRule(path, scope)) continue;
    const module = input.moduleOf(path);
    if (module !== undefined) touched.add(module);
  }
  const catalogHit = changed.map((path) => ({ path, rule: catalogRule(path, scope) })).find((hit) => hit.rule !== undefined);
  if (catalogHit?.rule !== undefined) {
    const impact = input.catalog;
    if (impact === undefined) return every(`${catalogHit.path} ${catalogHit.rule.why}, and what changed in it was not read`);
    if (impact.kind === "full") return every(impact.why);
    if (impact.kind === "modules") {
      for (const [module, why] of impact.modules) {
        reasons.set(module, why);
        touched.add(module);
      }
    }
  }
  const modules = withDependents(touched, input.modules, input.graph);
  return reasons.size === 0 ? { modules, full: false, docsOnly } : { modules, full: false, docsOnly, reasons };
}

/** Whether [path] is prose no law reads, by the committed scope file. */
export function isDocsOnly(path: string): boolean {
  return docsRule(path) !== undefined;
}
