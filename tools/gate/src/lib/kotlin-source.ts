// One Kotlin or Java source file, read for what the pre-push test selection needs (test-impact.ts): the names it declares at
// top level, the names it mentions in code and in string literals, and the test classes it holds. Pure: text in, facts out.
//
// The syntax comes from tree-sitter (web-tree-sitter with the grammars in ./grammars): declarations, modifiers, annotations,
// sealed families, imports and call shapes are read from the syntax tree, not guessed from tokens. A small closure check
// decides whether comments, strings and brackets all close; a source that does not is reported unparsed, and then every
// identifier of its raw text counts, comments included: the selection that reads this sees more names, never fewer.

export type { SourceScan, TestClassDecl } from "./kotlin-source/core.ts";
export { scanSource } from "./kotlin-source/scan.ts";
export { outsideLawInputs } from "./kotlin-source/law.ts";
