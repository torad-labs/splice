// Syntax-tree helpers: identifiers, annotations, modifiers, call shapes and declarations.
import type { TsNode } from "./core.ts";
import {
  IDENTIFIER,
  MODIFIERS,
  isBackticked,
  isDigit,
  isIdentPart,
  isLetter,
  stripBackticks,
  type Occurrence,
} from "./core.ts";
import { extractStringLiteral } from "./strings.ts";

export function childrenOf(node: TsNode): TsNode[] {
  const out: TsNode[] = [];
  for (const child of node.children) if (child !== null) out.push(child);
  return out;
}

export function namedOf(node: TsNode): TsNode[] {
  const out: TsNode[] = [];
  for (const child of node.namedChildren) if (child !== null) out.push(child);
  return out;
}

export const isComment = (node: TsNode): boolean =>
  node.type === "line_comment" || node.type === "block_comment" || node.type === "multiline_comment";

export function addIdentifier(raw: string, code: Set<string>): string {
  const name = stripBackticks(raw);
  code.add(name);
  if (isBackticked(raw)) for (const m of name.matchAll(IDENTIFIER)) code.add(m[0]);
  return name;
}

export function annotationInfo(node: TsNode, java: boolean): { readonly name: string; readonly args: readonly string[] } {
  let text = node.text.trimStart().replace(/^@\s*/, "");
  const target = /^[\p{L}_][\p{L}\p{N}_]*\s*:/u.exec(text);
  if (target) text = text.slice(target[0].length).trimStart();
  if (text.startsWith("[")) return { name: "", args: [] };
  const pathMatch = /^(?:`[^`]*`|[\p{L}_][\p{L}\p{N}_]*)(?:\s*\.\s*(?:`[^`]*`|[\p{L}_][\p{L}\p{N}_]*))*/u.exec(text);
  const path = pathMatch?.[0] ?? "";
  const last = path.split(/\s*\.\s*/).at(-1) ?? "";
  const args: string[] = [];
  const visit = (n: TsNode): void => {
    if (n.type === "string_literal") args.push(extractStringLiteral(n, java).value);
    for (const c of childrenOf(n)) visit(c);
  };
  visit(node);
  return { name: stripBackticks(last), args };
}

export function isAnnotationNode(node: TsNode): boolean {
  return (node.type === "annotation" || node.type === "marker_annotation") && node.text.trimStart().startsWith("@");
}

export interface AnnInfo {
  readonly name: string;
  readonly args: readonly string[];
}

export function declarationModifiers(node: TsNode, java: boolean): { mods: Set<string>; anns: AnnInfo[] } {
  const mods = new Set<string>();
  const anns: AnnInfo[] = [];
  for (const child of childrenOf(node)) {
    if (child.type === "modifiers") {
      for (const m of childrenOf(child)) {
        if (isAnnotationNode(m)) {
          anns.push(annotationInfo(m, java));
          continue;
        }
        const word = m.text.trim();
        if (MODIFIERS.has(word)) {
          mods.add(word);
          continue;
        }
        if (m.isNamed) {
          for (const w of word.match(/[\p{L}_][\p{L}\p{N}_]*/gu) ?? []) if (MODIFIERS.has(w)) mods.add(w);
        }
      }
      continue;
    }
    if (!child.isNamed) {
      const word = child.text.trim();
      if (MODIFIERS.has(word)) mods.add(word);
      continue;
    }
    if (isAnnotationNode(child)) anns.push(annotationInfo(child, java));
  }
  return { mods, anns };
}

export function directChild(node: TsNode, type: string): TsNode | undefined {
  for (const child of childrenOf(node)) if (child.type === type) return child;
  return undefined;
}

export function declarationName(node: TsNode, java: boolean): string | undefined {
  for (const child of childrenOf(node)) {
    if (child.type === "type_identifier" || child.type === "simple_identifier" || (java && child.type === "identifier")) {
      return stripBackticks(child.text);
    }
  }
  return undefined;
}

export function functionName(node: TsNode): string | undefined {
  const kids = childrenOf(node);
  let params = -1;
  for (let i = 0; i < kids.length; i++) if (kids[i]?.type === "function_value_parameters") params = i;
  for (let i = params >= 0 ? params - 1 : kids.length - 1; i >= 0; i--) {
    const child = kids[i];
    if (child?.type === "simple_identifier") return stripBackticks(child.text);
  }
  return undefined;
}

export function propertyName(node: TsNode): string | undefined {
  const declaration = directChild(node, "variable_declaration");
  if (!declaration) return undefined;
  for (const child of childrenOf(declaration)) {
    if (child.type === "simple_identifier") return stripBackticks(child.text);
  }
  return undefined;
}

