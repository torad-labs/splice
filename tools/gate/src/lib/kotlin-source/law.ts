// The law task's direct doc inputs.
import { kotlinParser, type TsNode } from "./core.ts";
import { closed, extractStringLiteral } from "./strings.ts";
import {
  childrenOf,
  directChild,
  isComment,
  kotlinCallSuffix,
  namedOf,
  navigationPath,
  peekToken,
} from "./ast.ts";

// ─── The law task's direct doc inputs ─────────────────────────────────────────────────────────────

/** Only direct files and directories in lawTest's inputs, and the roots of its ReadSet, belong to the law alone. A second
 *  mention outside those arguments, an unreadable script or interpolation keeps the ordinary build-input fallback. */
export function outsideLawInputs(text: string): readonly string[] {
  const ok = closed(text, false);
  const tree = kotlinParser.parse(text);
  if (!tree) return [];
  const strings: { node: TsNode; pieces: readonly string[]; value: string }[] = [];
  const lambdas: { node: TsNode; call: TsNode | undefined }[] = [];
  let hasTemplate = false;
  const collect = (node: TsNode): void => {
    for (const child of childrenOf(node)) collect(child);
    if (node.type === "string_literal") {
      const facts = extractStringLiteral(node, false);
      if (facts.templated) hasTemplate = true;
      strings.push({ node, pieces: facts.pieces, value: facts.value });
    }
    if (node.type === "lambda_literal") {
      lambdas.push({ node, call: enclosingCallForLambda(node) });
    }
  };
  try {
    collect(tree.rootNode);
    const allPieces = (): string[] => strings.flatMap((s) => [...s.pieces]);
    if (!ok || hasTemplate) return allPieces();
    const lawLambdas = new Set<number>();
    for (const entry of lambdas) if (entry.call && isLawTaskCall(entry.call, entry.node, text)) lawLambdas.add(entry.node.id);
    const other: string[] = [];
    for (const entry of strings) {
      if (!isExemptLawInput(entry.node, lawLambdas, text) && !isReadSetRoot(entry.node)) other.push(entry.value);
    }
    return other;
  } finally {
    tree.delete();
  }
}

/** The call [node] is an argument of. */
function callHolding(node: TsNode): TsNode | undefined {
  const args = node.parent?.type === "value_argument" ? node.parent.parent : null;
  const suffix = args?.type === "value_arguments" ? args.parent : null;
  const call = suffix?.type === "call_suffix" ? suffix.parent : null;
  return call?.type === "call_expression" ? call : undefined;
}

function calleeOf(call: TsNode): string | undefined {
  const callee = childrenOf(call)[0];
  return callee && navigationPath(callee)?.names.join(".");
}

/** A root in `splice.lawsuite.ReadSet.declare(project, tasks.named<Test>("lawTest"), listOf("root", ...))`. */
export function isReadSetRoot(stringNode: TsNode): boolean {
  const list = callHolding(stringNode);
  const declare = list && callHolding(list);
  if (!list || !declare || calleeOf(list) !== "listOf" || calleeOf(declare) !== "splice.lawsuite.ReadSet.declare") return false;
  const suffix = kotlinCallSuffix(declare);
  const args = suffix && directChild(suffix, "value_arguments");
  const task = args && namedOf(args).filter((n) => n.type === "value_argument")[1];
  return task?.text.replace(/\s+/g, "") === 'tasks.named<Test>("lawTest")';
}

export function enclosingCallForLambda(lambda: TsNode): TsNode | undefined {
  const parent = lambda.parent;
  if (!parent) return undefined;
  if (parent.type === "annotated_lambda") {
    const suffix = parent.parent;
    if (suffix?.type === "call_suffix") {
      const call = suffix.parent;
      if (call?.type === "call_expression") return call;
    }
  }
  return undefined;
}

