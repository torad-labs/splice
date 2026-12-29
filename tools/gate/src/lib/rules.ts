// Reading the ast-grep rule set the same way ast-grep reads it: sgconfig.yml names the ruleDirs,
// every YAML document under them, at any depth, is one rule, and `files:`/`ignores:` are the path scoping that decides
// which source a rule is allowed to see.
import { readdirSync, readFileSync, statSync } from "node:fs";
import { isAbsolute, join, resolve } from "node:path";
import { isErrno } from "./handled-error.ts";

const RULE_SUFFIXES = [".yml", ".yaml"];

export type Doc = Record<string, unknown>;

export interface Rule {
  readonly id: string;
  readonly language: string;
  readonly severity: string;
  /** path globs, ast-grep semantics, relative to the scan root. Empty means "every file". */
  readonly files: readonly string[];
  readonly ignores: readonly string[];
  /** the file this rule was read from, so every finding can name it */
  readonly path: string;
  /** the document itself: a file can hold several, so the path alone does not say which one this is */
  readonly doc: Doc;
}

export interface SgConfig {
  readonly path: string;
  readonly ruleDirs: readonly string[];
  /** utilDirs: — rule fragments a rule body names with `matches:`, never scanned on their own. */
  readonly utilDirs: readonly string[];
  readonly testDirs: readonly string[];
}

export function readSgConfig(configPath: string): SgConfig {
  const parsed = Bun.YAML.parse(readFileSync(configPath, "utf8")) as {
    ruleDirs?: string[];
    utilDirs?: string[];
    testConfigs?: { testDir: string }[];
  };
  const base = resolve(configPath, "..");
  const at = (p: string) => (isAbsolute(p) ? p : join(base, p));
  return {
    path: configPath,
    ruleDirs: (parsed.ruleDirs ?? []).map(at),
    utilDirs: (parsed.utilDirs ?? []).map(at),
    testDirs: (parsed.testConfigs ?? []).map((t) => at(t.testDir)),
  };
}

/** [index, mapping] for every YAML document in path. Throws on unparseable input — a rule file
 *  ast-grep cannot read is a hard failure, never a silent skip.
 *
 *  Bun.YAML.parse returns a DIFFERENT SHAPE per document count — a single mapping is an object, a
 *  stream of two is an array — and a single SEQUENCE-root document also parses to an array. Reading
 *  every array as a stream is correct for THIS corpus only: ast-grep rejects a sequence-root rule
 *  file. Do not copy it to a corpus where that is untrue. */
export function documents(path: string): [number, Doc][] {
  const parsed = Bun.YAML.parse(readFileSync(path, "utf8")) as unknown;
  const list: unknown[] = Array.isArray(parsed) ? parsed : [parsed];
  const out: [number, Doc][] = [];
  list.forEach((doc, i) => {
    if (typeof doc === "object" && doc !== null && !Array.isArray(doc)) out.push([i, doc as Doc]);
  });
  return out;
}

/** Every .yml and .yaml file under root, depth-bounded like `find -maxdepth`, sorted. A directory that cannot be listed
 *  throws: its rules would read as rules that are not there. */
export function yamlFiles(root: string, maxdepth = Number.MAX_SAFE_INTEGER): string[] {
  const found: string[] = [];
  const visit = (dir: string, depth: number): void => {
    for (const name of readdirSync(dir)) {
      const p = resolve(dir, name);
      let st;
      try {
        st = statSync(p);
      } catch (err) {
        if (!isErrno(err, "ENOENT", "ELOOP")) throw err; // a link that leads nowhere is no file
        continue;
      }
      if (st.isDirectory()) {
        if (depth < maxdepth) visit(p, depth + 1);
      } else if (st.isFile() && RULE_SUFFIXES.some((suffix) => name.endsWith(suffix))) {
        found.push(p);
      }
    }
  };
  visit(root, 1);
  return found.sort();
}

/** Every rule ast-grep loads from [ruleDirs]: each document of each file, in subdirectories too. */
export function readRules(ruleDirs: readonly string[]): Rule[] {
  const rules: Rule[] = [];
  for (const path of ruleDirs.flatMap((dir) => yamlFiles(dir))) {
    const docs = documents(path);
    if (docs.length === 0) throw new Error(`gate: ${path} is not a rule document`);
    for (const [, doc] of docs) {
      const { id, language } = doc;
      if (typeof id !== "string" || typeof language !== "string") {
        throw new Error(`gate: ${path} has a document with no id/language — ast-grep would refuse it too`);
      }
      rules.push({
        id,
        language,
        severity: typeof doc.severity === "string" ? doc.severity : "error",
        files: asStrings(doc.files, path, "files"),
        ignores: asStrings(doc.ignores, path, "ignores"),
        path,
        doc,
      });
    }
  }
  const seen = new Map<string, string>();
  for (const rule of rules) {
    const first = seen.get(rule.id);
    if (first) throw new Error(`gate: duplicate rule id ${rule.id} in ${first} and ${rule.path}`);
    seen.set(rule.id, rule.path);
  }
  return rules;
}

function asStrings(value: unknown, path: string, field: string): string[] {
  if (value === undefined || value === null) return [];
  if (!Array.isArray(value) || value.some((v) => typeof v !== "string")) {
    throw new Error(`gate: ${path} has a non-list ${field}:`);
  }
  return value as string[];
}

/** ast-grep's path scoping, applied to one repo-relative path: no `files:` means every file, and `ignores:` wins. */
export function selects(rule: Pick<Rule, "files" | "ignores">, relPath: string): boolean {
  const included = rule.files.length === 0 || rule.files.some((g) => globMatch(g, relPath));
  if (!included) return false;
  return !rule.ignores.some((g) => globMatch(g, relPath));
}

const globCache = new Map<string, Bun.Glob>();

export function globMatch(pattern: string, relPath: string): boolean {
  let glob = globCache.get(pattern);
  if (!glob) {
    glob = new Bun.Glob(pattern);
    globCache.set(pattern, glob);
  }
  return glob.match(relPath);
}
