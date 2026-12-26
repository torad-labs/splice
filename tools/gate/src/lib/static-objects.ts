// Monotone ratchet + write-time block for bare static-method `object` bags in production Kotlin.
//
// WHY THIS EXISTS. `kt-no-companion-objects` and `kt-no-top-level-functions` hold companion
// objects and loose top-level functions at 0 in src/main, but agents routed around both rules by
// dumping hundreds of bare `object Foo { fun bar(...) }` static-method namespaces and stateful
// global singletons. Static singletons have no owner, cannot be substituted in tests, and attract
// shared mutable state.
//
// ALLOWED `object` forms:
//   - `data object Foo` (sealed hierarchy leaves)
//   - `object Foo : SuperType` (typed singletons, e.g. KSerializer or no-op port implementations)
//   - pure constant / immutable-val namespaces (`object Foo { const val ... }` with no functions and no mutable state)
//
// FORBIDDEN for all NEW declarations (blocked at PreToolUse write time AND in `gate rules` / CI):
//   - bare `object Foo { ... }` with any `fun` or mutable state (`var`, `Atomic*`, `Concurrent*`,
//     `CopyOnWriteArrayList`, `ReentrantLock`, `MutableStateFlow`, `HashMap`, `Mutable*`, `@Volatile`)
//     not already listed in `quality/rules/static-object-baseline.txt`.
//   - Removing a legacy static `object` requires removing its line from the baseline so the count
//     monotonically shrinks toward zero.
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { isErrno, recordHandledError } from "./handled-error.ts";
import { stripKotlinCommentsAndStrings } from "./hygiene-ratchets.ts";

export const STATIC_OBJECT_RULE = "kt-no-new-static-object";
export const STATIC_OBJECT_BASELINE = "quality/rules/static-object-baseline.txt";

const SKIP_DIRS = new Set(["node_modules", ".git", "build", ".gradle", "dist", ".claude"]);
const PROD_KOTLIN = /(^|\/)src\/main\/.*\.kt$/;

// Matches a bare `object Name {` (not `companion object`, not `data object`, no `: SuperType`),
// allowing leading annotations such as `@Suppress(...) object Foo {`.
const BARE_OBJECT_HEADER =
  /(?:^|\n)[ \t]*(?:@[A-Za-z_][A-Za-z0-9_.]*(?:\([^)]*\))?\s+)*(?:(?:public|internal|private)\s+)?object\s+([A-Z][A-Za-z0-9_]*)\s*\{/g;
const DISALLOWED_MEMBER =
  /\b(?:fun(?:\s|<)|var\s|Atomic(?:Boolean|Integer|Long|Reference)\b|ConcurrentHashMap\b|CopyOnWriteArrayList\b|ReentrantLock\b|MutableStateFlow\b|HashMap\b|Mutable(?:List|Map|Set)\b|@Volatile\b)/;

export interface StaticObjectHit {
  readonly file: string;
  readonly name: string;
  readonly line: number;
  readonly key: string;
}

/** Extract the brace-balanced body starting at [openBraceIndex] in comment/string-stripped code. */
function sliceBody(code: string, openBraceIndex: number): string {
  let depth = 0;
  for (let i = openBraceIndex; i < code.length; i += 1) {
    const ch = code[i]!;
    if (ch === "{") depth += 1;
    else if (ch === "}") {
      depth -= 1;
      if (depth === 0) return code.slice(openBraceIndex + 1, i);
    }
  }
  return code.slice(openBraceIndex + 1);
}

function lineNumberAt(text: string, index: number): number {
  let line = 1;
  for (let i = 0; i < index; i += 1) {
    if (text[i] === "\n") line += 1;
  }
  return line;
}

/** Find all bare static-method or stateful `object` declarations in one Kotlin source string. */
export function staticObjectsInSource(relPath: string, source: string): StaticObjectHit[] {
  const normalized = relPath.replace(/\\/g, "/");
  if (!PROD_KOTLIN.test(normalized)) return [];
  const code = stripKotlinCommentsAndStrings(source);
  const hits: StaticObjectHit[] = [];
  BARE_OBJECT_HEADER.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = BARE_OBJECT_HEADER.exec(code)) !== null) {
    const whole = match[0];
    if (/\b(?:companion|data)\s+object\b/.test(whole)) continue;
    const name = match[1]!;
    const openBrace = match.index + whole.length - 1;
    const body = sliceBody(code, openBrace);
    if (!DISALLOWED_MEMBER.test(body)) continue;
    const objectWord = match.index + whole.lastIndexOf("object");
    hits.push({
      file: normalized,
      name,
      line: lineNumberAt(code, objectWord),
      key: `${normalized}::${name}`,
    });
  }
  return hits;
}

