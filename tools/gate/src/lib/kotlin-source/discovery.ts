// Discovery, charset, ServiceLoader and JUnit test declaration checks.
import {
  MODIFIERS,
  SKIPS_METHOD,
  TEST_ANNOTATIONS,
  isBackticked,
  type ScanState,
  type TsNode,
} from "./core.ts";
import {
  annotationInfo,
  childrenOf,
  directChild,
  isAnnotationNode,
  isComment,
  javaCallInfo,
  kotlinCallSuffix,
  kotlinFirstArgumentLiteral,
  lastMember,
  namedOf,
  navigationPath,
  peekToken,
  type AnnInfo,
} from "./ast.ts";

// ─── Discovery and class tests ────────────────────────────────────────────────────────────────────

export function callArgumentsPathLiteral(call: TsNode, java: boolean): boolean {
  if (java) {
    const info = javaCallInfo(call);
    return info?.literal ?? false;
  }
  const suffix = kotlinCallSuffix(call);
  return suffix ? kotlinFirstArgumentLiteral(suffix) : false;
}

export function callNameAndPath(call: TsNode, java: boolean): { name: string; quoted: boolean; path: string[] | undefined; pathQuoted: boolean[] | undefined; startIndex: number } | undefined {
  if (java) {
    const info = javaCallInfo(call);
    if (!info) return undefined;
    return { name: info.name, quoted: false, path: info.path, pathQuoted: info.path?.map(() => false), startIndex: call.startIndex };
  }
  const kids = childrenOf(call);
  const callee = kids[0];
  const suffix = kotlinCallSuffix(call);
  if (!callee || !suffix) return undefined;
  if (!suffix.text.trimStart().startsWith("(")) return undefined;
  const member = lastMember(callee);
  if (!member) return undefined;
  const path = navigationPath(callee);
  return { name: member.name, quoted: member.quoted, path: path?.names, pathQuoted: path?.quoted, startIndex: callee.startIndex };
}

export function charsetAllowed(state: ScanState): boolean {
  let imported = false;
  for (const mention of state.charsetMentions) {
    const enclosing = state.importsInfo.find(
      (imp) => mention.node.startIndex >= imp.start && mention.node.endIndex <= imp.end,
    );
    if (enclosing) {
      if (enclosing.path === "java.nio.charset.Charset" && enclosing.alias === undefined && !mention.quoted) {
        imported = true;
        continue;
      }
      return false;
    }
    if (mention.quoted) return false;
    const dot = peekToken(state.text, mention.node.endIndex, state.java);
    if (dot.k !== "sym" || dot.t !== ".") return false;
    const name = peekToken(state.text, dot.end, state.java);
    if (name.k !== "id" || name.q || name.t !== "forName") return false;
    const paren = peekToken(state.text, name.end, state.java);
    if (paren.k !== "sym" || paren.t !== "(") return false;
  }
  return imported;
}

export function literalService(state: ScanState): string | undefined {
  let service: string | undefined;
  for (const mention of state.serviceLoader) {
    const enclosing = state.importsInfo.find(
      (imp) => mention.node.startIndex >= imp.start && mention.node.endIndex <= imp.end,
    );
    if (enclosing) {
      if (enclosing.path === "java.util.ServiceLoader" && enclosing.alias === undefined && !mention.quoted) continue;
      return undefined;
    }
    if (mention.quoted) return undefined;
    const before = state.text.slice(0, mention.node.startIndex).trimEnd();
    if (before.endsWith(".")) return undefined;
    let token = peekToken(state.text, mention.node.endIndex, state.java);
    if (token.k === "sym" && token.t === ".") {
      const second = peekToken(state.text, token.end, state.java);
      if (second.k === "id" && !second.q && second.t === "Provider") {
        const third = peekToken(state.text, second.end, state.java);
        if (third.k === "sym" && third.t === "<") continue;
      }
    }
    if (token.k !== "sym" || token.t !== ".") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "id" || token.q || token.t !== "load") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "sym" || token.t !== "(") return undefined;
    const type = peekToken(state.text, token.end, state.java);
    if (type.k !== "id" || type.q) return undefined;
    token = peekToken(state.text, type.end, state.java);
    if (token.k !== "sym" || token.t !== "::") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "id" || token.q || token.t !== "class") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "sym" || token.t !== ".") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "id" || token.q || token.t !== "java") return undefined;
    token = peekToken(state.text, token.end, state.java);
    if (token.k !== "sym" || (token.t !== ")" && token.t !== ",")) return undefined;
    if (service !== undefined && service !== type.t) return undefined;
    service = type.t;
  }
  if (service !== undefined && state.shadowed.has(service)) return undefined;
  return service;
}

