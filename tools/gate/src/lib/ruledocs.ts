// The ONE definition of "an ast-grep rule document", derived from a real YAML parse instead of a
// line grep. (checks/config/ast-grep-rule-docs.ts until PR 5; the routing and config-guard legs
// both read it, so the two cannot disagree about what a rule is — and, since DR-131/DR-132, they
// agree with ast-grep rather than only with each other.)
//
// Four shapes were proven to load in ast-grep 0.45.0 and run NON-BLOCKING (`ast-grep scan` exits 0
// on a match; the same rule with a real top-level `severity: error` exits 1) while the old grep
// walls said PASS: severity nested under `metadata:`; severity inside a `note:` block scalar; a
// multi-doc file whose doc 2 has no severity; and flow style (`{id: x, language: kotlin, rule:
// {pattern: p()}}`), which has no line-leading `id:` at all, so BOTH walls skipped the file and the
// routing leg went fail-OPEN on a dormant directory holding one. Structure, not indentation, is the
// denominator.
import { existsSync } from "node:fs";
import { relative, resolve } from "node:path";
import { recordHandledError } from "./handled-error.ts";
import { type Doc, documents, readSgConfig, yamlFiles } from "./rules.ts";

/** A rule-TEST fixture: cases without a matcher — `valid:`/`invalid:` present and no `rule:` —
 *  identified structurally, so the exemption cannot be claimed by dropping a real rule into a
 *  directory named rule-tests. */
export const isFixture = (doc: Doc): boolean => ("valid" in doc || "invalid" in doc) && !("rule" in doc);

/** Carries a top-level id — a rule or a fixture. The parser-derived twin of `grep '^ *id:'`. */
export const isAstGrepDoc = (doc: Doc): boolean => "id" in doc;

/** Files under root (bounded by maxdepth) holding at least one ast-grep document. An UNPARSEABLE
 *  .yml counts: fail-closed — an unreadable rule file is not "no rules here". */
export function ruleFiles(root: string, maxdepth: number): string[] {
  const base = resolve(root);
  const found: string[] = [];
  for (const path of yamlFiles(base, maxdepth)) {
    if (path.slice(base.length + 1).split("/").length > maxdepth) continue;
    try {
      if (documents(path).some(([, doc]) => isAstGrepDoc(doc))) found.push(path);
    } catch (err) {
      recordHandledError("ruledocs.parseUnreadableRule", err);
      found.push(path);
    }
  }
  return found;
}

/** The utilDirs of <root>/sgconfig.yml, absolute and slash-trimmed; empty when the config declares none. */
function utilPaths(root: string): string[] {
  const config = resolve(root, "sgconfig.yml");
  if (!existsSync(config)) return [];
  return readSgConfig(config).utilDirs.map((dir) => dir.replace(/\/+$/, ""));
}

/** Every rule document under <root>/quality/rules that is not a blocking error, by name. The two
 *  phrases are load-bearing: the test arms pin them so a wall that fails for the WRONG reason
 *  cannot be mistaken for one that works. */
export function severityViolations(root: string): string[] {
  const violations: string[] = [];
  const rulesDir = resolve(root, "quality/rules");
  // A utilDirs document is a rule FRAGMENT a wall names with `matches:`; ast-grep never scans it on its own, so a
  // severity on one would be inert and would read as a wall. The guard inverts for them: a fragment must declare
  // none, and so can never be mistaken for a wall that fires on every match of its shape.
  const utils = utilPaths(root);
  for (const path of yamlFiles(rulesDir)) {
    const r = relative(resolve(root), path);
    let docs: [number, Doc][];
    try {
      docs = documents(path);
    } catch (exc) {
      violations.push(`${r} is not parseable YAML (${(exc as Error).name}) — ast-grep cannot load it`);
      continue;
    }
    const fragment = utils.some((dir) => path.startsWith(`${dir}/`));
    for (const [index, doc] of docs) {
      if (!isAstGrepDoc(doc) || isFixture(doc)) continue;
      const severity = doc["severity"];
      if (fragment) {
        if (severity !== undefined && severity !== null) {
          violations.push(
            `${r} document ${index} (id: ${String(doc["id"])}) is a utilDirs fragment and declares ` +
              `a severity ('${String(severity)}') — a fragment is named by a wall, never scanned as one`,
          );
        }
      } else if (severity === undefined || severity === null) {
        violations.push(
          `${r} document ${index} (id: ${String(doc["id"])}) declares no top-level severity, ` +
            "so ast-grep loads it and runs non-blocking (scan exits 0 on a match)",
        );
      } else if (severity !== "error") {
        violations.push(
          `${r} document ${index} (id: ${String(doc["id"])}) has a non-error severity ` +
            `('${String(severity)}') — every rule document must be 'severity: error'`,
        );
      }
    }
  }
  return violations;
}
