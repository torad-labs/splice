// The frozen guidance fixture repository's Python definition/call scan replaced the embedded
// CPython-subset parser in code-mode.ts. These tests pin the golden ast.walk output, verify every
// Python file in FILES is covered (an unlisted fixture fails closed), and keep the shlex.split
// transcription in code-mode-guidance.ts aligned with CPython's words.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { FILES, GuidanceWorkspace } from "../src/commands/code-mode.ts";
import { GUIDANCE_DEFS, guidanceDefs, shlexSplit } from "../src/commands/code-mode-guidance.ts";
import { obj } from "../src/compat/python-json.ts";

const golden = JSON.parse(
  readFileSync(join(import.meta.dir, "fixtures/python-compat/guidance-defs-golden.json"), "utf8"),
) as typeof GUIDANCE_DEFS;

describe("code-mode guidance fixture scan", () => {
  test("GUIDANCE_DEFS equals the frozen ast.walk golden", () => {
    expect(GUIDANCE_DEFS).toEqual(golden);
  });

  test("every Python fixture in FILES has a scan entry and no extra entries exist", () => {
    const pythonPaths = FILES.map(([path]) => path).filter((path) => path.endsWith(".py"));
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
