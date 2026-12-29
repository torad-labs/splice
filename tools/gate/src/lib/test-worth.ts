// Finds tests that cannot catch a bug a person would meet, in Kotlin and TypeScript.
//
//   asserts-nothing   it checks no outcome, so it passes whatever the code does.
//   echo              every value it expects is one it handed over itself, and it hands over no other: a method took its
//                     parameters, or a stand-in's answer came back. The product changed and chose nothing.
//   counts-calls      it expects a number of calls on its own stand-in, which no person can see.
//   no-entrance       it never enters the product the way the world does (an HTTP request, a socket, a process, a command
//                     line). It calls code directly, so it stays green when the parts no longer fit together.
//
// A test is judged with every helper and fixture it reaches. Data that crosses a real entrance and comes back the same is
// what an integration test is for, so `echo` and `counts-calls` hold only for a test with no entrance.
import { readFileSync } from "node:fs";
import { dirname, join, normalize } from "node:path";
import ts from "typescript";
import { childrenOf, declarationModifiers, declarationName, directChild, functionName, namedOf, propertyName } from "./kotlin-source/ast.ts";
import { kotlinParser, TEST_ANNOTATIONS, type TsNode } from "./kotlin-source/core.ts";
import { extractStringLiteral } from "./kotlin-source/strings.ts";
import { workingTreeFiles } from "./sources.ts";

export type Fault = "asserts-nothing" | "echo" | "counts-calls" | "no-entrance";

export interface TestFinding {
  readonly file: string;
  readonly line: number;
  readonly name: string;
  readonly fault: Fault;
  readonly why: string;
}

/** A declaration of a test source: a test, or something tests reach. */
interface Unit {
  readonly name: string;
  readonly file: string;
  readonly line: number;
  readonly isTest: boolean;
  /** Whether other files can name it. */
  readonly isTopLevel: boolean;
  readonly refs: Set<string>;
  readonly given: Set<string>;
  /** The values each assertion expects; none for one that judges something else, such as a state or a condition. */
  readonly expected: Set<string>[];
  asserts: number;
  countsCalls: boolean;
  hasEntrance: boolean;
}

const KOTLIN_TEST_SOURCE = /(?:^|\/)src\/(?:test|testFixtures)\/.*\.kt$/;
const TS_TEST = /\.(?:test|spec)\.tsx?$/;
const TS_HELPER = /(?:^|\/)(?:_[^/]+|(?:test|tests|fixtures|e2e|testing)\/.+)\.tsx?$/;
/** An assertion, or a wait that fails when what it waits for does not come. */
const ASSERTS = /^(?:assert|expect|verify|should|fail$|check|confirm|judge|until|waitFor|withTimeout|await[A-Z]|eventually|see$|poll$)/;
/** Values that are in every test and say nothing of where they came from. */
const COMMON = new Set(["", "0", "1", "true", "false", "null"]);
const CALL_COUNT = /(?:calls|callCount|invocations|timesCalled|toHaveBeenCalled\w*)$/i;
const CONTAINERS = new Set(["listOf", "setOf", "mapOf", "arrayOf", "listOfNotNull", "linkedMapOf", "sortedSetOf", "Pair", "Triple"]);

const KOTLIN_ENTRANCE = new Set([
  "testApplication", "ProcessBuilder", "ProcessRunner", "Socket", "SocketChannel", "ServerSocket", "HttpServer", "embeddedServer",
  "HttpURLConnection", "openConnection", "newHttpClient", "UnixDomainSocketAddress", "InetSocketAddress",
]);
const TS_ENTRANCE = new Set(["fetch", "WebSocket", "spawn", "spawnSync", "execFile", "execFileSync", "serve", "listen", "connect", "createServer", "launch", "goto"]);

/** One test source: what it declares, and which files each name it does not declare may come from. */
interface Source {
  readonly file: string;
  readonly units: readonly Unit[];
  /** Kotlin: the package. TypeScript: none. */
  readonly home: string | undefined;
  /** The `shared` key (Declarations) of each name an import brings, under the name it has here. */
  readonly imports: ReadonlyMap<string, string>;
}

const unitOf = (name: string, file: string, line: number, isTest: boolean, isTopLevel: boolean): Unit => ({
  name, file, line, isTest, isTopLevel, refs: new Set(), given: new Set(), expected: [], asserts: 0, countsCalls: false, hasEntrance: false,
});

const addValue = (into: Set<string>, value: string): void => {
  if (!COMMON.has(value)) into.add(value);
};

// ─── Kotlin ───────────────────────────────────────────────────────────────────────────────────────

