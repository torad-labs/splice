// Shared types, constants, character helpers and tree-sitter parsers.
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { gunzipSync } from "node:zlib";
import { Language, Parser, type Tree } from "web-tree-sitter";
export type TsNode = import("web-tree-sitter").Node;

/** A top-level class or object, as a unit `test` task sees it. */
export interface TestClassDecl {
  readonly name: string;
  /** Tagged as a law: the unit task excludes it and `lawTest` runs it. */
  readonly law: boolean;
  /** A concrete class whose own body declares a JUnit test, with nothing on the class that could keep JUnit from running it. */
  readonly runnable: boolean;
}

export interface SourceScan {
  /** Every comment, string, template and bracket closes. A source that does not is one the selection cannot see into. */
  readonly parsed: boolean;
  readonly packageName: string;
  /** The names other files can refer to: its top-level declarations but file-private functions and properties, and its JVM facade. */
  readonly declared: readonly string[];
  /** The names of the sealed classes and interfaces it declares, at any depth. */
  readonly sealed: readonly string[];
  /** It declares a top-level operator function, which a file in its package, or one importing the package whole, can use unnamed. */
  readonly operators: boolean;
  /** The packages it imports whole (`import a.b.*`). */
  readonly wildcards: readonly string[];
  /** What it imports by name, as written before any alias (`a.b.C`, `a.b.C.Companion.f`). */
  readonly imports: readonly string[];
  /** The declared names that are functions or properties, which only code can use: reflection reaches them through a class. */
  readonly values: readonly string[];
  /** Every identifier in its code and in its string literals. Comments are not read. */
  readonly tokens: ReadonlySet<string>;
  /** Every identifier in its code, string templates included, and none from a string literal's own text. */
  readonly code: ReadonlySet<string>;
  /** The text of its string literals, without their templates. */
  readonly strings: readonly string[];
  /** Its top-level classes and objects. */
  readonly classes: readonly TestClassDecl[];
  /** It loads classes the analysis cannot name: a class name computed at run time, a service loader, a classpath scan. */
  readonly loadsByName: boolean;
  /** If discovery consists solely of ServiceLoader.load(T::class.java), the simple name T. Binding it needs the tree. */
  readonly loadedService: string | undefined;
}

export const MODIFIERS = new Set([
  "public", "private", "protected", "internal", "open", "final", "abstract", "sealed", "data", "enum", "annotation", "inner",
  "value", "inline", "noinline", "crossinline", "operator", "infix", "suspend", "tailrec", "external", "const", "lateinit",
  "override", "expect", "actual", "companion", "vararg", "reified", "static", "default", "synchronized", "native", "transient",
  "volatile", "strictfp",
]);
export const TEST_ANNOTATIONS = new Set(["Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate"]);
/** Class annotations that never keep JUnit from running the class's tests. Any other one might (a tag, a condition, a custom meta-annotation). */
export const SAFE_CLASS_ANNOTATIONS = new Set([
  "Suppress", "TestInstance", "Execution", "Timeout", "ExtendWith", "DisplayName", "DisplayNameGeneration", "OptIn", "Isolated",
  "ResourceLock", "TestMethodOrder", "TestClassOrder", "Nested",
]);
/** Method annotations that can keep JUnit from running the method here. */
export const SKIPS_METHOD = /^(Disabled|Tag|Tags|EnabledIf.*|DisabledIf.*|EnabledOn.*|DisabledOn.*|EnabledFor.*|DisabledFor.*)$/;
export const DISCOVERY = new Set(["ServiceLoader", "ClassGraph", "Reflections"]);
export const IDENTIFIER = /[\p{L}_][\p{L}\p{N}_]*/gu;
export const WORD = /^[\p{L}_][\p{L}\p{N}_]*$/u;
export const NUMERIC_LITERAL_KINDS = new Set([
  "long_literal", "unsigned_literal", "real_literal", "integer_literal", "hex_literal", "bin_literal",
]);
export const DECLARES_NAMES = new Set(["class", "interface", "object", "typealias", "fun", "val", "var", "package", "import"]);
export const OTHER_IDENTIFIER_KINDS = new Set(["simple_identifier", "type_identifier", "interpolated_identifier"]);
export const JAVA_IDENTIFIER_KINDS = new Set(["identifier", "type_identifier"]);
export const STRING_TEXT_KINDS = new Set(["string_content", "string_fragment", "multiline_string_fragment", "escape_sequence"]);
export const EXCLUDED_CLASS_MODIFIERS = ["abstract", "sealed", "private", "inner", "enum", "annotation", "data", "value", "expect"];

