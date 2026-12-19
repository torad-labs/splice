// Closure check and source-level string/template reading for Kotlin and Java.
import type { TsNode } from "./core.ts";
import { ESCAPES, isDigit, isIdentPart, isLetter } from "./core.ts";

// ─── Closure check: comments, strings, templates and brackets must all close ──────────────────────

/** Whether every comment, string, template and bracket of [text] closes, as the old lexer defined it. */
export function closed(text: string, java: boolean): boolean {
  const n = text.length;
  let i = text.startsWith("#!") ? (text.indexOf("\n") < 0 ? n : text.indexOf("\n")) : 0;
  let ok = true;
  let depth = 0;
  let parens = 0;
  const idStart = (c: number): boolean => isLetter(c) || (java && c === 36);
  const idPart = (c: number): boolean => isIdentPart(c) || (java && c === 36);

  const blockComment = (): void => {
    let nest = 1;
    i += 2;
    while (i < n) {
      const c = text.charCodeAt(i);
      if (c === 42 && text.charCodeAt(i + 1) === 47) {
        i += 2;
        nest--;
        if (nest === 0 || java) return;
        continue;
      }
      if (!java && c === 47 && text.charCodeAt(i + 1) === 42) {
        nest++;
        i += 2;
        continue;
      }
      i++;
    }
    ok = false;
  };

  const template = (): boolean => {
    const next = text.charCodeAt(i + 1);
    if (next === 123) {
      i += 2;
      code(true);
      return true;
    }
    if (idStart(next)) {
      i += 2;
      while (i < n && idPart(text.charCodeAt(i))) i++;
      return true;
    }
    return false;
  };

  const quoted = (): void => {
    i++;
    while (i < n) {
      const c = text.charCodeAt(i);
      if (c === 92) {
        const e = text[i + 1] ?? "";
        if (e === "u" && /^[0-9a-fA-F]{4}$/.test(text.slice(i + 2, i + 6))) i += 6;
        else i += 2;
        continue;
      }
      if (c === 34) {
        i++;
        return;
      }
      if (c === 10) {
        ok = false;
        return;
      }
      if (c === 36 && !java && template()) continue;
      i++;
    }
    ok = false;
  };

  const raw = (): void => {
    i += 3;
    while (i < n) {
      const c = text.charCodeAt(i);
      if (java && c === 92) {
        i += 2;
        continue;
      }
      if (c === 34 && text.startsWith('"""', i)) {
        if (java) {
          i += 3;
          return;
        }
        let j = i;
        while (j < n && text.charCodeAt(j) === 34) j++;
        i = j;
        return;
      }
      if (c === 36 && !java && template()) continue;
      i++;
    }
    ok = false;
  };

  const char = (): void => {
    let j = i + 1;
    if (text.charCodeAt(j) === 92) j += text[j + 1] === "u" ? 6 : 2;
    else j += 1;
    if (text.charCodeAt(j) === 39) {
      i = j + 1;
      return;
    }
    ok = false;
    i++;
  };

  const backtick = (): void => {
    const end = text.indexOf("`", i + 1);
    const line = text.indexOf("\n", i + 1);
    if (end < 0 || (line >= 0 && line < end)) {
      ok = false;
      i++;
      return;
    }
    i = end + 1;
  };

  const number = (): void => {
    i++;
    while (i < n) {
      const c = text.charCodeAt(i);
      if (isIdentPart(c)) i++;
      else if (c === 46 && isDigit(text.charCodeAt(i + 1))) i++;
      else break;
    }
  };

  function code(inTemplate: boolean): void {
    let braces = 0;
    let tparens = 0;
    while (i < n) {
      const c = text.charCodeAt(i);
      if (c === 32 || c === 9 || c === 10 || c === 13 || c === 12) {
        i++;
        continue;
      }
      if (c === 47) {
        const next = text.charCodeAt(i + 1);
        if (next === 47) {
          const end = text.indexOf("\n", i);
          i = end < 0 ? n : end;
          continue;
        }
        if (next === 42) {
          blockComment();
          continue;
        }
      }
      if (c === 34) {
        if (text.startsWith('"""', i)) raw();
        else quoted();
        continue;
      }
      if (c === 39) {
        char();
        continue;
      }
      if (c === 96 && !java) {
        backtick();
        continue;
      }
      if (idStart(c)) {
        i++;
        while (i < n && idPart(text.charCodeAt(i))) i++;
        continue;
      }
      if (isDigit(c)) {
        number();
        continue;
      }
      if (c === 123) {
        if (inTemplate) braces++;
        else depth++;
        i++;
        continue;
      }
      if (c === 125) {
        i++;
        if (inTemplate) {
          if (braces === 0) return;
          braces--;
        } else if (depth === 0) ok = false;
        else depth--;
        continue;
      }
      if (c === 40 || c === 91) {
        if (inTemplate) tparens++;
        else parens++;
        i++;
        continue;
      }
      if (c === 41 || c === 93) {
        if (inTemplate) tparens--;
        else if (parens === 0) ok = false;
        else parens--;
        i++;
        continue;
      }
      i++;
    }
    if (inTemplate || tparens !== 0) ok = false;
  }

  code(false);
  if (depth !== 0 || parens !== 0) ok = false;
  return ok;
}

