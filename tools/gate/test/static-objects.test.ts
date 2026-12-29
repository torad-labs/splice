import { afterEach, describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  STATIC_OBJECT_BASELINE,
  STATIC_OBJECT_RULE,
  newStaticObjectsInWrite,
  staticObjectRatchetProblems,
  staticObjectsInSource,
} from "../src/lib/static-objects.ts";

const temps: string[] = [];

function makeTree(baseline: string[], files: Record<string, string>): string {
  const dir = mkdtempSync(join(tmpdir(), "gate-static-objects-"));
  temps.push(dir);
  mkdirSync(join(dir, "quality/rules"), { recursive: true });
  writeFileSync(join(dir, STATIC_OBJECT_BASELINE), baseline.join("\n") + "\n", "utf8");
  for (const [rel, body] of Object.entries(files)) {
    const full = join(dir, rel);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, body, "utf8");
  }
  return dir;
}

afterEach(() => {
  while (temps.length > 0) rmSync(temps.pop()!, { recursive: true, force: true });
});

describe("staticObjectsInSource", () => {
  test("catches bare static-method and stateful objects in src/main", () => {
    const code = `
      package splice.demo
      internal object HelperBag {
          fun compute(x: Int): Int = x + 1
      }
      public object GlobalState {
          private val cache = ConcurrentHashMap<String, Int>()
      }
      object InferredState { val seen = mutableListOf<Int>() }
    `;
    const hits = staticObjectsInSource("core/src/main/kotlin/splice/demo/Demo.kt", code);
    expect(hits.map((h) => h.name)).toEqual(["HelperBag", "GlobalState", "InferredState"]);
  });

  test("resists string/char brace smuggling, annotations, generic fun<T>, and ReentrantLock", () => {
    const code = `
      package splice.demo
      object SafeQuotes { const val Q = '"'; const val OPEN = "{" }
      object Sneaky { const val CLOSE = "}"; fun<T> bad(x: T) = x }
      @Suppress("UNUSED") object AnnotatedBad { fun nope() = 1 }
      object LockBag { val lock = ReentrantLock() }
    `;
    const hits = staticObjectsInSource("core/src/main/kotlin/splice/demo/Edge.kt", code);
    expect(hits.map((h) => h.name)).toEqual(["Sneaky", "AnnotatedBad", "LockBag"]);
  });

  test("allows data objects, typed interface/serializer objects, const-only namespaces, classes, and tests", () => {
    const code = `
      package splice.demo
      data object Empty : Result()
      internal object NoOpPort : SomePort {
          override fun run() = Unit
      }
      internal object WireKeys {
          const val FIELD = "field"
          val ALL = listOf(FIELD)
      }
      internal class RealService {
          fun compute(x: Int): Int = x + 1
      }
    `;
    expect(staticObjectsInSource("core/src/main/kotlin/splice/demo/Clean.kt", code)).toEqual([]);
    expect(
      staticObjectsInSource("core/src/test/kotlin/splice/demo/DemoTest.kt", "object TestBag { fun f() = 1 }"),
    ).toEqual([]);
  });
});

describe("staticObjectRatchetProblems and PreToolUse write hook", () => {
  test("blocks a new static-method object at write time and in gate rules, and flags stale baseline entries", () => {
    const tree = makeTree(["core/src/main/kotlin/a/Old.kt::OldBag"], {
      "core/src/main/kotlin/a/Old.kt": "object OldBag { fun a() = 1 }\n",
    });

    // Clean baseline passes.
    expect(staticObjectRatchetProblems(tree)).toEqual([]);

    // Adding a NEW bare static-method object is blocked at write time (PreToolUse).
    const writeBlocked = newStaticObjectsInWrite(
      tree,
      "core/src/main/kotlin/a/New.kt",
      "internal object NewBag { fun bad() = 1 }\n",
    );
    expect(writeBlocked.map((h) => h.key)).toEqual(["core/src/main/kotlin/a/New.kt::NewBag"]);

    // Editing an existing baselined file without adding a NEW object passes write time.
    expect(
      newStaticObjectsInWrite(tree, "core/src/main/kotlin/a/Old.kt", "object OldBag { fun a() = 2 }\n"),
    ).toEqual([]);

    // Adding the file to disk fails the repo ratchet gate.
    writeFileSync(join(tree, "core/src/main/kotlin/a/New.kt"), "internal object NewBag { fun bad() = 1 }\n");
    const addedProblems = staticObjectRatchetProblems(tree);
    expect(addedProblems.length).toBe(1);
    expect(addedProblems[0]).toContain(STATIC_OBJECT_RULE);
    expect(addedProblems[0]).toContain("NewBag");

    // Removing the legacy object without shrinking the baseline fails the monotone ratchet.
    rmSync(join(tree, "core/src/main/kotlin/a/New.kt"));
    writeFileSync(join(tree, "core/src/main/kotlin/a/Old.kt"), "class OldService { fun a() = 1 }\n");
    const staleProblems = staticObjectRatchetProblems(tree);
    expect(staleProblems.length).toBe(1);
    expect(staleProblems[0]).toContain("OldBag");
  });
});