export const isDigit = (c: number): boolean => c >= 48 && c <= 57;
export const isAsciiLetter = (c: number): boolean => (c >= 97 && c <= 122) || (c >= 65 && c <= 90) || c === 95;
export const isLetter = (c: number): boolean => isAsciiLetter(c) || (c > 127 && /\p{L}/u.test(String.fromCharCode(c)));
export const isIdentPart = (c: number): boolean => isAsciiLetter(c) || isDigit(c) || (c > 127 && /[\p{L}\p{N}]/u.test(String.fromCharCode(c)));

export const ESCAPES: Readonly<Record<string, string>> = { t: "\t", n: "\n", r: "\r", b: "\b", f: "\f", "0": "\0" };
export const isBackticked = (text: string): boolean => text.length >= 2 && text.startsWith("`") && text.endsWith("`");
export const stripBackticks = (text: string): string => (isBackticked(text) ? text.slice(1, -1) : text);

// ─── tree-sitter loading ────────────────────────────────────────────────────────────────────────────

export const loadGrammar = async (asset: string): Promise<Language> => {
  const compressed = readFileSync(fileURLToPath(new URL(`../grammars/${asset}`, import.meta.url)));
  return Language.load(gunzipSync(compressed));
};

await Parser.init();
const kotlinGrammar = new Parser().setLanguage(await loadGrammar("kotlin.wasm.gz"));
export const javaParser = new Parser().setLanguage(await loadGrammar("java.wasm.gz"));

/** Where the `by` stands of the first class or object whose body the grammar took for a lambda. */
function swallowedBody(node: TsNode): number | undefined {
  for (const child of node.namedChildren) {
    if (child === null) continue;
    if (child.type === "explicit_delegation" && !node.nextNamedSibling) {
      // In `by made { … }` the first call owns the braces; whatever follows it was swallowed into the same expression.
      let call: TsNode | null = child.namedChildren.at(-1) ?? null;
      while (call && call.type !== "call_expression") call = call.namedChildren[0] ?? null;
      if (call?.namedChildren.at(-1)?.namedChildren.at(-1)?.type === "annotated_lambda") return child.children.find((part) => part?.type === "by")?.startIndex;
    }
    const inside = swallowedBody(child);
    if (inside !== undefined) return inside;
  }
  return undefined;
}

/** The syntax of [text], at its own offsets. The grammar reads `class A : B by made { … }` as a call with a lambda and takes
 *  the rest of the file into it, without an error: until Dec 29, 2026 the tests in four files were invisible to the gate for
 *  that. Such a `by` is read as the comma of a second supertype, which has the same length and names the same things. */
export function parseKotlin(text: string): Tree | null {
  const tree = kotlinGrammar.parse(text);
  const by = tree === null || !/\bby\b/.test(text) ? undefined : swallowedBody(tree.rootNode);
  if (by === undefined) return tree;
  tree!.delete();
  return parseKotlin(`${text.slice(0, by)}, ${text.slice(by + 2)}`);
}
export interface ImportInfo {
  readonly path: string;
  readonly wildcard: boolean;
  readonly alias: string | undefined;
  readonly start: number;
  readonly end: number;
}

export interface Occurrence {
  readonly node: TsNode;
  readonly raw: string;
  readonly name: string;
  readonly quoted: boolean;
}

export interface ScanState {
  readonly java: boolean;
  readonly text: string;
  readonly imports: Set<string>;
  readonly wildcards: Set<string>;
  readonly importsInfo: ImportInfo[];
  readonly code: Set<string>;
  readonly strings: string[];
  readonly serviceLoader: Occurrence[];
  readonly charsetMentions: Occurrence[];
  readonly shadowed: Set<string>;
  readonly sealed: Set<string>;
  readonly classes: TestClassDecl[];
  operators: boolean;
  loadsByName: boolean;
  unknownLoader: boolean;
}