// ─── Strings and tokens ────────────────────────────────────────────────────────────────────────────

export interface StringFacts {
  readonly pieces: string[];
  readonly value: string;
  readonly templated: boolean;
  readonly spans: readonly { readonly start: number; readonly end: number }[];
}

export interface ParsedString {
  readonly start: number;
  readonly end: number;
  readonly pieces: string[];
  readonly value: string;
  readonly templated: boolean;
  readonly spans: readonly { readonly start: number; readonly end: number }[];
  readonly templates: readonly {
    readonly kind: "id" | "expr";
    readonly id?: string;
    readonly code?: string;
    readonly start: number;
    readonly end: number;
  }[];
}

export interface LexicalString {
  readonly start: number;
  readonly end: number;
  readonly pieces: readonly string[];
  readonly value: string;
  readonly templated: boolean;
}

export interface LexicalStrings {
  readonly records: LexicalString[];
  readonly strings: string[];
  readonly code: Set<string>;
  readonly loadsByName: boolean;
  readonly unknownLoader: boolean;
}

export function decodeQuoted(segment: string): string {
  let out = "";
  for (let i = 0; i < segment.length; ) {
    const c = segment.charCodeAt(i);
    if (c === 92) {
      const e = segment[i + 1] ?? "";
      if (e === "u" && /^[0-9a-fA-F]{4}$/.test(segment.slice(i + 2, i + 6))) {
        out += String.fromCharCode(Number.parseInt(segment.slice(i + 2, i + 6), 16));
        i += 6;
      } else {
        out += ESCAPES[e] ?? e;
        i += 2;
      }
      continue;
    }
    out += segment[i];
    i++;
  }
  return out;
}

export function decodeJavaRaw(segment: string): string {
  let out = "";
  for (let i = 0; i < segment.length; ) {
    if (segment.charCodeAt(i) === 92) {
      out += segment[i + 1] ?? "";
      i += 2;
    } else {
      out += segment[i];
      i++;
    }
  }
  return out;
}

export const isKotlinIdStart = (c: number): boolean => isLetter(c) || c === 95;
export const isKotlinIdentPart = (c: number): boolean => isIdentPart(c) || c === 95;

export function templateEnd(text: string, from: number): number {
  let i = from;
  let depth = 0;
  while (i < text.length) {
    const c = text[i];
    if (c === "/" && text[i + 1] === "/") {
      const nl = text.indexOf("\n", i + 2);
      i = nl < 0 ? text.length : nl;
      continue;
    }
    if (c === "/" && text[i + 1] === "*") {
      let nest = 1;
      i += 2;
      while (i < text.length && nest > 0) {
        if (text[i] === "*" && text[i + 1] === "/") {
          i += 2;
          nest--;
        } else if (text[i] === "/" && text[i + 1] === "*") {
          i += 2;
          nest++;
        } else i++;
      }
      continue;
    }
    if (c === '"') {
      i = skipKotlinString(text, i);
      continue;
    }
    if (c === "'") {
      let j = i + 1;
      if (text[j] === "\\") j += text[j + 1] === "u" ? 6 : 2;
      else j += 1;
      i = text[j] === "'" ? j + 1 : i + 1;
      continue;
    }
    if (c === "`") {
      const close = text.indexOf("`", i + 1);
      const line = text.indexOf("\n", i + 1);
      if (close < 0 || (line >= 0 && line < close)) {
        i++;
        continue;
      }
      i = close + 1;
      continue;
    }
    if (c === "{") {
      depth++;
      i++;
      continue;
    }
    if (c === "}") {
      if (depth === 0) return i + 1;
      depth--;
      i++;
      continue;
    }
    i++;
  }
  return text.length;
}