export function returnsNothing(member: TsNode, unitCalls: ReadonlySet<string>): boolean {
  const kids = childrenOf(member);
  const body = kids.find((c) => c.type === "function_body");
  if (!body) return false;
  const bodyText = body.text.trimStart();
  const paramsIndex = kids.findIndex((c) => c.type === "function_value_parameters");
  if (paramsIndex >= 0) {
    const beforeBody = kids.slice(paramsIndex + 1, kids.indexOf(body));
    const returnType = beforeBody.find((c) => c.type !== ":" && c.type !== "function_body" && !isComment(c));
    if (returnType) {
      if (returnType.text.trim() !== "Unit") return false;
      return bodyText.startsWith("{") || bodyText.startsWith("=");
    }
  }
  if (bodyText.startsWith("{")) return true;
  if (!bodyText.startsWith("=")) return false;
  const expression = namedOf(body).find((n) => !isComment(n));
  if (!expression || expression.type !== "call_expression") return false;
  const callee = childrenOf(expression)[0];
  const suffix = kotlinCallSuffix(expression);
  if (!callee || !suffix) return false;
  if (callee.type !== "simple_identifier" || isBackticked(callee.text)) return false;
  if (!unitCalls.has(callee.text)) return false;
  const suffixText = suffix.text.trimStart();
  return suffixText.startsWith("{") || suffixText.startsWith("(");
}

export function classBodyMembers(body: TsNode): TsNode[] {
  if (body.type !== "lambda_literal") return namedOf(body);
  const out: TsNode[] = [];
  const add = (nodes: readonly TsNode[]): void => {
    for (const n of nodes) {
      if (n.type === "statements") add(namedOf(n));
      else out.push(n);
    }
  };
  add(namedOf(body));
  return out;
}

export function declaresTest(body: TsNode, unitCalls: ReadonlySet<string>): boolean {
  for (const member of classBodyMembers(body)) {
    if (member.type !== "function_declaration") continue;
    const modifiers = directChild(member, "modifiers");
    if (!modifiers) continue;
    const items: ({ kind: "ann"; info: AnnInfo } | { kind: "mod"; word: string })[] = [];
    for (const child of childrenOf(modifiers)) {
      if (isAnnotationNode(child)) {
        items.push({ kind: "ann", info: annotationInfo(child, false) });
      } else {
        const word = child.text.trim();
        if (MODIFIERS.has(word)) items.push({ kind: "mod", word });
        else if (child.isNamed) {
          for (const w of word.match(/[\p{L}_][\p{L}\p{N}_]*/gu) ?? []) if (MODIFIERS.has(w)) items.push({ kind: "mod", word: w });
        }
      }
    }
    for (let i = 0; i < items.length; i++) {
      const first = items[i];
      if (!first || first.kind !== "ann" || !TEST_ANNOTATIONS.has(first.info.name)) continue;
      const names = [first.info.name];
      const mods = new Set<string>();
      for (let j = i + 1; j < items.length; j++) {
        const item = items[j];
        if (!item) continue;
        if (item.kind === "ann") names.push(item.info.name);
        else mods.add(item.word);
      }
      if (mods.has("private") || mods.has("abstract")) continue;
      if (names.some((name) => SKIPS_METHOD.test(name))) continue;
      if (returnsNothing(member, unitCalls)) return true;
    }
  }
  return false;
}

export function classHasParams(node: TsNode): boolean {
  const constructor = directChild(node, "primary_constructor");
  if (!constructor) return false;
  const text = constructor.text.trimStart();
  if (text.startsWith("@") || /^constructor\b/.test(text)) return true;
  if (!text.startsWith("(")) return false;
  const open = text.indexOf("(");
  const close = text.lastIndexOf(")");
  if (open < 0 || close < 0) return false;
  const inner = text.slice(open + 1, close).replace(/\/\*[\s\S]*?\*\//g, "").replace(/\/\/[^\n]*/g, "");
  return inner.trim() !== "";
}