// ─── Token peeks for call shapes ──────────────────────────────────────────────────────────────────

export interface Peek {
  readonly k: "id" | "sym" | "str" | "eof";
  readonly t: string;
  readonly q: boolean;
  readonly end: number;
}

export function skipTrivia(text: string, from: number, java: boolean): number {
  const n = text.length;
  let i = from;
  while (i < n) {
    const c = text.charCodeAt(i);
    if (c === 32 || c === 9 || c === 10 || c === 13 || c === 12) {
      i++;
      continue;
    }
    if (c !== 47) break;
    const next = text.charCodeAt(i + 1);
    if (next === 47) {
      const end = text.indexOf("\n", i);
      i = end < 0 ? n : end;
      continue;
    }
    if (next !== 42) break;
    let nest = 1;
    i += 2;
    while (i < n) {
      const d = text.charCodeAt(i);
      if (d === 42 && text.charCodeAt(i + 1) === 47) {
        i += 2;
        nest--;
        if (nest === 0 || java) break;
        continue;
      }
      if (!java && d === 47 && text.charCodeAt(i + 1) === 42) {
        i += 2;
        nest++;
        continue;
      }
      i++;
    }
  }
  return i;
}

export function peekToken(text: string, from: number, java: boolean): Peek {
  const n = text.length;
  const i = skipTrivia(text, from, java);
  if (i >= n) return { k: "eof", t: "", q: false, end: n };
  const c = text.charCodeAt(i);
  if (c === 96 && !java) {
    const end = text.indexOf("`", i + 1);
    const line = text.indexOf("\n", i + 1);
    if (end < 0 || (line >= 0 && line < end)) return { k: "id", t: "", q: true, end: i + 1 };
    return { k: "id", t: text.slice(i + 1, end), q: true, end: end + 1 };
  }
  if (isLetter(c) || (java && c === 36)) {
    let j = i + 1;
    while (j < n && (isIdentPart(text.charCodeAt(j)) || (java && text.charCodeAt(j) === 36))) j++;
    return { k: "id", t: text.slice(i, j), q: false, end: j };
  }
  if (isDigit(c)) {
    let j = i + 1;
    while (j < n) {
      const d = text.charCodeAt(j);
      if (isIdentPart(d) || (java && d === 36)) j++;
      else if (d === 46 && isDigit(text.charCodeAt(j + 1))) j++;
      else break;
    }
    return peekToken(text, j, java);
  }
  if (c === 34 || c === 39) return { k: "str", t: "", q: false, end: i + 1 };
  if (c === 45 && text.charCodeAt(i + 1) === 62) return { k: "sym", t: "->", q: false, end: i + 2 };
  if (c === 58 && text.charCodeAt(i + 1) === 58) return { k: "sym", t: "::", q: false, end: i + 2 };
  return { k: "sym", t: text[i] ?? "", q: false, end: i + 1 };
}

// ─── Call and navigation shapes ───────────────────────────────────────────────────────────────────

export function suffixName(node: TsNode): { name: string; quoted: boolean } | undefined {
  const named = namedOf(node).filter((n) => !isComment(n));
  for (let i = named.length - 1; i >= 0; i--) {
    const n = named[i];
    if (n && (n.type === "simple_identifier" || n.type === "type_identifier")) {
      return { name: stripBackticks(n.text), quoted: isBackticked(n.text) };
    }
  }
  return undefined;
}

export function navigationPath(node: TsNode): { names: string[]; quoted: boolean[] } | undefined {
  if (node.type === "simple_identifier" || node.type === "type_identifier") {
    const raw = node.text;
    return { names: [stripBackticks(raw)], quoted: [isBackticked(raw)] };
  }
  if (node.type !== "navigation_expression") return undefined;
  const kids = childrenOf(node);
  const base = kids[0];
  if (!base) return undefined;
  const prefix = navigationPath(base);
  if (!prefix) return undefined;
  const names = [...prefix.names];
  const quoted = [...prefix.quoted];
  for (const child of kids.slice(1)) {
    if (child.type !== "navigation_suffix") continue;
    const part = suffixName(child);
    if (!part) return undefined;
    names.push(part.name);
    quoted.push(part.quoted);
  }
  return { names, quoted };
}

export function lastMember(node: TsNode): { name: string; quoted: boolean } | undefined {
  if (node.type === "simple_identifier" || node.type === "type_identifier") {
    return { name: stripBackticks(node.text), quoted: isBackticked(node.text) };
  }
  if (node.type === "navigation_expression") {
    const kids = childrenOf(node);
    for (let i = kids.length - 1; i >= 0; i--) {
      const child = kids[i];
      if (child?.type === "navigation_suffix") {
        const part = suffixName(child);
        if (part) return part;
      }
    }
    const base = kids[0];
    return base ? lastMember(base) : undefined;
  }
  return undefined;
}