const KOTLIN_NUMBERS = new Set(["integer_literal", "long_literal", "real_literal", "hex_literal", "unsigned_literal"]);

function kotlinCallee(call: TsNode): string | undefined {
  const target = namedOf(call)[0];
  if (target?.type === "simple_identifier") return target.text;
  if (target?.type !== "navigation_expression") return undefined;
  return directChild(namedOf(target).at(-1) ?? target, "simple_identifier")?.text;
}

function kotlinArguments(call: TsNode): TsNode[] {
  const suffix = namedOf(call).find((node) => node.type === "call_suffix");
  const list = suffix && directChild(suffix, "value_arguments");
  return list ? namedOf(list).filter((node) => node.type === "value_argument") : [];
}

/** How many of an assertion's arguments are judged; what follows is the message for a person who reads a failure. */
function judgedArguments(name: string): number {
  if (/^assert(?:True|False|Null|NotNull)$/.test(name)) return 1;
  return name.startsWith("assert") ? 2 : 1;
}

function readKotlin(node: TsNode, unit: Unit, values: Set<string>): void {
  const isExpected = values !== unit.given;
  if (node.type === "string_literal") {
    addValue(values, extractStringLiteral(node, false).value);
  } else if (KOTLIN_NUMBERS.has(node.type)) {
    addValue(values, node.text.replace(/[_L]/g, ""));
  } else if (node.type === "simple_identifier" || node.type === "type_identifier") {
    unit.refs.add(node.text.replace(/`/g, ""));
    if (KOTLIN_ENTRANCE.has(node.text)) unit.hasEntrance = true;
  }
  if (node.type === "throw") unit.asserts += 1;
  if (node.type === "call_expression") {
    const name = kotlinCallee(node) ?? "";
    // A client on Ktor's MockEngine never leaves the test.
    if (name === "HttpClient" && !node.text.includes("MockEngine")) unit.hasEntrance = true;
    if (ASSERTS.test(name)) {
      unit.asserts += 1;
      const judged = kotlinArguments(node).slice(0, judgedArguments(name));
      if (judged.length === 2 && judged.some((argument) => CALL_COUNT.test(argument.text.replace(/\.(?:get\(\)|size)$/, ""))) &&
        judged.some((argument) => /^\d+$/.test(argument.text))) {
        unit.countsCalls = true;
      }
      const expected = new Set<string>();
      unit.expected.push(expected);
      for (const child of namedOf(node)) {
        if (child.type !== "call_suffix") readKotlin(child, unit, unit.given);
        else {
          for (const part of namedOf(child)) if (part.type !== "value_arguments") readKotlin(part, unit, unit.given);
          for (const argument of judged) readKotlin(argument, unit, expected);
        }
      }
      return;
    }
    const keeps = isExpected && CONTAINERS.has(name);
    for (const child of namedOf(node)) readKotlin(child, unit, keeps ? values : unit.given);
    return;
  }
  for (const child of childrenOf(node)) if (!child.type.endsWith("comment")) readKotlin(child, unit, values);
}

const packageOf = (text: string): string => /^package ([\w.]+)/m.exec(text)?.[1] ?? "";

function kotlinSource(file: string, text: string): Source {
  const tree = kotlinParser.parse(text);
  if (!tree) throw new Error(`test-worth: ${file} could not be parsed`);
  const units: Unit[] = [];
  const add = (node: TsNode, name: string | undefined, isTest: boolean): void => {
    if (name === undefined) return;
    const unit = unitOf(name, file, node.startPosition.row + 1, isTest, node.parent?.type === "source_file");
    readKotlin(node, unit, unit.given);
    unit.refs.delete(name);
    units.push(unit);
  };
  const visit = (node: TsNode): void => {
    for (const child of namedOf(node)) {
      if (child.type === "function_declaration") {
        add(child, functionName(child), declarationModifiers(child, false).anns.some(({ name }) => TEST_ANNOTATIONS.has(name)));
      } else if (child.type === "property_declaration") {
        add(child, propertyName(child), false);
      } else if (child.type === "class_declaration" || child.type === "object_declaration") {
        const body = directChild(child, "class_body");
        const members = body ? namedOf(body) : [];
        // A class of tests is not itself something a test reaches; what it holds is.
        const hasTests = members.some((member) => member.type === "function_declaration" &&
          declarationModifiers(member, false).anns.some(({ name }) => TEST_ANNOTATIONS.has(name)));
        if (!hasTests) add(child, declarationName(child, false), false);
        if (body) visit(body);
      }
    }
  };
  visit(tree.rootNode);
  tree.delete();
  const imports = new Map<string, string>();
  for (const [, path = "", alias] of text.matchAll(/^import ([\w.`]+)(?: as (\w+))?/gm)) {
    imports.set(alias ?? path.split(".").at(-1) ?? "", path);
  }
  return { file, units, home: packageOf(text), imports };
}

