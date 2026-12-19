// Top-level token stream: tree leaves, strings and gap-recovered grammar tokens, plus package/import facts.
import {
  WORD,
  isDigit,
  isIdentPart,
  isLetter,
  type ImportInfo,
} from "./core.ts";
import type { LexicalString } from "./strings.ts";

export const RAW_SKIP_SUBTREE = new Set([
  "line_comment", "block_comment", "multiline_comment", "string_literal", "character_literal",
]);

export interface RawToken {
  readonly k: "id" | "sym" | "str";
  readonly t: string;
  readonly q: boolean;
  readonly d: number;
  readonly p: number;
  readonly start: number;
  readonly end: number;
}

export const isRawIdentifier = (text: string, java: boolean): boolean =>
  java ? /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(text) : WORD.test(text);

export interface TokenEvent {
  readonly start: number;
  readonly end: number;
  readonly kind: "leaf" | "skip" | "str";
  readonly text?: string;
  readonly value?: string;
  readonly templated?: boolean;
}

/** The tokens of one source: tree leaves plus strings from lexSourceStrings, with hidden grammar tokens
 *  recovered from the gaps between leaves. Top-level package/import and declaration recovery read this stream. */
export interface TokenStream {
  readonly tokens: RawToken[];
}

export interface TokenTracker {
  readonly events: TokenEvent[];
  readonly shebang: number;
  overlapsLex(start: number, end: number): boolean;
  addSkip(start: number, end: number): void;
  addLeaf(start: number, end: number, text: string): void;
  finish(text: string, java: boolean, lexicalRecords: readonly LexicalString[]): TokenStream;
}

export function tokenTracker(text: string, lexicalRecords: readonly LexicalString[]): TokenTracker {
  const shebang = text.startsWith("#!") ? (text.indexOf("\n") < 0 ? text.length : text.indexOf("\n")) : 0;
  const recordStarts = lexicalRecords.map((r) => r.start);
  const events: TokenEvent[] = [];
  const overlapsLex = (start: number, end: number): boolean => {
    if (recordStarts.length === 0) return false;
    let lo = 0;
    let hi = recordStarts.length - 1;
    let found = -1;
    while (lo <= hi) {
      const mid = (lo + hi) >> 1;
      if ((recordStarts[mid] ?? 0) < end) {
        found = mid;
        lo = mid + 1;
      } else hi = mid - 1;
    }
    const rec = found >= 0 ? lexicalRecords[found] : undefined;
    return rec !== undefined && rec.end > start;
  };
  const addSkip = (start: number, end: number): void => {
    if (!overlapsLex(start, end)) events.push({ start, end, kind: "skip" });
  };
  const addLeaf = (start: number, end: number, leafText: string): void => {
    if (!overlapsLex(start, end)) events.push({ start, end, kind: "leaf", text: leafText });
  };
  const finish = (source: string, java: boolean, records: readonly LexicalString[]): TokenStream => {
    for (const rec of records) {
      if (rec.end > shebang) events.push({ start: rec.start, end: rec.end, kind: "str", value: rec.value, templated: rec.templated });
    }
    events.sort((a, b) => a.start - b.start || a.end - b.end);
    const out: RawToken[] = [];
    let depth = 0;
    let parens = 0;
    let lastEnd = shebang;
    const push = (k: RawToken["k"], t: string, q: boolean, start: number, end: number): void => {
      out.push({ k, t, q, d: depth, p: parens, start, end });
    };
    const emitGap = (until: number): void => {
      if (until <= lastEnd) return;
      const from = lastEnd;
      lastEnd = until;
      const gap = source.slice(from, until);
      for (let i = 0; i < gap.length; ) {
        const c = gap.charCodeAt(i);
        const ch = gap[i] ?? "";
        if (c === 32 || c === 9 || c === 10 || c === 13 || c === 12) {
          i++;
          continue;
        }
        if (ch === "/" && gap[i + 1] === "/") {
          const nl = gap.indexOf("\n", i + 2);
          i = nl < 0 ? gap.length : nl;
          continue;
        }
        if (ch === "/" && gap[i + 1] === "*") {
          let nest = 1;
          i += 2;
          while (i < gap.length && nest > 0) {
            if (gap[i] === "*" && gap[i + 1] === "/") {
              i += 2;
              nest--;
            } else if (!java && gap[i] === "/" && gap[i + 1] === "*") {
              i += 2;
              nest++;
            } else i++;
          }
          continue;
        }
        if (ch === "'") {
          let j = i + 1;
          if (gap[j] === "\\") j += gap[j + 1] === "u" ? 6 : 2;
          else j += 1;
          i = gap[j] === "'" ? j + 1 : i + 1;
          continue;
        }
        if (!java && ch === "`") {
          const close = gap.indexOf("`", i + 1);
          const line = gap.indexOf("\n", i + 1);
          if (close >= 0 && (line < 0 || close < line)) {
            push("id", gap.slice(i + 1, close), true, from + i, from + close + 1);
            i = close + 1;
          } else i++;
          continue;
        }
        if (isLetter(c) || (java && c === 36)) {
          let j = i + 1;
          while (j < gap.length && (isIdentPart(gap.charCodeAt(j)) || (java && gap.charCodeAt(j) === 36))) j++;
          push("id", gap.slice(i, j), false, from + i, from + j);
          i = j;
          continue;
        }
        if (isDigit(c)) {
          let j = i + 1;
          while (j < gap.length) {
            const d = gap.charCodeAt(j);
            if (isIdentPart(d) || (java && d === 36)) j++;
            else if (d === 46 && isDigit(gap.charCodeAt(j + 1))) j++;
            else break;
          }
          i = j;
          continue;
        }
        if (ch === "{" || ch === "(" || ch === "[") {
          push("sym", ch, false, from + i, from + i + 1);
          if (ch === "{") depth++;
          else parens++;
          i++;
          continue;
        }
        if (ch === "}" || ch === ")" || ch === "]") {
          if (ch === "}") {
            if (depth > 0) depth--;
          } else if (parens > 0) parens--;
          push("sym", ch, false, from + i, from + i + 1);
          i++;
          continue;
        }
        if (ch === ":" && gap[i + 1] === ":") {
          push("sym", "::", false, from + i, from + i + 2);
          i += 2;
          continue;
        }
        if (ch === "-" && gap[i + 1] === ">") {
          push("sym", "->", false, from + i, from + i + 2);
          i += 2;
          continue;
        }
        push("sym", ch, false, from + i, from + i + 1);
        i++;
      }
    };
    for (const ev of events) {
      if (ev.end <= lastEnd) continue;
      if (ev.start < lastEnd) continue;
      emitGap(ev.start);
      if (ev.kind === "skip") {
        lastEnd = ev.end;
        continue;
      }
      if (ev.kind === "str") {
        push("str", ev.value ?? "", ev.templated ?? false, ev.start, ev.end);
        lastEnd = ev.end;
        continue;
      }
      const raw = ev.text ?? "";
      if (raw !== "") {
        if (!java && raw.length >= 2 && raw.startsWith("`") && raw.endsWith("`")) {
          push("id", raw.slice(1, -1), true, ev.start, ev.end);
        } else if (isRawIdentifier(raw, java)) {
          push("id", raw, false, ev.start, ev.end);
        } else if (raw === "{") {
          push("sym", raw, false, ev.start, ev.end);
          depth++;
        } else if (raw === "}") {
          if (depth > 0) depth--;
          push("sym", raw, false, ev.start, ev.end);
        } else if (raw === "(" || raw === "[") {
          push("sym", raw, false, ev.start, ev.end);
          parens++;
        } else if (raw === ")" || raw === "]") {
          if (parens > 0) parens--;
          push("sym", raw, false, ev.start, ev.end);
        } else {
          push("sym", raw, false, ev.start, ev.end);
        }
      }
      lastEnd = ev.end;
    }
    emitGap(source.length);
    return { tokens: out };
  };
  return { events, shebang, overlapsLex, addSkip, addLeaf, finish };
}

