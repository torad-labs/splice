// Source scan: combines the closure check, lexical string reading, tree-sitter syntax and recovery of
// declarations the grammar misparses.
import {
  DECLARES_NAMES,
  DISCOVERY,
  EXCLUDED_CLASS_MODIFIERS,
  IDENTIFIER,
  JAVA_IDENTIFIER_KINDS,
  MODIFIERS,
  NUMERIC_LITERAL_KINDS,
  OTHER_IDENTIFIER_KINDS,
  SAFE_CLASS_ANNOTATIONS,
  STRING_TEXT_KINDS,
  javaParser,
  kotlinParser,
  stripBackticks,
  type ScanState,
  type SourceScan,
  type TsNode,
} from "./core.ts";
import { closed, parseStringAt, type LexicalString, type LexicalStrings } from "./strings.ts";
import {
  addIdentifier,
  annotationInfo,
  childrenOf,
  declarationModifiers,
  declarationName,
  directChild,
  facadeOf,
  functionName,
  isAnnotationNode,
  isComment,
  javaDeclarationKeyword,
  kotlinClassKeyword,
  occurrenceOf,
  propertyName,
  roughDeclarations,
  type AnnInfo,
} from "./ast.ts";
import { directiveFacts, RAW_SKIP_SUBTREE, tokenTracker, type RawToken } from "./tokens.ts";
import {
  callArgumentsPathLiteral,
  callNameAndPath,
  charsetAllowed,
  classHasParams,
  declaresTest,
  literalService,
} from "./discovery.ts";

const KOTLIN_TOP_TYPES = new Set([
  "class_declaration", "object_declaration", "type_alias", "function_declaration", "property_declaration",
  "file_annotation", "package_header", "import_header",
]);
const JAVA_TOP_TYPES = new Set([
  "class_declaration", "interface_declaration", "enum_declaration", "record_declaration", "annotation_type_declaration",
  "package_declaration", "import_declaration",
]);

function lexSourceStrings(text: string, java: boolean): LexicalStrings {
  const records: LexicalString[] = [];
  const strings: string[] = [];
  const code = new Set<string>();
  let loadsByName = false;
  let unknownLoader = false;
  const addTemplateWord = (id: string): void => {
    code.add(id);
    if (DISCOVERY.has(id)) {
      loadsByName = true;
      if (id !== "ServiceLoader") unknownLoader = true;
    }
  };
  const addTemplateCode = (inner: string): void => {
    if (inner.trim() === "") return;
    if (/^[\p{L}_][\p{L}\p{N}_]*$/u.test(inner)) {
      addTemplateWord(inner);
      return;
    }
    const facts = scanSource(inner, java ? "Template.java" : "Template.kt");
    for (const piece of facts.strings) strings.push(piece);
    for (const name of facts.code) code.add(name);
    if (facts.loadsByName) {
      loadsByName = true;
      if (facts.loadedService === undefined) unknownLoader = true;
    }
  };
  const n = text.length;
  let i = text.startsWith("#!") ? (text.indexOf("\n") < 0 ? n : text.indexOf("\n")) : 0;
  while (i < n) {
    const c = text[i];
    if (c === "/" && text[i + 1] === "/") {
      const nl = text.indexOf("\n", i + 2);
      i = nl < 0 ? n : nl;
      continue;
    }
    if (c === "/" && text[i + 1] === "*") {
      let nest = 1;
      i += 2;
      while (i < n && nest > 0) {
        if (text[i] === "*" && text[i + 1] === "/") {
          i += 2;
          nest--;
        } else if (!java && text[i] === "/" && text[i + 1] === "*") {
          i += 2;
          nest++;
        } else i++;
      }
      continue;
    }
    if (c === "'") {
      let j = i + 1;
      if (text[j] === "\\") j += text[j + 1] === "u" ? 6 : 2;
      else j += 1;
      i = text[j] === "'" ? j + 1 : i + 1;
      continue;
    }
    if (c === "`" && !java) {
      const close = text.indexOf("`", i + 1);
      const line = text.indexOf("\n", i + 1);
      if (close >= 0 && (line < 0 || close < line)) i = close + 1;
      else i++;
      continue;
    }
    if (c === '"') {
      const parsed = parseStringAt(text, i, java);
      records.push({ start: parsed.start, end: parsed.end, pieces: parsed.pieces, value: parsed.value, templated: parsed.templated });
      for (const template of parsed.templates) {
        if (template.kind === "id") addTemplateWord(template.id ?? "");
        else addTemplateCode(template.code ?? "");
      }
      for (const piece of parsed.pieces) strings.push(piece);
      i = parsed.end > i ? parsed.end : i + 1;
      continue;
    }
    i++;
  }
  return { records, strings, code, loadsByName, unknownLoader };
}

