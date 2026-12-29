// Monotone ratchets + PreToolUse write-time blocks for structural code smells in production Kotlin:
//   1. kt-no-new-json-builder   — blocks new ad-hoc `Json { ... }` outside core's shared SpliceJson.
//   2. kt-no-new-http-client    — blocks new ad-hoc `HttpClient(...)` / `HttpClient.newBuilder()` /
//                                 `HttpClient.newHttpClient()` that spin up unmanaged thread pools.
//   3. kt-no-duplicate-type-name — blocks new top-level classes/interfaces/objects whose simple name
//                                 collides with an existing production type in another file.
//
// Each ratchet records existing legacy occurrences in a committed baseline under quality/rules/.
// Adding a new occurrence is blocked immediately at PreToolUse write time AND fails `gate rules` / CI.
// Removing a legacy occurrence requires shrinking the baseline so debt only moves monotonically toward 0.
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { isErrno, recordHandledError } from "./handled-error.ts";

export const JSON_BUILDER_RULE = "kt-no-new-json-builder";
export const JSON_BUILDER_BASELINE = "quality/rules/json-builder-baseline.txt";
export const CANONICAL_JSON_FILE = "core/src/main/kotlin/splice/core/json/SpliceJson.kt";

export const HTTP_CLIENT_RULE = "kt-no-new-http-client";
export const HTTP_CLIENT_BASELINE = "quality/rules/http-client-baseline.txt";

export const DUPLICATE_TYPE_RULE = "kt-no-duplicate-type-name";
export const DUPLICATE_TYPE_BASELINE = "quality/rules/duplicate-type-baseline.txt";

const SKIP_DIRS = new Set(["node_modules", ".git", "build", ".gradle", "dist", ".claude"]);
export const PROD_KOTLIN = /(^|\/)src\/main\/.*\.kt$/;