// ─── TypeScript ───────────────────────────────────────────────────────────────────────────────────

function tsCallee(call: ts.CallExpression): string {
  const target = call.expression;
  if (ts.isIdentifier(target)) return target.text;
  return ts.isPropertyAccessExpression(target) ? target.name.text : "";
}

const isFunction = (node: ts.Node): boolean => ts.isArrowFunction(node) || ts.isFunctionExpression(node);

/** The test [node] registers: its title, and what is judged as its body. */
function registeredTest(node: ts.Node): { title: ts.Expression; parts: readonly ts.Node[] } | undefined {
  if (!ts.isCallExpression(node)) return undefined;
  const [title, ...rest] = node.arguments;
  if (!title || !rest.some(isFunction)) return undefined;
  const root = node.expression.getText().split(/[.(]/)[0];
  return root === "test" || root === "it" ? { title, parts: [node.expression, ...rest] } : undefined;
}

/** The `expect(...)` a matcher such as `.not.toEqual(...)` hangs on. */
function expectBelow(node: ts.Expression): ts.CallExpression | undefined {
  let at: ts.Expression = node;
  while (ts.isPropertyAccessExpression(at) || (ts.isCallExpression(at) && !/^(?:expect|assert)$/.test(tsCallee(at)))) at = at.expression;
  return ts.isCallExpression(at) ? at : undefined;
}

function readTs(node: ts.Node, unit: Unit, values: Set<string>): void {
  // A test a function registers is a unit of its own.
  if (registeredTest(node)) return;
  if (ts.isStringLiteralLike(node)) addValue(values, node.text);
  else if (ts.isNumericLiteral(node)) addValue(values, node.text);
  else if (ts.isIdentifier(node)) unit.refs.add(node.text);
  if (ts.isThrowStatement(node)) unit.asserts += 1;
  if (ts.isTaggedTemplateExpression(node) && /(?:^|\.)\$$/.test(node.tag.getText())) unit.hasEntrance = true;
  if (ts.isCallExpression(node) || ts.isNewExpression(node)) {
    const name = ts.isCallExpression(node) ? tsCallee(node) : node.expression.getText();
    if (TS_ENTRANCE.has(name)) unit.hasEntrance = true;
    if (ts.isCallExpression(node)) {
      if (ASSERTS.test(name)) unit.asserts += 1;
      const below = /^to[A-Z]/.test(name) || name === "rejects" ? expectBelow(node.expression) : undefined;
      if (below) {
        const count = node.arguments[0]?.getText() ?? "";
        if (/^toHaveBeenCalled/.test(name) || (/^\d+$/.test(count) && CALL_COUNT.test(below.arguments[0]?.getText() ?? ""))) unit.countsCalls = true;
        const expected = new Set<string>();
        unit.expected.push(expected);
        readTs(node.expression, unit, unit.given);
        for (const argument of node.arguments) readTs(argument, unit, expected);
        return;
      }
    }
    ts.forEachChild(node, (child) => readTs(child, unit, unit.given));
    return;
  }
  ts.forEachChild(node, (child) => readTs(child, unit, values));
}

function tsSource(file: string, text: string): Source {
  const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true);
  const units: Unit[] = [];
  const add = (node: ts.Node, name: string, isTest: boolean, parts: readonly ts.Node[] = [node]): Unit => {
    const unit = unitOf(name, file, source.getLineAndCharacterOfPosition(node.getStart()).line + 1, isTest, true);
    for (const part of parts) readTs(part, unit, unit.given);
    unit.refs.delete(name);
    units.push(unit);
    return unit;
  };
  const factories = new Set<string>();
  const calls: ts.CallExpression[] = [];
  /** [within] is the function around [node]. What it declares is its own, but the tests it registers are the file's. */
  const visit = (node: ts.Node, within?: string): void => {
    const registered = registeredTest(node);
    if (registered) {
      const { title, parts } = registered;
      const unit = add(node, ts.isStringLiteralLike(title) ? title.text : title.getText(), true, parts);
      if (within !== undefined) {
        unit.refs.add(within);
        factories.add(within);
      }
      return;
    }
    if (ts.isCallExpression(node)) calls.push(node);
    if (within === undefined && (ts.isFunctionDeclaration(node) || ts.isClassDeclaration(node)) && node.name) {
      const name = node.name.text;
      add(node, name, false);
      ts.forEachChild(node, (child) => visit(child, name));
      return;
    }
    if (within === undefined && ts.isVariableDeclaration(node) && node.initializer) {
      const names = namesOf(node.name);
      for (const name of names) add(node, name, false);
      if (isFunction(node.initializer)) ts.forEachChild(node.initializer, (child) => visit(child, names[0]));
      return;
    }
    ts.forEachChild(node, (child) => visit(child, within));
  };
  visit(source);
  // What a caller hands a function that registers tests is part of those tests.
  for (const call of calls) if (factories.has(tsCallee(call))) add(call, tsCallee(call), false, call.arguments);
  const imports = new Map<string, string>();
  for (const statement of source.statements) {
    if (!ts.isImportDeclaration(statement) || !ts.isStringLiteral(statement.moduleSpecifier)) continue;
    const path = statement.moduleSpecifier.text;
    if (!path.startsWith(".")) continue;
    const from = normalize(join(dirname(file), path)).replace(/\.(?:js|tsx?)$/, "");
    const names = statement.importClause?.namedBindings;
    if (names && ts.isNamedImports(names)) for (const name of names.elements) imports.set(name.name.text, `${from}#${(name.propertyName ?? name.name).text}`);
  }
  return { file, units, home: undefined, imports };
}