function walkProdKotlin(root: string, dir: string, out: string[]): void {
  for (const entry of readdirSync(dir)) {
    if (SKIP_DIRS.has(entry)) continue;
    const full = join(dir, entry);
    let st;
    try {
      st = statSync(full);
    } catch (err) {
      if (!isErrno(err, "ENOENT", "ENOTDIR", "ELOOP", "EACCES")) throw err;
      recordHandledError("staticObjects.stat", err);
      continue;
    }
    if (st.isDirectory()) {
      walkProdKotlin(root, full, out);
    } else if (st.isFile() && full.endsWith(".kt")) {
      const rel = relative(root, full).replace(/\\/g, "/");
      if (PROD_KOTLIN.test(rel)) out.push(rel);
    }
  }
}

export function scanStaticObjects(repoRoot: string): StaticObjectHit[] {
  const files: string[] = [];
  walkProdKotlin(repoRoot, repoRoot, files);
  files.sort();
  const hits: StaticObjectHit[] = [];
  for (const rel of files) {
    const src = readFileSync(join(repoRoot, rel), "utf8");
    hits.push(...staticObjectsInSource(rel, src));
  }
  return hits;
}

/** Baseline counts per `file::name` key (duplicate lines increment the allowed count accurately). */
export function loadStaticObjectBaselineCounts(repoRoot: string): Map<string, number> | null {
  const file = join(repoRoot, STATIC_OBJECT_BASELINE);
  if (!existsSync(file)) return null;
  const counts = new Map<string, number>();
  for (const raw of readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    counts.set(line, (counts.get(line) ?? 0) + 1);
  }
  return counts;
}

/** Check the whole tree against the monotone baseline. Fails on any new static object OR stale baseline entry. */
export function staticObjectRatchetProblems(repoRoot: string): string[] {
  const baseline = loadStaticObjectBaselineCounts(repoRoot);
  if (baseline === null) {
    return [`${STATIC_OBJECT_RULE}: missing baseline ${STATIC_OBJECT_BASELINE}`];
  }
  const found = scanStaticObjects(repoRoot);
  const foundCounts = new Map<string, number>();
  const problems: string[] = [];
  for (const hit of found) {
    const next = (foundCounts.get(hit.key) ?? 0) + 1;
    foundCounts.set(hit.key, next);
    const allowed = baseline.get(hit.key) ?? 0;
    if (next > allowed) {
      problems.push(
        `${STATIC_OBJECT_RULE}: ${hit.file}:${hit.line} introduces bare static-method/stateful object '${hit.name}' ` +
          "(use an injectable class or method on the owning type instead of a static object bag)",
      );
    }
  }
  for (const [key, allowed] of baseline) {
    const actual = foundCounts.get(key) ?? 0;
    if (actual < allowed) {
      problems.push(
        `${STATIC_OBJECT_RULE}: stale baseline entry '${key}' (baseline ${allowed}, actual ${actual}) — ` +
          `remove ${allowed - actual} line(s) from ${STATIC_OBJECT_BASELINE} so the ratchet shrinks`,
      );
    }
  }
  return problems;
}

/** Write-time check for PreToolUse: blocks any new bare static object not already in the committed baseline. */
export function newStaticObjectsInWrite(repoRoot: string, rel: string, content: string): StaticObjectHit[] {
  const hits = staticObjectsInSource(rel, content);
  if (hits.length === 0) return [];
  const baseline = loadStaticObjectBaselineCounts(repoRoot) ?? new Map<string, number>();
  const seen = new Map<string, number>();
  const blocked: StaticObjectHit[] = [];
  for (const hit of hits) {
    const next = (seen.get(hit.key) ?? 0) + 1;
    seen.set(hit.key, next);
    if (next > (baseline.get(hit.key) ?? 0)) blocked.push(hit);
  }
  return blocked;
}
