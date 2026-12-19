# Tree-sitter grammars for the test-impact source scan

`kotlin-source.ts` parses every Kotlin and Java source of a pushed tree with tree-sitter (through
`web-tree-sitter`) to extract the declarations, references and test classes the pre-push selection
reads. The grammars are WASM modules, loaded once at module start and decompressed from the two
gzipped assets here.

| Asset | Upstream | Version | License | Raw SHA-256 |
|---|---|---|---|---|
| `kotlin.wasm.gz` | `tree-sitter-kotlin-sg` on crates.io (`github.com/ast-grep/tree-sitter-kotlin`) | 0.4.1 | MIT | `db71012f36fff947276a2669c9a28652d5cbf5462a36912301eab82ae76a0574` |
| `java.wasm.gz` | `tree-sitter-java` on npm (`github.com/tree-sitter/tree-sitter-java`) | 0.23.5 | MIT | `4fdeac4ca6ca089f06c6f7e562abcac1733cd465728cc7031ebb73c2019122c4` |

Kotlin uses `tree-sitter-kotlin-sg`, the grammar ast-grep embeds, rather than `@tree-sitter-grammars/tree-sitter-kotlin`:
the latter cannot parse several constructs the repository uses (nested `fun interface`, contextual keyword
identifiers such as `open` and `dynamic`, extension-property syntax). `tree-sitter-kotlin-sg` has 0.4.1 on
crates.io only; it ships no npm package with its WASM module.

## Rebuilding

The assets are the raw WASM modules gzipped with `gzip -9`. Raw checksums are recorded above so a rebuilt
artifact can be compared before replacing it.

```sh
# Kotlin
curl -sL https://static.crates.io/crates/tree-sitter-kotlin-sg/tree-sitter-kotlin-sg-0.4.1.crate | tar xz
tree-sitter build --wasm -o /tmp/kotlin.wasm tree-sitter-kotlin-sg-0.4.1
gzip -9 -c /tmp/kotlin.wasm > kotlin.wasm.gz

# Java (tree-sitter-java@0.23.5 ships tree-sitter-java.wasm)
gzip -9 -c node_modules/tree-sitter-java/tree-sitter-java.wasm > java.wasm.gz
```
