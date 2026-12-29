import { describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import {
  CANONICAL_JSON_FILE,
  DUPLICATE_TYPE_BASELINE,
  DUPLICATE_TYPE_RULE,
  HTTP_CLIENT_BASELINE,
  HTTP_CLIENT_RULE,
  JSON_BUILDER_BASELINE,
  JSON_BUILDER_RULE,
  findTopLevelTypes,
  hygieneRatchetProblems,
  newHygieneViolationsInWrite,
} from "../src/lib/hygiene-ratchets.ts";

function makeTempRepo(): string {
  return mkdtempSync(join(tmpdir(), "splice-hygiene-ratchets-"));
}

function writeRel(root: string, rel: string, content: string): void {
  const full = join(root, rel);
  mkdirSync(dirname(full), { recursive: true });
  writeFileSync(full, content, "utf8");
}

function seedEmptyBaselines(root: string): void {
  writeRel(root, JSON_BUILDER_BASELINE, "# empty\n");
  writeRel(root, HTTP_CLIENT_BASELINE, "# empty\n");
  writeRel(root, DUPLICATE_TYPE_BASELINE, "# empty\n");
}

describe("hygiene ratchets (Json builders, HttpClient pools, duplicate top-level types)", () => {
  test("findTopLevelTypes ignores nested classes, comments, strings, templates, 4-quote raw strings, and companion objects", () => {
    const src = `
      package demo
      // class CommentedType
      /* object BlockCommented */
      @Serializable class AnnotatedTop {
        val tmpl = "a \${fn("b")} c"
        val raw = """hello""""
        data class Nested(val x: String = "class QuotedType")
        companion object { fun ignored() = 1 }
      }
      public sealed interface TopInterface
      internal data object TopLeaf : TopInterface
      class OneLine { companion object {} }
    `;
    expect(findTopLevelTypes(src).map((t) => t.name)).toEqual(["AnnotatedTop", "TopInterface", "TopLeaf", "OneLine"]);
  });

  test("catches HttpClient.newHttpClient() and Json(from) { ... } variants", () => {
    const root = makeTempRepo();
    try {
      seedEmptyBaselines(root);
      const src = `
        package demo
        class Sneaky {
          val c = HttpClient.newHttpClient()
          val j = Json(Json) { ignoreUnknownKeys = true }
        }
      `;
      const hits = newHygieneViolationsInWrite(root, "app/src/main/kotlin/demo/Sneaky.kt", src);
      expect(hits.map((h) => h.ruleId).sort()).toEqual([HTTP_CLIENT_RULE, JSON_BUILDER_RULE].sort());
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("RED -> GREEN: blocks new Json builder outside SpliceJson and enforces monotone shrinking", () => {
    const root = makeTempRepo();
    try {
      seedEmptyBaselines(root);
      writeRel(
        root,
        CANONICAL_JSON_FILE,
        "package splice.core.json\npublic object SpliceJson { public val ignoreUnknown = Json { ignoreUnknownKeys = true } }\n",
      );
      expect(hygieneRatchetProblems(root)).toEqual([]);

      // New ad-hoc Json builder in another file is blocked at write time AND by ratchet.
      const offending = "package demo\nclass Foo { private val j = Json { ignoreUnknownKeys = true } }\n";
      const writeHits = newHygieneViolationsInWrite(root, "app/src/main/kotlin/demo/Foo.kt", offending);
      expect(writeHits.map((h) => h.ruleId)).toEqual([JSON_BUILDER_RULE]);

      writeRel(root, "app/src/main/kotlin/demo/Foo.kt", offending);
      expect(hygieneRatchetProblems(root).some((p) => p.includes(JSON_BUILDER_RULE))).toBe(true);

      // Baseline covers legacy occurrence, and removing it requires shrinking the baseline.
      writeRel(root, JSON_BUILDER_BASELINE, "app/src/main/kotlin/demo/Foo.kt\t1\n");
      expect(hygieneRatchetProblems(root)).toEqual([]);

      writeRel(root, "app/src/main/kotlin/demo/Foo.kt", "package demo\nclass Foo\n");
      expect(hygieneRatchetProblems(root).some((p) => p.includes("stale baseline entry"))).toBe(true);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("RED -> GREEN: blocks new ad-hoc HttpClient constructions at write time and in ratchet", () => {
    const root = makeTempRepo();
    try {
      seedEmptyBaselines(root);
      const offending = "package demo\nclass Fetcher { val c = HttpClient.newBuilder().build() }\n";
      const writeHits = newHygieneViolationsInWrite(root, "app/src/main/kotlin/demo/Fetcher.kt", offending);
      expect(writeHits.map((h) => h.ruleId)).toEqual([HTTP_CLIENT_RULE]);

      writeRel(root, "app/src/main/kotlin/demo/Fetcher.kt", offending);
      expect(hygieneRatchetProblems(root)).toEqual([expect.stringContaining(`${HTTP_CLIENT_RULE}: app/src/main/kotlin/demo/Fetcher.kt has 1`)]);

      // The baseline covers the legacy one, and a second beside it is still too many.
      writeRel(root, HTTP_CLIENT_BASELINE, "app/src/main/kotlin/demo/Fetcher.kt\t1\n");
      expect(hygieneRatchetProblems(root)).toEqual([]);
      writeRel(root, "app/src/main/kotlin/demo/Fetcher.kt", offending.replace(" }", "; val d = HttpClient(CIO) }"));
      expect(hygieneRatchetProblems(root)).toEqual([expect.stringContaining("has 2 occurrence(s), exceeding baseline 1")]);

      // Comments and string literals never trigger false positives.
      const clean = 'package demo\n// HttpClient(CIO)\nclass Fetcher { val note = "HttpClient.newBuilder()" }\n';
      expect(newHygieneViolationsInWrite(root, "app/src/main/kotlin/demo/Fetcher.kt", clean)).toEqual([]);
      writeRel(root, HTTP_CLIENT_BASELINE, "# empty\n");
      writeRel(root, "app/src/main/kotlin/demo/Fetcher.kt", clean);
      expect(hygieneRatchetProblems(root)).toEqual([]);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("RED -> GREEN: blocks new duplicate top-level type name colliding with another production file", () => {
    const root = makeTempRepo();
    try {
      seedEmptyBaselines(root);
      writeRel(root, "core/src/main/kotlin/demo/RealOwner.kt", "package demo\npublic class SharedRecord\n");
      expect(hygieneRatchetProblems(root)).toEqual([]);

      const shadow = "package other\ninternal class SharedRecord\n";
      const writeHits = newHygieneViolationsInWrite(root, "app/src/main/kotlin/other/Shadow.kt", shadow);
      expect(writeHits.map((h) => h.ruleId)).toEqual([DUPLICATE_TYPE_RULE]);
      expect(writeHits[0]?.message).toContain("core/src/main/kotlin/demo/RealOwner.kt");

      // Distinct name passes cleanly.
      const distinct = "package other\ninternal class DistinctRecord\n";
      expect(newHygieneViolationsInWrite(root, "app/src/main/kotlin/other/Shadow.kt", distinct)).toEqual([]);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });
});