export function isLawTaskCall(call: TsNode, lambda: TsNode, text: string): boolean {
  const kids = childrenOf(call);
  const callee = kids[0];
  const suffix = kotlinCallSuffix(call);
  if (!callee || !suffix) return false;
  const path = navigationPath(callee);
  if (!path || path.quoted.some((q) => q)) return false;
  if (path.names.length !== 2 || path.names[0] !== "tasks" || path.names[1] !== "named") return false;
  if (!callIsTopLevelBrace(call)) return false;
  const typeArgs = directChild(suffix, "type_arguments");
  if (!typeArgs || !/^<\s*Test\s*>$/.test(typeArgs.text)) return false;
  const args = directChild(suffix, "value_arguments");
  if (!args) return false;
  const values = namedOf(args).filter((n) => n.type === "value_argument");
  if (values.length !== 1 || !values[0]) return false;
  const arg = values[0];
  const parts = namedOf(arg).filter((n) => !isComment(n));
  const only = parts[0];
  if (parts.length !== 1 || !only || only.type !== "string_literal") return false;
  if (extractStringLiteral(only, false).value !== "lawTest") return false;
  const after = peekToken(text, arg.endIndex, false);
  if (after.k !== "sym" || after.t !== ")") return false;
  const annotated = directChild(suffix, "annotated_lambda");
  if (!annotated) return false;
  return directChild(annotated, "lambda_literal")?.id === lambda.id;
}

export function callIsTopLevelBrace(call: TsNode): boolean {
  for (let node = call.parent; node; node = node.parent) {
    if (node.type === "source_file") return true;
    if (node.text.trimStart().startsWith("{")) return false;
  }
  return false;
}

export function isExemptLawInput(stringNode: TsNode, lawLambdas: ReadonlySet<number>, text: string): boolean {
  const ancestors: TsNode[] = [];
  for (let node: TsNode | null = stringNode.parent; node; node = node.parent) ancestors.push(node);
  let lawIndex = -1;
  for (let i = 0; i < ancestors.length; i++) {
    const node = ancestors[i];
    if (node && node.type === "lambda_literal" && lawLambdas.has(node.id)) {
      lawIndex = i;
      break;
    }
  }
  if (lawIndex < 0) return false;
  // Old rule: string sits at brace depth 1 inside the law block and at paren depth 2.
  let parens = 0;
  for (let i = 0; i < lawIndex; i++) {
    const node = ancestors[i];
    if (!node) continue;
    if (node.type === "lambda_literal" && node.text.trimStart().startsWith("{")) return false;
    if (node.type === "value_arguments" || node.type === "parenthesized_expression") parens++;
  }
  if (parens !== 2) return false;

  // The literal is the sole argument of rootProject.file(...) or rootProject.layout.projectDirectory.dir(...),
  // directly inside inputs.file(...) / inputs.files(...).
  const innerArgs = ancestors.find((n) => n.type === "value_arguments");
  if (!innerArgs || innerArgs.parent?.type !== "call_suffix") return false;
  const innerCall = innerArgs.parent.parent;
  if (!innerCall || innerCall.type !== "call_expression") return false;
  const innerCallee = childrenOf(innerCall)[0];
  const innerPath = innerCallee ? navigationPath(innerCallee) : undefined;
  if (!innerPath || innerPath.quoted.some((q) => q)) return false;
  const isFile = innerPath.names.length === 2 && innerPath.names[0] === "rootProject" && innerPath.names[1] === "file";
  const isDir =
    innerPath.names.length === 4 &&
    innerPath.names[0] === "rootProject" && innerPath.names[1] === "layout" &&
    innerPath.names[2] === "projectDirectory" && innerPath.names[3] === "dir";
  if (!isFile && !isDir) return false;
  const innerValues = namedOf(innerArgs).filter((n) => n.type === "value_argument");
  if (innerValues.length !== 1 || !innerValues[0]) return false;
  const innerParts = namedOf(innerValues[0]).filter((n) => !isComment(n));
  if (innerParts.length !== 1 || innerParts[0]?.id !== stringNode.id) return false;
  const after = peekToken(text, stringNode.endIndex, false);
  if (after.k !== "sym" || after.t !== ")") return false;

  // The second paren ancestor is the inputs.file / inputs.files call itself.
  let valueArgsSeen = 0;
  let outerCall: TsNode | undefined;
  for (const node of ancestors.slice(0, lawIndex)) {
    if (node.type !== "value_arguments") continue;
    valueArgsSeen++;
    if (valueArgsSeen === 2) {
      outerCall = node.parent?.type === "call_suffix" ? node.parent.parent ?? undefined : undefined;
      break;
    }
  }
  if (!outerCall || outerCall.type !== "call_expression") return false;
  const outerCallee = childrenOf(outerCall)[0];
  const outerPath = outerCallee ? navigationPath(outerCallee) : undefined;
  if (!outerPath || outerPath.quoted.some((q) => q)) return false;
  return outerPath.names.length === 2 && outerPath.names[0] === "inputs" &&
    (outerPath.names[1] === "file" || outerPath.names[1] === "files");
}