function namesOf(name: ts.BindingName): string[] {
  if (ts.isIdentifier(name)) return [name.text];
  return name.elements.flatMap((element) => (ts.isOmittedExpression(element) ? [] : namesOf(element.name)));
}

// ─── The judgement ────────────────────────────────────────────────────────────────────────────────

/** Finds what a name in a test source stands for: its own file's, then what it imports, then its own package's. Parsing is what
 *  takes the time, so a file is parsed when a test in it is judged or a name one reaches may be declared in it. */
class Declarations {
  private readonly parsed = new Map<string, Source>();
  private readonly shared = new Map<string, readonly Unit[]>();
  /** The Kotlin files of each package, with their texts, and each TypeScript file under its path without the extension. */
  private readonly homes: ReadonlyMap<string, readonly { file: string; text: string }[]>;

  constructor(files: readonly string[], private readonly read: (file: string) => string) {
    this.homes = Map.groupBy(files.map((file) => ({ file, text: read(file) })), ({ file, text }) =>
      file.endsWith(".kt") ? packageOf(text) : file.replace(/\.tsx?$/, ""));
  }

  source(file: string): Source {
    const known = this.parsed.get(file);
    if (known) return known;
    const source = (file.endsWith(".kt") ? kotlinSource : tsSource)(file, this.read(file));
    this.parsed.set(file, source);
    return source;
  }