export function kotlinCallSuffix(call: TsNode): TsNode | undefined {
  return directChild(call, "call_suffix");
}

export function kotlinFirstArgumentLiteral(callSuffix: TsNode): boolean {
  const argumentsNode = directChild(callSuffix, "value_arguments");
  if (!argumentsNode) return false;
  const argument = namedOf(argumentsNode).find((n) => n.type === "value_argument");
  if (!argument) return false;
  const parts = namedOf(argument).filter((n) => !isComment(n));
  const only = parts[0];
  if (parts.length !== 1 || !only || only.type !== "string_literal") return false;
  return !extractStringLiteral(only, false).templated;
}

export function javaPath(node: TsNode): string[] | undefined {
  if (node.type === "identifier") return [node.text];
  if (node.type === "field_access") {
    const named = namedOf(node).filter((n) => !isComment(n));
    const field = named.at(-1);
    if (!field || field.type !== "identifier") return undefined;
    if (named.length === 1) return [field.text];
    const base = named[0];
    const prefix = base ? javaPath(base) : undefined;
    return prefix ? [...prefix, field.text] : undefined;
  }
  return undefined;
}

export interface JavaCall {
  readonly name: string;
  readonly path: string[] | undefined;
  readonly suffix: TsNode | undefined;
  readonly literal: boolean;
}

export function javaCallInfo(call: TsNode): JavaCall | undefined {
  const named = namedOf(call).filter((n) => !isComment(n));
  const args = named.find((n) => n.type === "argument_list");
  if (!args) return undefined;
  const beforeArgs = named.slice(0, named.indexOf(args));
  const nameNode = [...beforeArgs].reverse().find((n) => n.type === "identifier");
  if (!nameNode) return undefined;
  const receivers = beforeArgs.filter((n) => n !== nameNode && n.type !== "type_arguments");
  let path: string[] | undefined;
  if (receivers.length === 0) path = [nameNode.text];
  else if (receivers.length === 1 && receivers[0]) {
    const prefix = javaPath(receivers[0]);
    if (prefix) path = [...prefix, nameNode.text];
  }
  const first = namedOf(args).filter((n) => !isComment(n))[0];
  const literal = first !== undefined && first.type === "string_literal" && !extractStringLiteral(first, true).templated;
  return { name: nameNode.text, path, suffix: args, literal };
}

export function occurrenceOf(node: TsNode, raw = node.text): Occurrence {
  return { node, raw, name: stripBackticks(raw), quoted: isBackticked(raw) };
}
export function kotlinClassKeyword(node: TsNode): string | undefined {
  for (const child of childrenOf(node)) if (child.type === "interface") return "interface";
  for (const child of childrenOf(node)) if (child.type === "class") return "class";
  return undefined;
}

export function javaDeclarationKeyword(node: TsNode): string | undefined {
  if (node.type === "class_declaration") return "class";
  if (node.type === "interface_declaration") return "interface";
  if (node.type === "enum_declaration") return "enum";
  if (node.type === "record_declaration") return "record";
  if (node.type === "annotation_type_declaration") return "interface";
  return undefined;
}


export const facadeOf = (path: string): string | undefined => {
  const file = path.slice(path.lastIndexOf("/") + 1);
  if (!file.endsWith(".kt")) return undefined;
  const base = file.slice(0, -3).replace(/[^\p{L}\p{N}_]/gu, "_");
  return `${base.charAt(0).toUpperCase()}${base.slice(1)}Kt`;
};

/** The names a source the scan could not follow may declare, read from its raw text: more than it declares, never fewer. */
export function roughDeclarations(text: string): string[] {
  const names: string[] = [];
  for (const m of text.matchAll(/\b(?:class|interface|object|typealias|enum|record)\s+`?([\p{L}_][\p{L}\p{N}_]*)/gu)) if (m[1]) names.push(m[1]);
  for (const m of text.matchAll(/\bfun\b([^{=;]{0,300})/gu)) {
    const head = m[1] ?? "";
    for (let open = head.indexOf("("); open >= 0; open = head.indexOf("(", open + 1)) {
      const name = /([\p{L}_][\p{L}\p{N}_]*)`?\s*$/u.exec(head.slice(0, open))?.[1];
      if (name) {
        names.push(name);
        break;
      }
    }
  }
  for (const m of text.matchAll(/\b(?:val|var)\s+([^:=\n]{1,200})/gu)) {
    const ids = [...(m[1] ?? "").replace(/\bby\b.*$/u, "").matchAll(IDENTIFIER)].map((x) => x[0]);
    const last = ids.at(-1);
    if (last) names.push(last);
  }
  return names;
}