export function skipKotlinString(text: string, start: number): number {
  if (text.startsWith('"""', start)) {
    let i = start + 3;
    while (i < text.length) {
      const c = text[i];
      if (c === '"') {
        let j = i;
        while (text[j] === '"') j++;
        if (j - i >= 3) return j;
        i = j;
        continue;
      }
      if (c === "$") {
        const next = text[i + 1];
        if (next === "{") {
          i = templateEnd(text, i + 2);
          continue;
        }
        if (next !== undefined && isKotlinIdStart(text.charCodeAt(i + 1))) {
          let j = i + 2;
          while (j < text.length && isKotlinIdentPart(text.charCodeAt(j))) j++;
          i = j;
          continue;
        }
      }
      i++;
    }
    return text.length;
  }
  let i = start + 1;
  while (i < text.length) {
    const c = text[i];
    if (c === "\\") {
      i += 2;
      continue;
    }
    if (c === '"') return i + 1;
    if (c === "\n") return i;
    if (c === "$") {
      const next = text[i + 1];
      if (next === "{") {
        i = templateEnd(text, i + 2);
        continue;
      }
      if (next !== undefined && isKotlinIdStart(text.charCodeAt(i + 1))) {
        let j = i + 2;
        while (j < text.length && isKotlinIdentPart(text.charCodeAt(j))) j++;
        i = j;
        continue;
      }
    }
    i++;
  }
  return text.length;
}

export function parseStringAt(text: string, start: number, java: boolean): ParsedString {
  let quoteAt = start;
  if (!java) while (quoteAt < text.length && text[quoteAt] === "$") quoteAt++;
  const raw = text.startsWith('"""', quoteAt);
  const open = raw ? 3 : 1;
  const contentStart = quoteAt + open;
  const decode = (segment: string): string => raw ? (java ? decodeJavaRaw(segment) : segment) : decodeQuoted(segment);
  const pieces: string[] = [];
  const spans: { start: number; end: number }[] = [];
  const templates: { kind: "id" | "expr"; id?: string; code?: string; start: number; end: number }[] = [];
  let value = "";
  let segmentStart = contentStart;
  const pushSegment = (to: number): void => {
    if (to <= segmentStart) return;
    const decoded = decode(text.slice(segmentStart, to));
    value += decoded;
    if (decoded !== "") pieces.push(decoded);
  };
  let templated = false;
  let closeAt = text.length;
  let end = text.length;
  let i = contentStart;
  if (java) {
    while (i < text.length) {
      const c = text[i];
      if (raw) {
        if (c === "\\") {
          i += 2;
          continue;
        }
        if (c === '"' && text.startsWith('"""', i)) {
          closeAt = i;
          end = i + 3;
          break;
        }
        i++;
        continue;
      }
      if (c === "\\") {
        i += 2;
        continue;
      }
      if (c === '"') {
        closeAt = i;
        end = i + 1;
        break;
      }
      if (c === "\n") {
        closeAt = i;
        end = i;
        break;
      }
      i++;
    }
    pushSegment(closeAt);
    return { start: quoteAt, end, pieces, value, templated, spans, templates };
  }
  while (i < text.length) {
    const c = text[i];
    if (!raw && c === "\\") {
      if (text[i + 1] === "u" && /^[0-9a-fA-F]{4}$/.test(text.slice(i + 2, i + 6))) i += 6;
      else i += 2;
      continue;
    }
    if (!raw && c === '"') {
      closeAt = i;
      end = i + 1;
      break;
    }
    if (!raw && c === "\n") {
      closeAt = i;
      end = i;
      break;
    }
    if (raw && c === '"' && text.startsWith('"""', i)) {
      let j = i;
      while (text[j] === '"') j++;
      closeAt = j - 3;
      end = j;
      break;
    }
    if (c === "$") {
      const next = text[i + 1];
      if (next === "{") {
        const templateClose = templateEnd(text, i + 2);
        pushSegment(i);
        templated = true;
        const innerEnd = templateClose > i + 2 ? templateClose - 1 : templateClose;
        spans.push({ start: i, end: templateClose });
        templates.push({ kind: "expr", code: text.slice(i + 2, innerEnd), start: i, end: templateClose });
        segmentStart = templateClose;
        i = templateClose;
        continue;
      }
      if (next !== undefined && isKotlinIdStart(text.charCodeAt(i + 1))) {
        let j = i + 2;
        while (j < text.length && isKotlinIdentPart(text.charCodeAt(j))) j++;
        pushSegment(i);
        templated = true;
        spans.push({ start: i, end: j });
        templates.push({ kind: "id", id: text.slice(i + 1, j), start: i, end: j });
        segmentStart = j;
        i = j;
        continue;
      }
    }
    i++;
  }
  pushSegment(closeAt);
  return { start: quoteAt, end, pieces, value, templated, spans, templates };
}

export function extractStringLiteral(node: TsNode, java: boolean): StringFacts {
  const full = node.tree?.rootNode.text ?? node.text;
  const parsed = parseStringAt(full, node.startIndex, java);
  return { pieces: parsed.pieces, value: parsed.value, templated: parsed.templated, spans: parsed.spans };
}

