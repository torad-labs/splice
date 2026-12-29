// The frozen guidance fixture repository's Python definition/call scan replaced the embedded
// CPython-subset parser in code-mode.ts. These tests pin the golden ast.walk output, verify every
// Python file in FILES is covered (an unlisted fixture fails closed), and keep the shlex.split
// transcription in code-mode-guidance.ts aligned with CPython's words.
import { describe, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { FILES, GuidanceWorkspace } from "../src/commands/code-mode.ts";
import { GUIDANCE_DEFS, guidanceDefs, shlexSplit } from "../src/commands/code-mode-guidance.ts";
import { obj } from "../src/compat/python-json.ts";

const golden = JSON.parse(
  readFileSync(join(import.meta.dir, "fixtures/python-compat/guidance-defs-golden.json"), "utf8"),
) as typeof GUIDANCE_DEFS;

/** The bytes CPython scanned for the golden facts. A changed source needs a new scan of it, not only a new digest here. */
const SCANNED_SHA256 = {
  "app/config.py": "5f4024932e7fe1c8f03a807d116af073a099c9285bac72fbe87e1a6ba6ef25fc",
  "app/limits.py": "6606d35734116ae67b259fcd4eae5c836b9744c1e98b858c4a667bc74e14a688",
  "app/service.py": "eb16dc9a48795795e8996629d746d25357a006e065cd57b7ac63f83d1edf549f",
  "app/worker.py": "451371438982bf9d91bc3b7f1b10f65f2f26ba523769c51cf9bc00db11a11638",
  "tests/test_limits.py": "369e7b1e8566a938bbcc92f63146fa1fda82fc029d5749774f39ca599cdd8a5d",
};

describe("code-mode guidance fixture scan", () => {
  test("every Python fixture in FILES has a scan entry and no extra entries exist", () => {
    const python = FILES.filter(([path]) => path.endsWith(".py"));
    const pythonPaths = python.map(([path]) => path);
    expect(Object.fromEntries(python.map(([path, source]) => [path, createHash("sha256").update(source).digest("hex")]))).toEqual(SCANNED_SHA256);
    expect(Object.keys(GUIDANCE_DEFS).sort()).toEqual([...pythonPaths].sort());
    for (const path of pythonPaths) expect(guidanceDefs(path)).toEqual(golden[path] as typeof golden[string]);
  });

  test("an unlisted Python fixture fails closed", () => {
    expect(() => guidanceDefs("app/unknown.py")).toThrow(
      'code-mode guidance: no frozen Python definition scan for "app/unknown.py"',
    );
  });

  test("LSP findReferences and documentSymbol return the golden rows", () => {
    const workspace = new GuidanceWorkspace();
    const refs = workspace.execute({
      name: "LSP",
      input: obj([["operation", "findReferences"], ["file_path", "app/limits.py"], ["symbol", "build_client"]]),
    });
    expect(refs).toBe(
      '[{"path": "app/service.py", "line": 6, "caller": "start", "caller_line": 5}, ' +
        '{"path": "app/worker.py", "line": 5, "caller": "worker_client", "caller_line": 4}]',
    );
    const symbols = workspace.execute({
      name: "LSP",
      input: obj([["operation", "documentSymbol"], ["file_path", "app/limits.py"], ["symbol", ""]]),
    });
    expect(symbols).toBe('[{"name": "build_client", "line": 1}, {"name": "normalize_timeout", "line": 5}]');
  });

  test("shlexSplit matches CPython shlex.split golden cases", () => {
    const cases: [string, string[]][] = [
      ["", []],
      ["a b", ["a", "b"]],
      ['a "b c" \'d e\'', ["a", "b c", "d e"]],
      ["a\\ b", ["a b"]],
      ['"a\\"b"', ['a"b']],
      ["'a\\b'", ["a\\b"]],
      ["a\tb\nc", ["a", "b", "c"]],
      ['"" \'\'', ["", ""]],
    ];
    for (const [input, expected] of cases) expect(shlexSplit(input)).toEqual(expected);
    expect(() => shlexSplit('"unclosed')).toThrow("No closing quotation");
    expect(() => shlexSplit("a\\")).toThrow("No escaped character");
  });
});