  /** The top-level declarations of [key]: a package and a name in Kotlin, a file and a name in TypeScript. */
  private named(key: string): readonly Unit[] {
    const known = this.shared.get(key);
    if (known) return known;
    const [, home = "", name = ""] = /^(.*?)[#.]?([^#.]*)$/.exec(key) ?? [];
    const units = (this.homes.get(home) ?? []).filter(({ text }) => text.includes(name))
      .flatMap(({ file }) => this.source(file).units)
      .filter((unit) => unit.name === name && !unit.isTest && unit.isTopLevel);
    this.shared.set(key, units);
    return units;
  }

  of(unit: Unit, name: string): readonly Unit[] {
    const source = this.source(unit.file);
    const own = source.units.filter((one) => one.name === name && !one.isTest);
    if (own.length > 0) return own;
    const from = source.imports.get(name);
    if (from === undefined && source.home === undefined) return [];
    return this.named(from ?? `${source.home}.${name}`);
  }
}

/** The test, and every helper and fixture it reaches. */
function reach(test: Unit, declared: Declarations): Unit[] {
  const seen = new Set<Unit>([test]);
  const queue = [test];
  for (let unit = queue.pop(); unit; unit = queue.pop()) {
    for (const name of unit.refs) {
      for (const next of declared.of(unit, name)) {
        if (seen.has(next)) continue;
        seen.add(next);
        queue.push(next);
      }
    }
  }
  return [...seen];
}

function judge(test: Unit, reached: readonly Unit[]): { fault: Fault; why: string } | undefined {
  if (!reached.some((unit) => unit.asserts > 0)) return { fault: "asserts-nothing", why: "it checks no outcome" };
  if (reached.some((unit) => unit.hasEntrance)) return undefined;
  const given = new Set(reached.filter((unit) => unit.file === test.file).flatMap((unit) => [...unit.given]));
  const expected = new Set(test.expected.flatMap((values) => [...values]));
  // One value an assertion: several are an order or a choice the product made.
  const isEcho = test.expected.length > 0 && test.expected.every((values) => values.size === 1 && [...values].every((value) => given.has(value)));
  if (isEcho && [...test.given].every((value) => expected.has(value))) {
    return { fault: "echo", why: `it expects back only what it handed over: ${[...expected].slice(0, 3).map((value) => JSON.stringify(value.slice(0, 40))).join(", ")}` };
  }
  if (test.countsCalls) return { fault: "counts-calls", why: "it expects a number of calls on its own stand-in" };
  return { fault: "no-entrance", why: "it calls code directly and never enters the product by HTTP, a socket, a process or a command" };
}

export function isTestSource(file: string): boolean {
  return KOTLIN_TEST_SOURCE.test(file) || TS_TEST.test(file) || TS_HELPER.test(file);
}

/** Judges every test in [files], the repo-relative test sources, whose texts [read] gives, or only those in files of [changed]. */
export function worthlessTests(files: readonly string[], read: (file: string) => string, changed?: ReadonlySet<string>): { findings: TestFinding[]; tests: number } {
  const sources = files.filter(isTestSource);
  const declared = new Declarations(sources, read);
  const judged = changed === undefined ? sources : sources.filter((file) => changed.has(file));
  const tests = judged.flatMap((file) => declared.source(file).units).filter((unit) => unit.isTest);
  const findings = tests.flatMap((test) => {
    const verdict = judge(test, reach(test, declared));
    return verdict ? [{ file: test.file, line: test.line, name: test.name, ...verdict }] : [];
  });
  return { findings, tests: tests.length };
}

export const TEST_WORTH_BASELINE = "quality/rules/test-worth-baseline.tsv";

const keyOf = ({ fault, file }: Pick<TestFinding, "fault" | "file">): string => `${fault}\t${file}`;

function countsOf(findings: readonly TestFinding[]): Map<string, number> {
  const counts = new Map<string, number>();
  for (const finding of findings) counts.set(keyOf(finding), (counts.get(keyOf(finding)) ?? 0) + 1);
  return counts;
}

/** The baseline's text: how many tests of each fault a file still has. */
export function baselineOf(findings: readonly TestFinding[]): string {
  const rows = [...countsOf(findings)].map(([key, count]) => `${key}\t${count}`).sort();
  return `# Tests written before \`bun tools/gate tests\` that it would reject: fault, file, how many. It only shrinks.\n${rows.join("\n")}\n`;
}

const INSTEAD: Readonly<Record<Fault, string>> = {
  "asserts-nothing": "Assert what a person or a client would see.",
  echo: "Send it through the product and compare what comes out at the other end.",
  "counts-calls": "Assert the result that call was for, at the far end of the product.",
  "no-entrance": "Start the product as its user does and drive it from outside; testApplication, a real socket and the packaged launcher all count.",
};

/** What the baseline does not cover: a new test with a fault, or a file (of [changed], when given) that has fewer than it says. */
export function testWorthProblems(findings: readonly TestFinding[], baseline: string, changed?: ReadonlySet<string>): string[] {
  const allowed = new Map(
    baseline.split("\n").filter((row) => row !== "" && !row.startsWith("#")).map((row): [string, number] => {
      const [fault, file, count] = row.split("\t");
      return [`${fault}\t${file}`, Number(count)];
    }),
  );
  const counts = countsOf(findings);
  const problems: string[] = [];
  for (const [key, count] of counts) {
    const most = allowed.get(key) ?? 0;
    if (count <= most) continue;
    const here = findings.filter((finding) => keyOf(finding) === key);
    const first = here[0]!;
    const named = most === 0 ? here.map(({ line, name }) => `\n        ${first.file}:${line} "${name}"`).join("") : "";
    problems.push(`${first.fault}: ${first.file} has ${count}, and ${most} allowed: ${first.why}. ${INSTEAD[first.fault]}${named}`);
  }
  for (const [key, most] of allowed) {
    if (changed?.has(key.split("\t")[1]!) === false) continue;
    const count = counts.get(key) ?? 0;
    if (count < most) problems.push(`${key.replaceAll("\t", ": ")} is down from ${most} to ${count}: run \`bun tools/gate tests --shrink\` to keep it there`);
  }
  return problems;
}

export function testSourcesOf(repoRoot: string): string[] {
  return workingTreeFiles(repoRoot).filter(isTestSource);
}

export const readIn = (repoRoot: string) => (file: string): string => readFileSync(join(repoRoot, file), "utf8");
