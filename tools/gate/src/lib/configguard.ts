// Rules that guard the RULES (#924 Phase 0.5, review C2; checks/config-guard.sh until PR 5). Once
// inline @Suppress is walled, the generator's next drift move is to weaken the CONFIG instead of
// the code: add a detekt baseline, raise maxIssues, drop warningsAsErrors, downgrade a wall's
// severity, or widen the Dependabot ignore glob to swallow kotlinx. The config surface is a checked
// boundary, not a soft one. Five guards, each failing by name:
//   1. no detekt baseline — a baseline.xml silently whitelists every finding present when created;
//   2. the zero-tolerance posture (maxIssues 0, warningsAsErrors true) intact;
//   3. every ast-grep rule document a blocking error (structure-derived, see ruledocs.ts);
//   4. the Dependabot Kotlin ignore block scoped to the toolchain, not kotlinx (dependabot.ts —
//      in-process since PR 6; it was checks/config/dependabot-kotlin-scope.ts run as a subprocess).
//      The fifth guard, the concentration leg's routing, retired with the checker it routed (restructure
//      PR 6), and ConcentrationLawTest was retired in Wave 1-B (2026-12-19). The remaining architecture
//      laws run inside :quality-architecture:test, which gateOfRecord carries as a Gradle task rather
//      than a ladder row.
import { existsSync, readFileSync, readdirSync, type Dirent } from "node:fs";
import { join, relative } from "node:path";
import { dependabotScopeProblems } from "./dependabot.ts";
import { severityViolations } from "./ruledocs.ts";

const DETEKT = "quality/detekt/detekt.yml";
const DEPENDABOT = ".github/dependabot.yml";
const SKIP = new Set(["node_modules", ".git", "build", ".gradle", "dist"]);
const BASELINE_NAMES = new Set(["detekt-baseline.xml", "baseline.xml"]);

const REQUIRED_FORBIDDEN_SUPPRESS = ["SwallowedException", "EmptyCatchBlock"] as const;

type YamlMap = Record<string, unknown>;

function asMap(value: unknown): YamlMap | null {
  return typeof value === "object" && value !== null && !Array.isArray(value) ? (value as YamlMap) : null;
}

function isMissingEntry(error: unknown): boolean {
  return error instanceof Error && (error as NodeJS.ErrnoException).code === "ENOENT";
}

/** Every baseline file under [root]. A linked directory is not entered: it leads back up the tree, or out of the repository. */
function baselineFiles(root: string): string[] {
  const out: string[] = [];
  const visit = (dir: string): void => {
    let entries: Dirent[];
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch (error) {
      if (isMissingEntry(error)) return;
      throw error;
    }
    for (const entry of entries) {
      if (SKIP.has(entry.name)) continue;
      const p = join(dir, entry.name);
      if (entry.isDirectory()) visit(p);
      else if (BASELINE_NAMES.has(entry.name)) out.push(relative(root, p));
    }
  };
  visit(root);
  return out.sort();
}

function detektPostureProblems(detekt: string): string[] {
  let raw: unknown;
  try {
    raw = Bun.YAML.parse(detekt) as unknown;
  } catch (error) {
    const detail = error instanceof Error ? error.message : String(error);
    return [`${DETEKT} is not parseable YAML (${detail}) — the detekt posture cannot be checked`];
  }
  const doc = asMap(raw);
  if (!doc) return [`${DETEKT} is not a YAML mapping — the detekt posture cannot be checked`];

  const problems: string[] = [];

  if (asMap(doc["build"])?.["maxIssues"] !== 0) problems.push("detekt.yml build.maxIssues must be 0");
  if (asMap(doc["config"])?.["warningsAsErrors"] !== true) problems.push("detekt.yml config.warningsAsErrors must be true");

  const exceptions = asMap(doc["exceptions"]);
  const swallowed = asMap(exceptions?.["SwallowedException"]);
  if (exceptions?.["active"] !== true || swallowed?.["active"] !== true) {
    problems.push("detekt.yml exceptions.SwallowedException must be active: true");
  }
  const ignoredTypes = swallowed?.["ignoredExceptionTypes"];
  if (!Array.isArray(ignoredTypes) || ignoredTypes.length > 0) {
    problems.push("detekt.yml exceptions.SwallowedException.ignoredExceptionTypes must be [] (zero ignored types)");
  }
  if (swallowed?.["allowedExceptionNameRegex"] !== "^$") {
    problems.push("detekt.yml exceptions.SwallowedException.allowedExceptionNameRegex must be '^$'");
  }

  const emptyBlocks = asMap(doc["empty-blocks"]);
  const emptyCatch = asMap(emptyBlocks?.["EmptyCatchBlock"]);
  if (emptyBlocks?.["active"] !== true || emptyCatch?.["active"] !== true) {
    problems.push("detekt.yml empty-blocks.EmptyCatchBlock must be active: true");
  }
  if (emptyCatch?.["allowedExceptionNameRegex"] !== "^$") {
    problems.push("detekt.yml empty-blocks.EmptyCatchBlock.allowedExceptionNameRegex must be '^$'");
  }

  const style = asMap(doc["style"]);
  const forbiddenSuppress = asMap(style?.["ForbiddenSuppress"]);
  const forbiddenRules = Array.isArray(forbiddenSuppress?.["rules"]) ? forbiddenSuppress["rules"] : [];
  if (style?.["active"] !== true || forbiddenSuppress?.["active"] !== true) {
    problems.push("detekt.yml style.ForbiddenSuppress must be active: true");
  }
  for (const rule of REQUIRED_FORBIDDEN_SUPPRESS) {
    if (!forbiddenRules.includes(rule)) {
      problems.push(`detekt.yml style.ForbiddenSuppress.rules must include '${rule}'`);
    }
  }

  return problems;
}

export function configGuardProblems(root: string): string[] {
  const problems: string[] = [];
  const detektPath = join(root, DETEKT);
  const detekt = existsSync(detektPath) ? readFileSync(detektPath, "utf8") : "";
  if (!detekt) problems.push(`${DETEKT} is missing — the detekt posture cannot be checked`);
  if (/^\s*baseline\s*:/m.test(detekt)) problems.push("detekt.yml declares a baseline — remove it (it suppresses existing findings)");
  for (const f of baselineFiles(root)) problems.push(`a detekt baseline.xml exists (${f}) — delete it (findings must be fixed, not whitelisted)`);
  if (detekt) problems.push(...detektPostureProblems(detekt));
  for (const v of severityViolations(root)) problems.push(`  ✗ ${v}`);
  const dependabotPath = join(root, DEPENDABOT);
  const dependabot = existsSync(dependabotPath) ? readFileSync(dependabotPath, "utf8") : null;
  if (dependabot === null) problems.push(`${DEPENDABOT} is missing — the Kotlin scope cannot be checked`);
  else for (const v of dependabotScopeProblems(dependabot)) problems.push(`dependabot-kotlin-scope: ${v}`);
  return problems;
}