// ─── Source scan ───────────────────────────────────────────────────────────────────────────────────

/** The facts of [text], the source at [path]. A `.java` path is read as Java. */
export function scanSource(text: string, path: string): SourceScan {
  const java = path.endsWith(".java");
  const ok = closed(text, java);
  const state: ScanState = {
    java,
    text,
    imports: new Set(),
    wildcards: new Set(),
    importsInfo: [],
    code: new Set(),
    strings: [],
    serviceLoader: [],
    charsetMentions: [],
    shadowed: new Set(),
    sealed: new Set(),
    classes: [],
    operators: false,
    loadsByName: false,
    unknownLoader: false,
  };
  const declared = new Set<string>();
  const types = new Set<string>();
  const values = new Set<string>();
  const deferredCharsetCalls: { quotedCharset: boolean }[] = [];

  const lexical = lexSourceStrings(text, java);
  for (const piece of lexical.strings) state.strings.push(piece);
  for (const name of lexical.code) state.code.add(name);
  if (lexical.loadsByName) {
    state.loadsByName = true;
    if (lexical.unknownLoader) state.unknownLoader = true;
  }
  const recordStarts = lexical.records.map((r) => r.start);
  const insideLexicalString = (start: number, end: number): boolean => {
    if (recordStarts.length === 0) return false;
    let lo = 0;
    let hi = recordStarts.length - 1;
    let found = -1;
    while (lo <= hi) {
      const mid = (lo + hi) >> 1;
      if ((recordStarts[mid] ?? 0) <= start) {
        found = mid;
        lo = mid + 1;
      } else hi = mid - 1;
    }
    const rec = found >= 0 ? lexical.records[found] : undefined;
    return rec !== undefined && start >= rec.start && end <= rec.end;
  };
  const parser = java ? javaParser : kotlinParser;
  const tree = parser.parse(text);
  if (!tree) {
    // An empty or unparsable text still has its lexical facts (and closure verdict).
    if (!ok) {
      for (const m of text.matchAll(IDENTIFIER)) {
        state.code.add(m[0]);
      }
      for (const name of roughDeclarations(text)) declared.add(name);
    }
    const tokens = new Set(state.code);
    for (const piece of state.strings) for (const m of piece.matchAll(IDENTIFIER)) tokens.add(m[0]);
    if (!java) {
      const facade = facadeOf(path);
      if (facade) declared.add(facade);
      for (const m of text.matchAll(/@file\s*:\s*JvmName\s*\(\s*"([^"\\]+)"\s*\)/g)) if (m[1]) declared.add(m[1]);
    }
    return {
      parsed: ok,
      packageName: "",
      declared: [...declared],
      sealed: [],
      operators: false,
      wildcards: [...state.wildcards],
      imports: [...state.imports],
      values: [...values].filter((name) => !types.has(name)),
      tokens,
      code: state.code,
      strings: state.strings,
      classes: state.classes,
      loadsByName: state.loadsByName,
      loadedService: undefined,
    };
  }

  try {
    const root = tree.rootNode;
    const syntaxErrors = root.hasError;
    const tracker = tokenTracker(text, lexical.records);
    const candidateNodes: TsNode[] = [];

    const identifierKinds = java ? JAVA_IDENTIFIER_KINDS : OTHER_IDENTIFIER_KINDS;
    const topTypes = java ? JAVA_TOP_TYPES : KOTLIN_TOP_TYPES;
    const visit = (node: TsNode, parentType: string): void => {
      const type = node.type;
      const start = node.startIndex;
      const end = node.endIndex;
      if (end <= tracker.shebang) return;
      if (type === "string_literal") return;
      if (type === "character_literal") {
        tracker.addSkip(start, end);
        return;
      }
      if (insideLexicalString(start, end)) return;
      if (RAW_SKIP_SUBTREE.has(type) || NUMERIC_LITERAL_KINDS.has(type)) {
        tracker.addSkip(start, end);
        return;
      }
      if (identifierKinds.has(type)) {
        const raw = text.slice(start, end);
        if (raw === "") return;
        tracker.addLeaf(start, end, raw);
        const occ = occurrenceOf(node, raw);
        const name = addIdentifier(raw, state.code);
        if (DISCOVERY.has(name)) {
          state.loadsByName = true;
          if (name !== "ServiceLoader") state.unknownLoader = true;
        }
        if (name === "ServiceLoader") state.serviceLoader.push(occ);
        if (name === "Charset") state.charsetMentions.push(occ);
        return;
      }
      if (topTypes.has(type) || (java && isAnnotationNode(node)) ||
        (!java && (type === "annotation" || type === "prefix_expression") && parentType === "source_file")) {
        candidateNodes.push(node);
      }
      const kids = node.children;
      const leaf = kids.length === 0;
      const nodeText = leaf || (syntaxErrors && node.isError) ? text.slice(start, end) : undefined;
      if (leaf && nodeText !== undefined) tracker.addLeaf(start, end, nodeText);
      if (syntaxErrors && node.isError) {
        for (const m of (nodeText ?? text.slice(start, end)).matchAll(IDENTIFIER)) state.code.add(m[0]);
      }
      if (
        leaf && type !== "line_comment" && type !== "block_comment" && type !== "multiline_comment" &&
        !STRING_TEXT_KINDS.has(type) && !NUMERIC_LITERAL_KINDS.has(parentType) && !NUMERIC_LITERAL_KINDS.has(type)
      ) {
        const leafText = nodeText ?? text.slice(start, end);
        if (!/^[0-9]/.test(leafText)) for (const word of leafText.match(IDENTIFIER) ?? []) state.code.add(word);
      }
      if (type === "simple_identifier" || type === "type_identifier") return;
      if ((!java && type === "call_expression") || (java && type === "method_invocation")) {
        const call = callNameAndPath(node, java);
        if (call && (call.name === "forName" || call.name === "loadClass")) {
          const literal = callArgumentsPathLiteral(node, java);
          if (!literal) {
            const qualifiedCharset =
              call.name === "forName" &&
              call.path !== undefined &&
              call.pathQuoted !== undefined &&
              call.path.length === 5 &&
              call.path[0] === "java" && call.path[1] === "nio" && call.path[2] === "charset" &&
              call.path[3] === "Charset" && call.path[4] === "forName" &&
              call.pathQuoted.every((q) => !q);
            const unqualifiedCharset =
              call.name === "forName" &&
              call.path !== undefined &&
              call.pathQuoted !== undefined &&
              call.path.length === 2 &&
              call.path[0] === "Charset" && call.path[1] === "forName" &&
              call.pathQuoted.every((q) => !q);
            if (!qualifiedCharset) {
              if (unqualifiedCharset) deferredCharsetCalls.push({ quotedCharset: true });
              else {
                state.loadsByName = true;
                state.unknownLoader = true;
              }
            }
          }
        }
      }
      if (!java) {
        if (type === "property_declaration") {
          if (!directChild(node, "receiver_type") && !directChild(node, "type_parameters")) {
            const name = propertyName(node);
            if (name !== undefined) state.shadowed.add(name);
          }
        }
        if (type === "class_parameter" && directChild(node, "binding_pattern_kind")) {
          for (const child of kids) {
            if (child?.type === "simple_identifier") {
              state.shadowed.add(stripBackticks(text.slice(child.startIndex, child.endIndex)));
              break;
            }
          }
        }
        if (type === "class_declaration" || type === "object_declaration" || type === "type_alias") {
          const keyword = type === "object_declaration" ? "object" : type === "type_alias" ? "typealias" : kotlinClassKeyword(node);
          if (keyword === "class" || keyword === "object" || keyword === "typealias") {
            const name = declarationName(node, false);
            if (name !== undefined) state.shadowed.add(name);
          }
        }
      } else if (type === "class_declaration") {
        const name = declarationName(node, true);
        if (name !== undefined) state.shadowed.add(name);
      }
      for (const child of kids) if (child) visit(child, type);
    };
    visit(root, "");
    const rawTokens = tracker.finish(text, java, lexical.records).tokens;
    for (const t of rawTokens) if (t.k === "id" && t.t !== "") state.code.add(t.t);
    if (!java) {
      for (let i = 0; i < rawTokens.length; i++) {
        const t = rawTokens[i];
        if (!t || t.k !== "id" || t.q || t.t !== "sealed") continue;
        let j = i + 1;
        while (rawTokens[j]?.k === "id" && !rawTokens[j]?.q && MODIFIERS.has(rawTokens[j]?.t ?? "")) j++;
        const keyword = rawTokens[j];
        const name = rawTokens[j + 1];
        if (keyword?.k === "id" && (keyword.t === "class" || keyword.t === "interface") && name?.k === "id") state.sealed.add(name.t);
      }
    }
    const directives = directiveFacts(rawTokens);
    const packageName = directives.packageName;
    for (const path of directives.imports) state.imports.add(path);
    for (const path of directives.wildcards) state.wildcards.add(path);
    for (const info of directives.importsInfo) state.importsInfo.push(info);
    const tokenAtStart = new Map<number, RawToken>();
    for (const tok of rawTokens) if (!tokenAtStart.has(tok.start)) tokenAtStart.set(tok.start, tok);
    const topNodes = candidateNodes.filter((node) => {
      const tok = tokenAtStart.get(node.startIndex);
      return tok !== undefined && tok.d === 0 && tok.p === 0;
    });
    topNodes.sort((x, y) => x.startIndex - y.startIndex || x.endIndex - y.endIndex);
    for (const raw of rawTokens) if (raw.k === "id" && raw.t === "constructor") state.code.add("constructor");

    // Classify deferred forName calls after the whole file's Charset mentions are known.
    if (deferredCharsetCalls.length > 0) {
      const allowed = charsetAllowed(state);
      if (!allowed) {
        state.loadsByName = true;
        state.unknownLoader = true;
      }
    }

    // Top-level declarations, in source order.
    let pendingAnns: AnnInfo[] = [];
    const unitCalls = (): ReadonlySet<string> =>
      state.imports.has("kotlinx.coroutines.test.runTest") || state.wildcards.has("kotlinx.coroutines.test")
        ? new Set(["runTest"])
        : new Set();

    const classPositions: number[] = [];
    const addClassEntryFacts = (
      name: string,
      keyword: string,
      mods: ReadonlySet<string>,
      anns: readonly AnnInfo[],
      generic: boolean,
      params: boolean,
      body: TsNode | undefined,
      position: number,
    ): void => {
      if (keyword !== "class" && keyword !== "object" && keyword !== "enum" && keyword !== "record") return;
      const law = anns.some((a) => a.name === "Tag" && a.args.includes("law"));
      const runnable =
        !java &&
        keyword === "class" &&
        !EXCLUDED_CLASS_MODIFIERS.some((m) => mods.has(m)) &&
        !generic &&
        !params &&
        anns.every((a) => SAFE_CLASS_ANNOTATIONS.has(a.name)) &&
        body !== undefined &&
        declaresTest(body, unitCalls());
      state.classes.push({ name, law, runnable });
      classPositions.push(position);
    };

    const addClassEntry = (
      name: string,
      keyword: string,
      node: TsNode,
      mods: ReadonlySet<string>,
      anns: readonly AnnInfo[],
      position: number,
    ): void => {
      addClassEntryFacts(
        name,
        keyword,
        mods,
        anns,
        directChild(node, "type_parameters") !== undefined,
        classHasParams(node),
        directChild(node, "class_body"),
        position,
      );
    };

    const handleClassLike = (node: TsNode, keyword: string | undefined, javaDecl: boolean, offset = 0): void => {
      if (!keyword) return;
      const name = declarationName(node, javaDecl);
      if (!name) return;
      const own = declarationModifiers(node, javaDecl);
      const anns = [...pendingAnns, ...own.anns];
      declared.add(name);
      types.add(name);
      addClassEntry(name, keyword, node, own.mods, anns, node.startIndex + offset);
    };

    topNodes.sort((x, y) => x.startIndex - y.startIndex || x.endIndex - y.endIndex);

    for (const node of topNodes) {
      const type = node.type;
      if (type === "package_header" || type === "package_declaration" || type === "import_header" || type === "import_declaration") {
        pendingAnns = [];
        continue;
      }
      if (!java && (type === "file_annotation" || (type === "annotation" && node.text.trimStart().startsWith("@")) ||
        (type === "prefix_expression" && node.text.trimStart().startsWith("@file")))) {
        pendingAnns.push(annotationInfo(node, false));
        continue;
      }
      if (java && isAnnotationNode(node)) {
        pendingAnns.push(annotationInfo(node, true));
        continue;
      }
      if (!java && type === "class_declaration") {
        handleClassLike(node, kotlinClassKeyword(node), false);
        pendingAnns = [];
        continue;
      }
      if (!java && type === "object_declaration") {
        handleClassLike(node, "object", false);
        pendingAnns = [];
        continue;
      }
      if (!java && type === "type_alias") {
        const own = declarationModifiers(node, false);
        const anns = [...pendingAnns, ...own.anns];
        const name = declarationName(node, false);
        if (name !== undefined && !own.mods.has("private")) {
          declared.add(name);
          types.add(name);
        }
        void anns;
        pendingAnns = [];
        continue;
      }
      if (!java && type === "function_declaration") {
        const own = declarationModifiers(node, false);
        const name = functionName(node);
        if (name !== undefined && !own.mods.has("private")) {
          declared.add(name);
          values.add(name);
          if (own.mods.has("operator")) state.operators = true;
        }
        pendingAnns = [];
        continue;
      }
      if (!java && type === "property_declaration") {
        const own = declarationModifiers(node, false);
        const name = propertyName(node);
        if (name !== undefined && !own.mods.has("private")) {
          declared.add(name);
          values.add(name);
        }
        pendingAnns = [];
        continue;
      }
      if (java) {
        const keyword = javaDeclarationKeyword(node);
        if (keyword !== undefined) {
          handleClassLike(node, keyword, true);
          pendingAnns = [];
          continue;
        }
      }
      if (isComment(node) || type === "shebang_line") continue;
      pendingAnns = [];
    }

    if (!java) {
      // Recover any top-level class-like declaration the grammar nested inside a misparsed expression.
      const recoveryStart = (keywordIndex: number): number => {
        let j = keywordIndex - 1;
        const isModifier = (x: RawToken | undefined): boolean =>
          x !== undefined && x.k === "id" && !x.q && (MODIFIERS.has(x.t) || x.t === "fun");
        const annotationStart = (index: number): number => {
          let head = index;
          let before = head - 1;
          // Optional use-site target: @get:Name or @get:Name(...).
          if (rawTokens[head]?.k === "id" && rawTokens[head + 1]?.k === "sym" && rawTokens[head + 1]?.t === ":") {
            head += 2;
          }
          while (head >= 2 && rawTokens[head - 1]?.k === "sym" && rawTokens[head - 1]?.t === "." && rawTokens[head - 2]?.k === "id") {
            head -= 2;
          }
          if (rawTokens[head - 1]?.k !== "sym" || rawTokens[head - 1]?.t !== "@") return -1;
          before = head - 1;
          // Use-site target appears between @ and name, not before it.
          return before;
        };
        while (j >= 0) {
          const x = rawTokens[j];
          if (!x) break;
          if (isModifier(x)) {
            j--;
            continue;
          }
          if (x.k === "sym" && x.t === ")") {
            let level = 0;
            let k = j;
            for (; k >= 0; k--) {
              const y = rawTokens[k];
              if (!y) break;
              if (y.k === "sym" && y.t === ")") level++;
              else if (y.k === "sym" && y.t === "(") {
                level--;
                if (level === 0) break;
              }
            }
            if (k < 0 || level !== 0) break;
            // Annotation name before the argument list, allowing @target:Name and dotted names.
            const at = annotationStart(k - 1);
            if (at < 0) break;
            j = at - 1;
            continue;
          }
          if (x.k === "id") {
            const at = annotationStart(j);
            if (at < 0) break;
            j = at - 1;
            continue;
          }
          break;
        }
        return rawTokens[j + 1]?.start ?? rawTokens[keywordIndex]?.start ?? 0;
      };
      for (let i = 0; i < rawTokens.length; i++) {
        const t = rawTokens[i];
        if (!t || t.d !== 0 || t.p !== 0 || t.k !== "id" || t.q) continue;
        if (t.t !== "class" && t.t !== "interface" && t.t !== "object") continue;
        const prev = rawTokens[i - 1];
        if (prev?.k === "sym" && (prev.t === "." || prev.t === "::")) continue;
        const nameToken = rawTokens[i + 1];
        if (!nameToken || nameToken.k !== "id") continue;
        if (!nameToken.q && DECLARES_NAMES.has(nameToken.t)) continue;
        const name = nameToken.t;
        if (types.has(name)) continue;
        let open = -1;
        let stopIndex = i + 2;
        for (let k = i + 2; k < rawTokens.length; k++) {
          const x = rawTokens[k];
          if (!x) continue;
          if (x.d !== 0) break;
          if (x.p !== 0) continue;
          if (x.k === "sym" && x.t === "{") {
            open = k;
            break;
          }
          if ((x.k === "id" && !x.q && DECLARES_NAMES.has(x.t)) || (x.k === "sym" && (x.t === "@" || x.t === ";"))) {
            stopIndex = k;
            break;
          }
          stopIndex = k + 1;
        }
        let endPos = rawTokens[stopIndex - 1]?.end ?? nameToken.end;
        if (open >= 0) {
          let level = 1;
          for (let k = open + 1; k < rawTokens.length; k++) {
            const x = rawTokens[k];
            if (!x || x.k !== "sym") continue;
            if (x.t === "{") level++;
            else if (x.t === "}") {
              level--;
              if (level === 0) {
                endPos = x.end;
                break;
              }
            }
          }
        }
        const startPos = recoveryStart(i);
        const slice = text.slice(startPos, endPos);
        const recTree = kotlinParser.parse(slice);
        if (!recTree) continue;
        try {
          let decl: TsNode | undefined;
          const search = (node: TsNode): void => {
            if (decl) return;
            if ((node.type === "class_declaration" || node.type === "object_declaration") && declarationName(node, false) === name) {
              decl = node;
              return;
            }
            if (node.parent?.type === "class_body") return;
            for (const child of childrenOf(node)) search(child);
          };
          search(recTree.rootNode);
          if (decl) {
            const keyword = decl.type === "object_declaration" ? "object" : kotlinClassKeyword(decl);
            if (keyword) {
              handleClassLike(decl, keyword, false, startPos);
              if (keyword === "class" || keyword === "object") state.shadowed.add(name);
            }
          } else {
            declared.add(name);
            types.add(name);
            state.classes.push({ name, law: false, runnable: false });
            classPositions.push(startPos);
          }
        } finally {
          recTree.delete();
        }
      }
      const facade = facadeOf(path);
      if (facade) declared.add(facade);
      for (const m of text.matchAll(/@file\s*:\s*JvmName\s*\(\s*"([^"\\]+)"\s*\)/g)) if (m[1]) declared.add(m[1]);
    }
    if (!ok) {
      for (const m of text.matchAll(IDENTIFIER)) state.code.add(m[0]);
      for (const name of roughDeclarations(text)) declared.add(name);
    }
    const tokens = new Set(state.code);
    for (const piece of state.strings) for (const m of piece.matchAll(IDENTIFIER)) tokens.add(m[0]);

    const loadedService =
      ok && !state.unknownLoader && state.imports.has("java.util.ServiceLoader") ? literalService(state) : undefined;

    return {
      parsed: ok,
      packageName,
      declared: [...declared],
      sealed: [...state.sealed],
      operators: state.operators,
      wildcards: [...state.wildcards],
      imports: [...state.imports],
      values: [...values].filter((name) => !types.has(name)),
      tokens,
      code: state.code,
      strings: state.strings,
      classes: state.classes
        .map((decl, index) => ({ decl, position: classPositions[index] ?? 0 }))
        .sort((a, b) => a.position - b.position)
        .map((entry) => entry.decl),
      loadsByName: state.loadsByName,
      loadedService,
    };
  } finally {
    tree.delete();
  }
}