const JSON_BUILDER_RE = /\bJson\s*(?:\([^)]*\)\s*)?\{/g;
const HTTP_CLIENT_RE = /\bHttpClient\s*(?:\(|\.\s*(?:newBuilder|newHttpClient)\s*\()/g;
const TOP_LEVEL_TYPE_RE =
  /^[ \t]*(?:@[A-Za-z_][A-Za-z0-9_.]*(?:\([^)]*\))?\s+)*(?:(?:public|internal|private|sealed|data|value|enum|abstract|open|final|annotation|fun|expect|actual|inner)\s+)*(?:class|interface|object)\s+([A-Z][A-Za-z0-9_]*)\b/;

const STAT_OPERATION = "hygieneRatchets.stat";

export interface HygieneHit {
  readonly ruleId: string;
  readonly file: string;
  readonly line: number;
  readonly message: string;
}

/**
 * Strip Kotlin comments and string/char literals while preserving every newline so reported line
 * numbers remain exact. Handles nested `${...}` string-template expressions (which may themselves
 * contain nested strings and braces) and raw strings ending in runs of 4+ quotes (`"""x""""`).
 */
export function stripKotlinCommentsAndStrings(source: string): string {
  const out: string[] = [];
  let i = 0;

  function pushBlank(ch: string): void {
    out.push(ch === "\n" ? "\n" : " ");
  }

  function skipBlockComment(): void {
    let depth = 1;
    out.push(" ", " ");
    i += 2;
    while (i < source.length && depth > 0) {
      if (source[i] === "/" && source[i + 1] === "*") {
        depth += 1;
        out.push(" ", " ");
        i += 2;
      } else if (source[i] === "*" && source[i + 1] === "/") {
        depth -= 1;
        out.push(" ", " ");
        i += 2;
      } else {
        pushBlank(source[i]!);
        i += 1;
      }
    }
  }

  function skipCharLiteral(): void {
    out.push(" ");
    i += 1;
    while (i < source.length) {
      if (source[i] === "\\" && i + 1 < source.length) {
        out.push(" ");
        pushBlank(source[i + 1]!);
        i += 2;
        continue;
      }
      if (source[i] === "'") {
        out.push(" ");
        i += 1;
        break;
      }
      pushBlank(source[i]!);
      i += 1;
    }
  }

  function skipTemplateExpression(): void {
    // Consume `${` as blank and walk balanced braces inside the template expression as blank too,
    // recursively skipping nested strings/comments so inner quotes never close the outer string.
    out.push(" ", " ");
    i += 2;
    let depth = 1;
    while (i < source.length && depth > 0) {
      if (skipCommentOrLiteral()) continue;
      const ch = source[i]!;
      if (ch === "{") depth += 1;
      else if (ch === "}") depth -= 1;
      pushBlank(ch);
      i += 1;
    }
  }

  function skipRawString(): void {
    out.push(" ", " ", " ");
    i += 3;
    while (i < source.length) {
      if (source[i] === '"' && source[i + 1] === '"' && source[i + 2] === '"') {
        // Kotlin raw strings greedily include extra quotes before the final closing `"""`.
        let runEnd = i + 3;
        while (runEnd < source.length && source[runEnd] === '"') runEnd += 1;
        while (i < runEnd) {
          out.push(" ");
          i += 1;
        }
        return;
      }
      if (source[i] === "$" && source[i + 1] === "{") {
        skipTemplateExpression();
        continue;
      }
      pushBlank(source[i]!);
      i += 1;
    }
  }

  function skipRegularString(): void {
    out.push(" ");
    i += 1;
    while (i < source.length) {
      const ch = source[i]!;
      if (ch === "\\" && i + 1 < source.length) {
        out.push(" ");
        pushBlank(source[i + 1]!);
        i += 2;
        continue;
      }
      if (ch === "$" && source[i + 1] === "{") {
        skipTemplateExpression();
        continue;
      }
      if (ch === '"') {
        out.push(" ");
        i += 1;
        return;
      }
      pushBlank(ch);
      i += 1;
    }
  }

  /** Blanks the comment or literal that starts here; false when ordinary code does. */
  function skipCommentOrLiteral(): boolean {
    const ch = source[i]!;
    const next = source[i + 1];
    if (ch === "/" && next === "/") {
      while (i < source.length && source[i] !== "\n") {
        out.push(" ");
        i += 1;
      }
    } else if (ch === "/" && next === "*") {
      skipBlockComment();
    } else if (ch === '"' && next === '"' && source[i + 2] === '"') {
      skipRawString();
    } else if (ch === '"') {
      skipRegularString();
    } else if (ch === "'") {
      skipCharLiteral();
    } else {
      return false;
    }
    return true;
  }

  while (i < source.length) {
    if (skipCommentOrLiteral()) continue;
    out.push(source[i]!);
    i += 1;
  }
  return out.join("");
}

export function lineNumberAt(text: string, index: number): number {
  let line = 1;
  for (let i = 0; i < index; i += 1) {
    if (text[i] === "\n") line += 1;
  }
  return line;
}

function walkProdKotlin(root: string, dir: string, operation: string, out: string[]): void {
  for (const entry of readdirSync(dir)) {
    if (SKIP_DIRS.has(entry)) continue;
    const full = join(dir, entry);
    let st;
    try {
      st = statSync(full);
    } catch (err) {
      if (!isErrno(err, "ENOENT", "ENOTDIR", "ELOOP", "EACCES")) throw err;
      recordHandledError(operation, err);
      continue;
    }
    if (st.isDirectory()) {
      walkProdKotlin(root, full, operation, out);
    } else if (st.isFile() && full.endsWith(".kt")) {
      const rel = relative(root, full).replace(/\\/g, "/");
      if (PROD_KOTLIN.test(rel)) out.push(rel);
    }
  }
}

/** Every production Kotlin source, sorted, or those of [changed] that are there. A path that cannot be read is recorded under [operation]. */
export function prodKotlinFiles(repoRoot: string, operation: string, changed?: ReadonlySet<string>): string[] {
  if (changed !== undefined) return [...changed].filter((file) => PROD_KOTLIN.test(file) && existsSync(join(repoRoot, file)));
  const files: string[] = [];
  walkProdKotlin(repoRoot, repoRoot, operation, files);
  return files.sort();
}

function collectPatternLines(source: string, pattern: RegExp): number[] {
  const code = stripKotlinCommentsAndStrings(source);
  const lines: number[] = [];
  const re = new RegExp(pattern.source, pattern.flags);
  let match: RegExpExecArray | null;
  while ((match = re.exec(code)) !== null) {
    lines.push(lineNumberAt(code, match.index));
  }
  return lines;
}

/** Top-level type declarations (brace depth 0) in a Kotlin source file. */
export function findTopLevelTypes(source: string): { name: string; line: number }[] {
  const code = stripKotlinCommentsAndStrings(source);
  const lines = code.split("\n");
  const found: { name: string; line: number }[] = [];
  let depth = 0;
  for (let i = 0; i < lines.length; i += 1) {
    const raw = lines[i]!;
    if (depth === 0) {
      const m = TOP_LEVEL_TYPE_RE.exec(raw);
      if (m) found.push({ name: m[1]!, line: i + 1 });
    }
    for (let j = 0; j < raw.length; j += 1) {
      if (raw[j] === "{") depth += 1;
      else if (raw[j] === "}") depth = Math.max(0, depth - 1);
    }
  }
  return found;
}

function loadCountBaseline(repoRoot: string, baselineRel: string): Map<string, number> | null {
  const file = join(repoRoot, baselineRel);
  if (!existsSync(file)) return null;
  const map = new Map<string, number>();
  for (const raw of readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    const [path, countStr] = line.split("\t");
    if (!path || !countStr) continue;
    const count = Number.parseInt(countStr, 10);
    if (Number.isFinite(count) && count > 0) map.set(path, count);
  }
  return map;
}

function loadPairBaseline(repoRoot: string, baselineRel: string): Set<string> | null {
  const file = join(repoRoot, baselineRel);
  if (!existsSync(file)) return null;
  const set = new Set<string>();
  for (const raw of readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    set.add(line);
  }
  return set;
}

function countPerFile(repoRoot: string, pattern: RegExp, changed?: ReadonlySet<string>, exempt?: string): Map<string, number> {
  const counts = new Map<string, number>();
  for (const rel of prodKotlinFiles(repoRoot, STAT_OPERATION, changed)) {
    if (rel === exempt) continue;
    const n = collectPatternLines(readFileSync(join(repoRoot, rel), "utf8"), pattern).length;
    if (n > 0) counts.set(rel, n);
  }
  return counts;
}

export function scanJsonBuilderCounts(repoRoot: string, changed?: ReadonlySet<string>): Map<string, number> {
  return countPerFile(repoRoot, JSON_BUILDER_RE, changed, CANONICAL_JSON_FILE);
}

export function scanHttpClientCounts(repoRoot: string, changed?: ReadonlySet<string>): Map<string, number> {
  return countPerFile(repoRoot, HTTP_CLIENT_RE, changed);
}

export function scanDuplicateTypePairs(repoRoot: string): Map<string, { name: string; file: string; line: number }> {
  const byName = new Map<string, { file: string; line: number }[]>();
  for (const rel of prodKotlinFiles(repoRoot, STAT_OPERATION)) {
    const types = findTopLevelTypes(readFileSync(join(repoRoot, rel), "utf8"));
    for (const t of types) {
      const list = byName.get(t.name) ?? [];
      list.push({ file: rel, line: t.line });
      byName.set(t.name, list);
    }
  }
  const collisions = new Map<string, { name: string; file: string; line: number }>();
  for (const [name, entries] of byName) {
    const distinctFiles = new Set(entries.map((e) => e.file));
    if (distinctFiles.size < 2) continue;
    for (const e of entries) {
      const key = `${name}\t${e.file}`;
      if (!collisions.has(key)) collisions.set(key, { name, file: e.file, line: e.line });
    }
  }
  return collisions;
}

function countRatchetProblems(
  repoRoot: string,
  baselineRel: string,
  ruleId: string,
  actual: Map<string, number>,
  guidance: string,
  changed?: ReadonlySet<string>,
): string[] {
  const baseline = loadCountBaseline(repoRoot, baselineRel);
  if (baseline === null) {
    return [`${ruleId}: missing baseline ${baselineRel}`];
  }
  const problems: string[] = [];
  for (const [file, count] of actual) {
    const allowed = baseline.get(file) ?? 0;
    if (count > allowed) {
      problems.push(
        `${ruleId}: ${file} has ${count} occurrence(s), exceeding baseline ${allowed} (${guidance})`,
      );
    }
  }
  for (const [file, allowed] of baseline) {
    if (changed?.has(file) === false) continue;
    const current = actual.get(file) ?? 0;
    if (current < allowed) {
      problems.push(
        `${ruleId}: stale baseline entry ${file} (baseline ${allowed}, actual ${current}) — shrink ${baselineRel}`,
      );
    }
  }
  return problems;
}

/** [changed] narrows the counts to those files. Two types with one name can sit in any two files, so that check always reads them all. */
export function hygieneRatchetProblems(repoRoot: string, changed?: ReadonlySet<string>): string[] {
  const problems: string[] = [];
  problems.push(
    ...countRatchetProblems(
      repoRoot,
      JSON_BUILDER_BASELINE,
      JSON_BUILDER_RULE,
      scanJsonBuilderCounts(repoRoot, changed),
      `reuse shared codecs in ${CANONICAL_JSON_FILE}`,
      changed,
    ),
  );
  problems.push(
    ...countRatchetProblems(
      repoRoot,
      HTTP_CLIENT_BASELINE,
      HTTP_CLIENT_RULE,
      scanHttpClientCounts(repoRoot, changed),
      "inject or share an existing HttpClient factory instead of constructing a new pool",
      changed,
    ),
  );
  const dupBaseline = loadPairBaseline(repoRoot, DUPLICATE_TYPE_BASELINE);
  if (dupBaseline === null) {
    problems.push(`${DUPLICATE_TYPE_RULE}: missing baseline ${DUPLICATE_TYPE_BASELINE}`);
  } else {
    const actual = scanDuplicateTypePairs(repoRoot);
    for (const [key, hit] of actual) {
      if (!dupBaseline.has(key)) {
        problems.push(
          `${DUPLICATE_TYPE_RULE}: ${hit.file}:${hit.line} declares duplicate top-level type '${hit.name}' — ` +
            "reuse the existing type or choose a distinct domain name",
        );
      }
    }
    for (const key of dupBaseline) {
      if (!actual.has(key)) {
        problems.push(
          `${DUPLICATE_TYPE_RULE}: stale baseline entry '${key}' — remove it from ${DUPLICATE_TYPE_BASELINE}`,
        );
      }
    }
  }
  return problems;
}

/** Write-time check for PreToolUse: blocks any edit/write introducing a new Json builder, HttpClient, or duplicate type. */
export function newHygieneViolationsInWrite(repoRoot: string, rel: string, content: string): HygieneHit[] {
  const normalized = rel.replace(/\\/g, "/");
  if (!PROD_KOTLIN.test(normalized)) return [];

  const hits: HygieneHit[] = [];

  if (normalized !== CANONICAL_JSON_FILE) {
    const jsonBaseline = loadCountBaseline(repoRoot, JSON_BUILDER_BASELINE) ?? new Map<string, number>();
    const allowed = jsonBaseline.get(normalized) ?? 0;
    const lines = collectPatternLines(content, JSON_BUILDER_RE);
    if (lines.length > allowed) {
      for (const line of lines.slice(allowed)) {
        hits.push({
          ruleId: JSON_BUILDER_RULE,
          file: normalized,
          line,
          message:
            `New ad-hoc 'Json { ... }' builder is forbidden in production Kotlin. ` +
            `Reuse a shared codec from ${CANONICAL_JSON_FILE} instead.`,
        });
      }
    }
  }

  const httpBaseline = loadCountBaseline(repoRoot, HTTP_CLIENT_BASELINE) ?? new Map<string, number>();
  const allowedHttp = httpBaseline.get(normalized) ?? 0;
  const httpLines = collectPatternLines(content, HTTP_CLIENT_RE);
  if (httpLines.length > allowedHttp) {
    for (const line of httpLines.slice(allowedHttp)) {
      hits.push({
        ruleId: HTTP_CLIENT_RULE,
        file: normalized,
        line,
        message:
          "New ad-hoc HttpClient construction is forbidden in production Kotlin. " +
          "Inject or reuse an existing shared HttpClient factory to avoid leaking threads and sockets.",
      });
    }
  }

  const proposedTypes = findTopLevelTypes(content);
  if (proposedTypes.length > 0) {
    const dupBaseline = loadPairBaseline(repoRoot, DUPLICATE_TYPE_BASELINE) ?? new Set<string>();
    // Fast path: ordinary edits that do not add or rename any top-level type in `normalized`
    // skip the full-repo scan completely.
    const existingPath = join(repoRoot, normalized);
    const alreadyDeclaredHere = existsSync(existingPath)
      ? new Set(findTopLevelTypes(readFileSync(existingPath, "utf8")).map((t) => t.name))
      : new Set<string>();
    const newlyIntroduced = proposedTypes.filter(
      (t) => !alreadyDeclaredHere.has(t.name) && !dupBaseline.has(`${t.name}\t${normalized}`),
    );
    if (newlyIntroduced.length > 0) {
      const wantedNames = new Set(newlyIntroduced.map((t) => t.name));
      const existingElsewhere = new Map<string, string>();
      for (const other of prodKotlinFiles(repoRoot, STAT_OPERATION)) {
        if (other === normalized) continue;
        for (const t of findTopLevelTypes(readFileSync(join(repoRoot, other), "utf8"))) {
          if (wantedNames.has(t.name) && !existingElsewhere.has(t.name)) {
            existingElsewhere.set(t.name, other);
          }
        }
      }
      for (const t of newlyIntroduced) {
        const other = existingElsewhere.get(t.name);
        if (other) {
          hits.push({
            ruleId: DUPLICATE_TYPE_RULE,
            file: normalized,
            line: t.line,
            message:
              `Top-level type '${t.name}' already exists in ${other}. ` +
              "Reuse that type or pick a distinct name so modules do not drift into shadow copies.",
          });
        }
      }
    }
  }

  return hits;
}
