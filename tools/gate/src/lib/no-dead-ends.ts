// Write-time (PreToolUse) and CI (`bun tools/gate rules`) enforcement preventing dead-end refusals and unmeasured
// Antigravity ACP prompts from returning to Splice, in either production code or tests that would lock them in.
//
// Enforces five classes of regressions:
//   1. "stop your work first" / "nothing was done, stop ..." walls that lack an inline named `--flag` override.
//   2. Non-blocking "is busy" / "is being edited; launch after" walls where Splice should queue, wait, or report an
//      actual bounded deadline expiry.
//   3. Zero-wait `if (!lock.tryLock()) return *.Failed/Refused(...)` in production Kotlin user/peer operations.
//   4. Direct `"session/prompt"` literals in production TypeScript/JavaScript bypassing Kotlin's AgyPromptBudget.
//   5. Messages that hand the work back ("try again", "quit it first", "already running", "so nothing was started").
//      Older ones are counted per file in DEAD_ENDS_BASELINE, which only shrinks: `bun tools/gate dead-ends`.
import { existsSync, readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { isErrno } from "./handled-error.ts";
import { lineNumberAt, stripKotlinCommentsAndStrings } from "./hygiene-ratchets.ts";

export const NO_DEAD_ENDS_RULE = "no-dead-ends-wall";

const SKIP_DIRS = new Set(["node_modules", ".git", "build", ".gradle", "dist", ".claude"]);
const SCANNED_EXT = /\.(?:kt|kts|ts|js)$/;
const SELF_FILES = new Set([
  "tools/gate/src/lib/no-dead-ends.ts",
  "tools/gate/test/no-dead-ends.test.ts",
]);
const TEST_PATH = /(?:^|\/)(?:src\/test|src\/testFixtures|test|tests)\/|\.(?:test|spec)\.(?:ts|js)$/;
const PROD_KOTLIN = /(?:^|\/)src\/main\/.*\.kts?$/;
const INLINE_FLAG_RE = /--[a-z][a-z0-9-]*/i;

export interface DeadEndHit {
  readonly ruleId: string;
  readonly file: string;
  readonly line: number;
  readonly message: string;
}

interface StringSpan {
  readonly text: string;
  readonly line: number;
}

interface PhraseRule {
  readonly pattern: RegExp;
  readonly allowWhenFlagNamed: boolean;
  readonly message: string;
}

const PHRASE_RULES: readonly PhraseRule[] = [
  {
    pattern: /\bnothing was (?:done|changed|started|sent|ended)[,;:.]?\s+stop (?:your work|it)\b/i,
    allowWhenFlagNamed: true,
    message:
      "Dead-end refusal ('nothing was done, stop your work first'): wait/queue, do the healthy parts, or offer an explicit named --flag choice in the message. Tests requiring this refusal are banned too.",
  },
  {
    pattern: /\bstop your work (?:first|before)\b/i,
    allowWhenFlagNamed: true,
    message:
      "Dead-end refusal ('stop your work first'): wait for in-flight work, hand over, or name the exact override --flag in the message.",
  },
  {
    pattern: /\b(?:door session pool|native login|local peer delivery)\s+is\s+busy\b/i,
    allowWhenFlagNamed: false,
    message:
      "Dead-end busy refusal: queue behind the in-flight operation (e.g. coroutine wait queue or Mutex.withLock) instead of failing immediately with 'is busy'.",
  },
  {
    pattern: /\bis being edited;\s*launch after\b/i,
    allowWhenFlagNamed: false,
    message:
      "Dead-end concurrent-edit refusal ('is being edited; launch after'): synchronize the metadata write instead of blocking session launches.",
  },
  {
    pattern: /\bis busy(?:\s+answering[^;"]*)?;\s*try again\b/i,
    allowWhenFlagNamed: false,
    message:
      "Dead-end busy refusal ('is busy ...; try again'): wait up to a bounded deadline and, if it expires, state the actual timeout in ms/s.",
  },
];

export const DEAD_ENDS_BASELINE = "quality/rules/dead-ends-baseline.tsv";

/** What a program says when it stops and leaves the rest to the person, and what it should do instead. */
const HANDS_BACK: readonly { readonly pattern: RegExp; readonly instead: string }[] = [
  {
    pattern: /(?<!\b(?:not|to|will|was|were|never|and) )\b(?:try|send|run|start|open|do) (?:it |that |this )?again\b(?!:| starts )|\b(?:before|then) retry(?:ing)?\b/i,
    instead: "Keep the request and try again itself, or ask right there with the choices.",
  },
  {
    pattern: /\b(?:stop|close|quit|end|finish|remove|delete|cancel)\b[^.;:]{0,60}\b(?:first\b(?! )|before (?:you|it|this|starting|running|enabling))/i,
    instead: "Offer to do that step itself, name what it ends, and go on.",
  },
  { pattern: /\bmove it aside\b/i, instead: "Offer to move it, keep the original, and go on." },
  { pattern: /\bwait for (?:it|that|them)\b/i, instead: "Wait itself, say what for, and offer to go now or cancel." },
  {
    pattern: /\b(?:is|are) (?:already|still) (?:running|moving|busy|open|signing|being \w+)\b/i,
    instead: "Join the one that runs or queue behind it, and offer to go now or cancel.",
  },
  {
    pattern: /\b(?:so |and |[;,] )nothing (?:was|has been) (?:done|changed|started|sent|saved|written)\b(?! to the model)/i,
    instead: "Do it, or keep the request and offer the choices: do it anyway, another way, or cancel.",
  },
];
/** A button's own label: it does what it says. */
const IS_BUTTON = /^try again$/i;
/** Patterns the product reads other programs' words with. */
const IS_REGEX = /\(\?[:i]|\\[bds]/;
/** Not what a person meets: this repository's tools, and skills copied in from elsewhere. */
const TOOLING = /^(?:tools\/(?!cowork\/)|\.\w+\/skills\/|\.campaign\/|quality\/)/;

const ZERO_WAIT_TRYLOCK_RE =
  /\bif\s*\(\s*![A-Za-z_][A-Za-z0-9_.\[\]()]*\.tryLock\s*\(\s*\)\s*\)\s*return\s+(?:SendOutcome\.Failed|AccountMutation\.Refused|WrapResult\.Refused|DoorStep\.Failed|AcquireStep\.Busy)\b/g;

/** Extract string literals (double-quoted, triple-quoted, single-quoted JS/TS, and template literals) while skipping
 *  line and block comments and tracking exact 1-based starting line numbers. */
export function extractStringLiterals(source: string, isKotlin: boolean): StringSpan[] {
  const spans: StringSpan[] = [];
  let i = 0;
  let line = 1;

  const advance = (count = 1): void => {
    for (let k = 0; k < count && i < source.length; k += 1) {
      if (source[i] === "\n") line += 1;
      i += 1;
    }
  };

  while (i < source.length) {
    const ch = source[i]!;
    const next = source[i + 1];

    if (ch === "/" && next === "/") {
      while (i < source.length && source[i] !== "\n") i += 1;
      continue;
    }
    if (ch === "/" && next === "*") {
      advance(2);
      let depth = 1;
      while (i < source.length && depth > 0) {
        if (isKotlin && source[i] === "/" && source[i + 1] === "*") {
          depth += 1;
          advance(2);
        } else if (source[i] === "*" && source[i + 1] === "/") {
          depth -= 1;
          advance(2);
        } else {
          advance(1);
        }
      }
      continue;
    }
    if (isKotlin && ch === '"' && next === '"' && source[i + 2] === '"') {
      const startLine = line;
      advance(3);
      let buf = "";
      while (i < source.length) {
        if (source[i] === '"' && source[i + 1] === '"' && source[i + 2] === '"') {
          while (source[i + 3] === '"') {
            buf += '"';
            advance(1);
          }
          advance(3);
          break;
        }
        buf += source[i]!;
        advance(1);
      }
      spans.push({ text: buf, line: startLine });
      continue;
    }
    if (ch === '"' || (!isKotlin && (ch === "'" || ch === "`"))) {
      const quote = ch;
      const startLine = line;
      advance(1);
      let buf = "";
      while (i < source.length) {
        if (source[i] === "\\") {
          buf += source[i]!;
          advance(1);
          if (i < source.length) {
            buf += source[i]!;
            advance(1);
          }
          continue;
        }
        if (source[i] === quote) {
          advance(1);
          break;
        }
        if (quote !== "`" && source[i] === "\n") break;
        buf += source[i]!;
        advance(1);
      }
      spans.push({ text: buf, line: startLine });
      continue;
    }
    if (isKotlin && ch === "'") {
      advance(1);
      while (i < source.length && source[i] !== "'" && source[i] !== "\n") {
        if (source[i] === "\\") advance(2);
        else advance(1);
      }
      if (source[i] === "'") advance(1);
      continue;
    }
    advance(1);
  }
  return spans;
}

/** Scan a single file's content at repo-relative path [relPath] for dead-end regressions. */
export function scanNoDeadEndsInFile(relPath: string, content: string): DeadEndHit[] {
  const normalized = relPath.replace(/\\/g, "/").replace(/^\.\//, "");
  if (!SCANNED_EXT.test(normalized) || SELF_FILES.has(normalized)) return [];

  const isKotlin = normalized.endsWith(".kt") || normalized.endsWith(".kts");
  const isTest = TEST_PATH.test(normalized);
  const hits: DeadEndHit[] = [];

  for (const span of extractStringLiterals(content, isKotlin)) {
    for (const rule of PHRASE_RULES) {
      if (!rule.pattern.test(span.text)) continue;
      if (rule.allowWhenFlagNamed && INLINE_FLAG_RE.test(span.text)) continue;
      hits.push({
        ruleId: NO_DEAD_ENDS_RULE,
        file: normalized,
        line: span.line,
        message: rule.message,
      });
      break;
    }
    if (!isKotlin && !isTest && span.text === "session/prompt") {
      hits.push({
        ruleId: NO_DEAD_ENDS_RULE,
        file: normalized,
        line: span.line,
        message:
          "Direct ACP 'session/prompt' outside AgySession/AgyPromptBudget is forbidden; all Antigravity prompts must be byte-measured against agy's 192,000-byte limit.",
      });
    }
  }

  if (isKotlin && PROD_KOTLIN.test(normalized)) {
    const codeOnly = stripKotlinCommentsAndStrings(content);
    for (const match of codeOnly.matchAll(ZERO_WAIT_TRYLOCK_RE)) {
      hits.push({
        ruleId: NO_DEAD_ENDS_RULE,
        file: normalized,
        line: lineNumberAt(codeOnly, match.index),
        message:
          "Zero-wait tryLock() returning an immediate failure/refusal is a dead end; suspend on withLock or await a bounded deadline.",
      });
    }
  }

  return hits;
}

/** Messages of a production source that hand the work back. One that names the option which does it anyway is a choice. */
export function handBacksInFile(relPath: string, content: string): DeadEndHit[] {
  const file = relPath.replace(/\\/g, "/").replace(/^\.\//, "");
  const isKotlin = file.endsWith(".kt");
  if (TOOLING.test(file) || TEST_PATH.test(file) || !(isKotlin ? PROD_KOTLIN.test(file) : /\.[tj]s$/.test(file))) return [];
  return extractStringLiterals(content, isKotlin).flatMap(({ text, line }) => {
    if (INLINE_FLAG_RE.test(text) || IS_REGEX.test(text) || IS_BUTTON.test(text)) return [];
    const found = HANDS_BACK.find(({ pattern }) => pattern.test(text));
    if (!found) return [];
    const message = `"${text.replace(/\s+/g, " ").trim().slice(0, 90)}" hands the work back to the person. ${found.instead}`;
    return [{ ruleId: NO_DEAD_ENDS_RULE, file, line, message }];
  });
}

export function handBacks(repoRoot: string): DeadEndHit[] {
  return collectScannedFiles(repoRoot).flatMap((file) => handBacksInFile(file, readFileSync(join(repoRoot, file), "utf8")));
}

const byFile = (hits: readonly DeadEndHit[]): Map<string, DeadEndHit[]> => Map.groupBy(hits, ({ file }) => file);

export function deadEndsBaselineOf(hits: readonly DeadEndHit[]): string {
  const rows = [...byFile(hits)].map(([file, here]) => `${file}\t${here.length}`).sort();
  return `# Messages from before \`bun tools/gate dead-ends\` that hand the work back: file, how many. It only shrinks.\n${rows.join("\n")}\n`;
}

export function deadEndsAllowed(repoRoot: string): Map<string, number> {
  const rows = readFileSync(join(repoRoot, DEAD_ENDS_BASELINE), "utf8").split("\n").filter((row) => row !== "" && !row.startsWith("#"));
  return new Map(rows.map((row): [string, number] => {
    const [, file, count] = /^([^\t]+)\t(\d+)$/.exec(row) ?? [];
    if (file === undefined) throw new Error(`gate dead-ends: a row of ${DEAD_ENDS_BASELINE} is not a file and a count: ${JSON.stringify(row)}`);
    return [file, Number(count)];
  }));
}

/** The messages of files that have more of them than the baseline allows. */
export function newHandBacks(hits: readonly DeadEndHit[], allowed: ReadonlyMap<string, number>): DeadEndHit[] {
  return [...byFile(hits)].flatMap(([file, here]) => (here.length > (allowed.get(file) ?? 0) ? here : []));
}

/** Files that have fewer than the baseline says. */
export function goneHandBacks(hits: readonly DeadEndHit[], allowed: ReadonlyMap<string, number>): string[] {
  const files = byFile(hits);
  return [...allowed].filter(([file, most]) => (files.get(file)?.length ?? 0) < most).map(([file]) => file);
}

function collectScannedFiles(repoRoot: string, changed?: ReadonlySet<string>): string[] {
  if (changed !== undefined) return [...changed].filter((file) => SCANNED_EXT.test(file) && existsSync(join(repoRoot, file)));
  const out: string[] = [];
  const visit = (dir: string): void => {
    let entries: string[];
    try {
      entries = readdirSync(dir).sort();
    } catch (err) {
      // A folder that went away during the scan holds nothing; one that cannot be read would be judged unseen.
      if (!isErrno(err, "ENOENT")) throw err;
      return;
    }
    for (const name of entries) {
      if (SKIP_DIRS.has(name)) continue;
      const full = join(dir, name);
      let st;
      try {
        st = statSync(full);
      } catch (err) {
        if (!isErrno(err, "ENOENT", "ENOTDIR", "ELOOP")) throw err;
        continue;
      }
      if (st.isDirectory()) {
        visit(full);
      } else if (SCANNED_EXT.test(name)) {
        out.push(relative(repoRoot, full).replace(/\\/g, "/"));
      }
    }
  };
  if (existsSync(repoRoot)) visit(repoRoot);
  return out;
}

/** `bun tools/gate rules` over all Kotlin and TypeScript/JavaScript sources and tests, or those of [changed]. */
export function noDeadEndsProblems(repoRoot: string, changed?: ReadonlySet<string>): string[] {
  const problems: string[] = [];
  for (const rel of collectScannedFiles(repoRoot, changed)) {
    if (SELF_FILES.has(rel)) continue;
    const content = readFileSync(join(repoRoot, rel), "utf8");
    for (const hit of scanNoDeadEndsInFile(rel, content)) {
      problems.push(`${hit.ruleId}: ${hit.file}:${hit.line} — ${hit.message}`);
    }
  }
  return problems;
}