export function directiveFacts(tokens: readonly RawToken[]): {
  packageName: string;
  imports: string[];
  wildcards: string[];
  importsInfo: ImportInfo[];
} {
  const imports = new Set<string>();
  const wildcards = new Set<string>();
  const importsInfo: ImportInfo[] = [];
  let packageName = "";
  for (let i = 0; i < tokens.length; ) {
    const t = tokens[i];
    if (!t) break;
    if (t.d === 0 && t.p === 0 && t.k === "id" && !t.q && (t.t === "package" || t.t === "import")) {
      const prev = tokens[i - 1];
      const qualified = prev?.k === "sym" && (prev.t === "." || prev.t === "::");
      if (!qualified) {
        let j = i + 1;
        if (tokens[j]?.t === "static") j++;
        const parts: string[] = [];
        let wildcard = false;
        while (j < tokens.length) {
          const x = tokens[j];
          if (x?.k === "id") {
            parts.push(x.t);
            j++;
            if (tokens[j]?.k === "sym" && tokens[j]?.t === ".") {
              j++;
              continue;
            }
          } else if (x?.k === "sym" && x.t === "*") {
            wildcard = true;
            j++;
          }
          break;
        }
        const path = parts.join(".");
        const last = tokens[j - 1];
        if (t.t === "package") {
          packageName = path;
        } else if (wildcard) {
          if (path !== "") {
            wildcards.add(path);
            importsInfo.push({ path, wildcard: true, alias: undefined, start: t.start, end: last?.end ?? t.end });
          }
        } else if (parts.length > 0) {
          let alias: string | undefined;
          const next = tokens[j];
          if (next?.k === "id" && !next.q && next.t === "as") alias = tokens[j + 1]?.t ?? "";
          imports.add(path);
          importsInfo.push({ path, wildcard: false, alias, start: t.start, end: last?.end ?? t.end });
        }
        i = j;
        continue;
      }
    }
    i++;
  }
  return { packageName, imports: [...imports], wildcards: [...wildcards], importsInfo };
}

