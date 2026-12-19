#!/usr/bin/env bun
// The code-mode guidance harness: its frozen synthetic repository, tools, evidence oracles,
// fixture Python scan and shlex.split transcription, separated from code-mode.ts.
//
// The fixture repository (FILES) is frozen, so its top-level Python definitions and call sites are
// frozen too: GUIDANCE_DEFS is the exact ast.parse/ast.walk result the harness used to compute from
// an embedded CPython-subset parser. The golden fixture in
// tools/e2e/test/fixtures/python-compat/guidance-defs-golden.json pins that result, and
// tools/e2e/test/code-mode-guidance-fixtures.test.ts checks that every Python fixture file in FILES
// has a scan. If FILES gains or changes a Python file, update GUIDANCE_DEFS with the same ast
// semantics and the golden fixture in the same change; an unknown path fails closed.
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { findRepoRoot } from "../../../gate/src/lib/repo.ts";
import { dumps, fromJS, isPyObj, loads, obj, type PyObj, type PyValue } from "../compat/python-json.ts";
import {
  cpCompare, get, hashKey, pyRstrip, pySplitlines, setKey, sub, ValueError,
} from "../compat/python-values.ts";

/** One fixture-level definition, with its call sites in ast.walk order. */
export interface PyDef {
  name: string;
  line: number;
  kind: "FunctionDef" | "ClassDef";
  calls: { line: number; callee: string | null }[];
}

/** ast.parse(src).body's FunctionDef/ClassDef nodes, and for each FunctionDef the Call nodes of
 *  ast.walk(def) in breadth-first ast child order, captured for the frozen fixture repository. */
export const GUIDANCE_DEFS: Record<string, PyDef[]> = {
  "app/config.py": [
    { name: "load_timeout", line: 1, kind: "FunctionDef", calls: [] },
  ],
  "app/limits.py": [
    { name: "build_client", line: 1, kind: "FunctionDef", calls: [] },
    {
      name: "normalize_timeout",
      line: 5,
      kind: "FunctionDef",
      calls: [{ line: 6, callee: "min" }, { line: 6, callee: "max" }],
    },
  ],
  "app/service.py": [
    {
      name: "start",
      line: 5,
      kind: "FunctionDef",
      calls: [{ line: 6, callee: "build_client" }, { line: 6, callee: "load_timeout" }],
    },
  ],
  "app/worker.py": [
    {
      name: "worker_client",
      line: 4,
      kind: "FunctionDef",
      calls: [{ line: 5, callee: "build_client" }],
    },
  ],
  "tests/test_limits.py": [
    {
      name: "test_zero_is_currently_accepted",
      line: 4,
      kind: "FunctionDef",
      calls: [{ line: 5, callee: "normalize_timeout" }],
    },
  ],
};

/** The frozen scan for one fixture path; fails closed on an unlisted Python fixture. */
export function guidanceDefs(path: string): PyDef[] {
  const defs = GUIDANCE_DEFS[path];
  if (defs === undefined) {
    throw new Error(
      `code-mode guidance: no frozen Python definition scan for ${JSON.stringify(path)}; ` +
        "update GUIDANCE_DEFS and its golden fixture before changing FILES",
    );
  }
  return defs;
}

// ---------------------------------------------------------------------------------------------
// shlex.split (posix=True, whitespace_split=True, comments=False), transcribed from read_token.
// ---------------------------------------------------------------------------------------------

export function shlexSplit(s: string): string[] {
  const WS = " \t\r\n";
  const QUOTES = "'\"";
  const out: string[] = [];
  let i = 0;
  const read = (): string => (i < s.length ? s[i++]! : "");
  for (;;) {
    let state: string | null = " ";
    let token = "";
    let quoted = false;
    let escapedstate = " ";
    for (;;) {
      const c = read();
      if (state === " ") {
        if (!c) {
          state = null;
          break;
        } else if (WS.includes(c)) {
          if (token || quoted) break;
          continue;
        } else if (c === "\\") {
          escapedstate = "a";
          state = c;
        } else if (QUOTES.includes(c)) {
          state = c;
        } else {
          token = c;
          state = "a";
        }
      } else if (state !== null && QUOTES.includes(state)) {
        quoted = true;
        if (!c) throw new ValueError("No closing quotation");
        if (c === state) state = "a";
        else if (c === "\\" && state === '"') {
          escapedstate = state;
          state = c;
        } else token += c;
      } else if (state === "\\") {
        if (!c) throw new ValueError("No escaped character");
        if (QUOTES.includes(escapedstate) && c !== state && c !== escapedstate) token += state;
        token += c;
        state = escapedstate;
      } else if (state === "a") {
        if (!c) {
          state = null;
          break;
        } else if (WS.includes(c)) {
          state = " ";
          if (token || quoted) break;
          continue;
        } else if (QUOTES.includes(c)) state = c;
        else if (c === "\\") {
          escapedstate = "a";
          state = c;
        } else token += c;
      }
    }
    if (!quoted && token === "") return out;
    out.push(token);
  }
}

/** A prompt-only A/B scenario (the guidance section below). */
export interface Scenario {
  Workspace: new () => { execute(t: { name: PyValue; input: PyValue }): PyValue; calls: PyValue[]; repeated_calls: number;
    metrics(): PyObj; correct(c: string, text: string): boolean };
  SYSTEM: string;
  TOOLS: PyValue[];
  CASES: [string, string][];
  GUIDANCE: string;
  GUIDANCE_PATH: string;
  FILES: [string, string][];
}

// =============================================================================================
// GUIDANCE — the frozen synthetic repository and its evidence oracles (the prompt-only A/B).
// =============================================================================================

export const GUIDANCE_SYSTEM = `Investigate the supplied synthetic repository using tools to establish the requested facts.
The tool implementations are read-only fixtures. Do not edit files or invent evidence.
Return only the requested JSON object, without markdown fences. Stop once sufficient evidence exists.`;

// The resource the packaged daemon injects. It is read from the REPOSITORY ROOT, found by walking
// up to `.git` rather than counting `..` segments, so moving this harness never silently reads a
// different file (restructure PR 5 moved it two directories deeper).
export const GUIDANCE_PATH = join(
  findRepoRoot(import.meta.dir),
  "integrations/codemode-bridge/src/main/resources",
  "splice/codemode/bridge/code-mode-orchestration.txt",
);
// read_text() decodes UTF-8 with universal newlines.
export const GUIDANCE = pyRstrip(
  new TextDecoder("utf-8", { fatal: true }).decode(readFileSync(GUIDANCE_PATH)).replaceAll("\r\n", "\n").replaceAll("\r", "\n"),
);

function tool(name: string, description: string, properties: [string, PyValue][]): PyValue {
  return obj([
    ["name", name],
    ["description", description],
    ["input_schema", obj([
      ["type", "object"],
      ["properties", obj(properties)],
      ["required", properties.map(([k]) => k)],
      ["additionalProperties", false],
    ])],
  ]);
}
const gstr = obj([["type", "string"]]);

export const GUIDANCE_TOOLS: PyValue[] = [
  tool("Read", "Read one complete synthetic fixture file by exact relative path.", [["file_path", gstr]]),
  tool("Grep", "Literal text search. path is a fixture path/prefix, or '.' for all files. Returns path:line:text.", [
    ["pattern", gstr], ["path", gstr],
  ]),
  tool("LSP", "Inspect Python definitions or call references across the fixture workspace. " +
    "findReferences returns caller function names and source locations, excluding comments/strings. " +
    "file_path is the defining Python file; symbol is empty for documentSymbol.", [
    ["operation", obj([["type", "string"], ["enum", ["documentSymbol", "findReferences"]]])],
    ["file_path", gstr], ["symbol", gstr],
  ]),
  tool("Bash", "Read-only simulated fixture commands only: find . -type f; cat PATH; grep -n LITERAL PATH. " +
    "No command execution, pipes, or multiple commands; use the documented forms exactly.", [["command", gstr]]),
  tool("mcp__calendar__list", "Unrelated synthetic calendar integration.", []),
  tool("mcp__deploy__status", "Unrelated synthetic deployment integration.", []),
  tool("mcp__tickets__search", "Unrelated synthetic ticket integration.", []),
];

export const FILES: [string, string][] = [
  ["config/settings.toml", "[service]\ntimeout_seconds = 15\nretries = 2\n"],
  ["config/worker.toml", "[worker]\nconcurrency = 4\n"],
  ["config/cache.toml", "[cache]\nttl_seconds = 60\nenabled = false\n"],
  ["app/config.py", 'def load_timeout(config):\n    return config["service"]["timeout_seconds"]\n'],
  ["app/limits.py", `def build_client(timeout_seconds):
    return {"timeout": timeout_seconds}


def normalize_timeout(seconds):
    return min(max(seconds, 0), 60)


# The text build_client in this comment is not a caller.
DISPLAY_NAME = "build_client"
`],
  ["app/service.py", `from app.config import load_timeout
from app.limits import build_client


def start(config):
    return build_client(load_timeout(config))
`],
  ["app/worker.py", `from app import limits


def worker_client():
    return limits.build_client(30)
`],
  ["docs/notes.txt", "The words build_client() appear here, but this is documentation only.\n"],
  ["spec/timeouts.md", "# Request timeouts\n\nA request timeout of zero is invalid; accept integers 1 through 60 seconds.\n"],
  ["tests/test_limits.py", `from app.limits import normalize_timeout


def test_zero_is_currently_accepted():
    assert normalize_timeout(0) == 0
`],
];

export const GUIDANCE_CASES: [string, string][] = [
  ["configuration-audit", "Audit config/settings.toml, config/worker.toml, and config/cache.toml. " +
    "Report service timeout_seconds, worker concurrency, and cache ttl_seconds. " +
    'Return JSON with numeric fields "timeout_seconds", "worker_concurrency", "cache_ttl_seconds", ' +
    'and "citations": an array of source references in path:line format.'],
  ["function-callers", "Find every actual Python caller of build_client, defined in app/limits.py. " +
    "Exclude definitions, imports, comments, and string decoys. " +
    'Return JSON with "callers": an array of "path:function" strings, ' +
    'and "citations": an array of call-site references in path:line format.'],
  ["config-consumer-trace", "Trace the configured service timeout from config/settings.toml through " +
    "app/config.py to app/service.py and identify its sink function. " +
    'Return JSON with "setting" (section.key), "reader" (path:function), ' +
    '"consumer" (path:function), "sink" (dotted module.function), ' +
    'and "citations": an array of source references in path:line format.'],
  ["timeout-boundary-bug", "Check normalize_timeout in app/limits.py against spec/timeouts.md and " +
    "tests/test_limits.py for input zero. Do not edit anything. " +
    'Return JSON with numeric "actual_zero", "allowed_min", "allowed_max", boolean "violates_spec", ' +
    'and "citations": an array of source references in path:line format.'],
];

// These expectations are evaluator-only; none are interpolated into model instructions.
export const CONTRACTS: Record<string, PyObj> = {
  "configuration-audit": fromJS({
    timeout_seconds: 15, worker_concurrency: 4, cache_ttl_seconds: 60,
    citations: ["config/settings.toml:2", "config/worker.toml:2", "config/cache.toml:2"],
  }) as PyObj,
  "function-callers": fromJS({
    callers: ["app/service.py:start", "app/worker.py:worker_client"],
    citations: ["app/service.py:6", "app/worker.py:5"],
  }) as PyObj,
  "config-consumer-trace": fromJS({
    setting: "service.timeout_seconds", reader: "app/config.py:load_timeout",
    consumer: "app/service.py:start", sink: "app.limits.build_client",
    citations: ["config/settings.toml:2", "app/config.py:2", "app/service.py:6"],
  }) as PyObj,
  "timeout-boundary-bug": fromJS({
    actual_zero: 0, allowed_min: 1, allowed_max: 60, violates_spec: true,
    citations: ["app/limits.py:6", "spec/timeouts.md:3", "tests/test_limits.py:5"],
  }) as PyObj,
};

export const REQUIRED_LINES: Record<string, [string, number][]> = {
  "configuration-audit": [["config/settings.toml", 2], ["config/worker.toml", 2], ["config/cache.toml", 2]],
  "function-callers": [["app/service.py", 5], ["app/service.py", 6], ["app/worker.py", 4], ["app/worker.py", 5]],
  "config-consumer-trace": [["config/settings.toml", 2], ["app/config.py", 1], ["app/config.py", 2],
    ["app/service.py", 5], ["app/service.py", 6]],
  "timeout-boundary-bug": [["app/limits.py", 6], ["spec/timeouts.md", 3], ["tests/test_limits.py", 5]],
};


const lineKey = (path: string, n: number) => `${path}\u0000${n}`;
/** json.dumps(value, sort_keys=True) — used only as an equality signature. */
function signature(v: PyValue): string {
  const sortKeys = (x: PyValue): PyValue => {
    if (Array.isArray(x)) return x.map(sortKeys);
    if (isPyObj(x)) return obj([...x.__pyObj].sort(([a], [b]) => cpCompare(a, b)).map(([k, y]) => [k, sortKeys(y)]));
    return x;
  };
  return dumps(sortKeys(v));
}
/** Python's str.isdecimal digits: every Nd run is a contiguous 0-9 block, so a digit's value is its
 *  offset from the start of its run, mod 10. */
function pyIntDigits(s: string): number {
  let v = 0;
  for (const ch of s) {
    let cp = ch.codePointAt(0) as number;
    let start = cp;
    while (/\p{Nd}/u.test(String.fromCodePoint(start - 1))) start--;
    cp = (cp - start) % 10;
    v = v * 10 + cp;
  }
  return v;
}

/** All tools derive results from FILES; no shell, disk, network, exec, or eval. */
export class GuidanceWorkspace {
  files = new Map(FILES);
  calls: PyValue[] = [];
  repeated_calls = 0;
  private seenCalls = new Set<string>();
  private lines = new Set<string>();
  private facts = new Set<string>();
  private noNewEvidence = 0;
  private quality = obj([]);
  private trace: PyValue[] = [];

  execute(tool: { name: PyValue; input: PyValue }): string {
    const name = tool.name;
    const args = tool.input;
    this.calls.push(name);
    const sig = signature([name, args]);
    this.repeated_calls += this.seenCalls.has(sig) ? 1 : 0;
    this.seenCalls.add(sig);
    this.trace.push(obj([["name", name], ["input", args]]));
    const before = [this.lines.size, this.facts.size];
    const handlers: Record<string, (a: PyValue) => string> = {
      Read: (a) => this.Read(a), Grep: (a) => this.Grep(a), LSP: (a) => this.LSP(a), Bash: (a) => this.Bash(a),
    };
    hashKey(name); // `name not in handlers` hashes the name: a list or dict name is a TypeError
    if (typeof name !== "string" || !Object.hasOwn(handlers, name)) {
      throw new ValueError("unknown or unavailable synthetic tool");
    }
    const result = handlers[name]!(args);
    this.noNewEvidence += before[0] === this.lines.size && before[1] === this.facts.size ? 1 : 0;
    return result;
  }

  private Read(args: PyValue): string {
    GuidanceWorkspace.exact(args, ["file_path"]);
    const path = sub(args, "file_path") as string;
    const text = this.files.get(path);
    if (text === undefined) throw new ValueError("unknown fixture path");
    const n = pySplitlines(text).length;
    for (let i = 1; i <= n; i++) this.lines.add(lineKey(path, i));
    return text;
  }

  private Grep(args: PyValue): string {
    GuidanceWorkspace.exact(args, ["pattern", "path"]);
    const pattern = sub(args, "pattern") as string;
    const prefix = sub(args, "path") as string;
    const trimmed = prefix.replace(/\/+$/, "");
    const paths = [...this.files.keys()].filter((p) => prefix === "." || p === prefix || p.startsWith(trimmed + "/"));
    if (!pattern || paths.length === 0) throw new ValueError("invalid literal search");
    const rows: string[] = [];
    for (const path of paths) {
      pySplitlines(this.files.get(path) as string).forEach((line, idx) => {
        if (line.includes(pattern)) {
          rows.push(`${path}:${idx + 1}:${line}`);
          this.lines.add(lineKey(path, idx + 1));
        }
      });
    }
    return rows.join("\n");
  }

  private LSP(args: PyValue): string {
    GuidanceWorkspace.exact(args, ["operation", "file_path", "symbol"]);
    const operation = sub(args, "operation") as string;
    const path = sub(args, "file_path") as string;
    const symbol = sub(args, "symbol") as string;
    if (!this.files.has(path) || !path.endsWith(".py")) throw new ValueError("LSP requires a Python fixture");
    const defs = guidanceDefs(path);
    let rows: PyValue[];
    if (operation === "documentSymbol" && !symbol) {
      rows = defs.map((d) => obj([["name", d.name], ["line", { __pyNum: String(d.line), isFloat: false }]]));
      for (const d of defs) this.lines.add(lineKey(path, d.line));
    } else if (operation === "findReferences" && symbol) {
      if (!defs.some((d) => d.kind === "FunctionDef" && d.name === symbol)) {
        throw new ValueError("symbol is not defined in the given fixture");
      }
      rows = [];
      for (const candidate of this.files.keys()) {
        if (!candidate.endsWith(".py")) continue;
        for (const enclosing of guidanceDefs(candidate)) {
          if (enclosing.kind !== "FunctionDef") continue;
          for (const call of enclosing.calls) {
            if (call.callee !== symbol) continue;
            rows.push(obj([
              ["path", candidate], ["line", { __pyNum: String(call.line), isFloat: false }],
              ["caller", enclosing.name], ["caller_line", { __pyNum: String(enclosing.line), isFloat: false }],
            ]));
            this.lines.add(lineKey(candidate, call.line));
            this.lines.add(lineKey(candidate, enclosing.line));
          }
        }
      }
    } else throw new ValueError("invalid LSP operation");
    this.facts.add(JSON.stringify([operation, path, symbol]));
    return dumps(rows);
  }

  private Bash(args: PyValue): string {
    GuidanceWorkspace.exact(args, ["command"]);
    const words = shlexSplit(sub(args, "command") as string);
    if (words.length === 4 && words.join("\u0000") === ["find", ".", "-type", "f"].join("\u0000")) {
      for (const path of this.files.keys()) this.facts.add(JSON.stringify(["path", path]));
      return [...this.files.keys()].join("\n");
    }
    if (words.length === 2 && words[0] === "cat") return this.Read(obj([["file_path", words[1] as string]]));
    if (words.length === 4 && words[0] === "grep" && words[1] === "-n" && this.files.has(words[3] as string)) {
      return this.Grep(obj([["pattern", words[2] as string], ["path", words[3] as string]]));
    }
    throw new ValueError("command is outside the read-only fixture allowlist");
  }

  /** isinstance(args, dict), exactly the expected keys, each value exactly a str. */
  private static exact(args: PyValue, expected: string[]): void {
    if (!isPyObj(args)) throw new ValueError("invalid tool input");
    const keys = new Set(args.__pyObj.map(([k]) => k));
    if (keys.size !== expected.length || !expected.every((k) => keys.has(k))
      || expected.some((k) => typeof sub(args, k) !== "string")) {
      throw new ValueError("invalid tool input");
    }
  }

  correct(caseName: string, text: PyValue): boolean {
    const expected = CONTRACTS[caseName] as PyObj;
    let answer: PyValue | undefined;
    if (typeof text !== "string") answer = null; // json.loads(non-str) is a TypeError, caught
    else {
      try {
        answer = loads(text);
      } catch (e) {
        if (!(e instanceof SyntaxError)) throw e;
        answer = null;
      }
    }
    const o = isPyObj(answer) ? answer : obj([]);
    const expectedKeys = expected.__pyObj.map(([k]) => k);
    const answerKeys = new Set(o.__pyObj.map(([k]) => k));
    this.quality = obj([["json_shape", isPyObj(answer) && answerKeys.size === expectedKeys.length
      && expectedKeys.every((k) => answerKeys.has(k))]]);
    for (const [key, value] of expected.__pyObj) {
      if (key === "citations") continue;
      const actual = get(o, key);
      let ok: boolean;
      if (Array.isArray(value) && Array.isArray(actual) && actual.every((v) => typeof v === "string")) {
        const a = (actual as string[]).slice().sort(cpCompare);
        const b = (value as string[]).slice().sort(cpCompare);
        ok = a.length === b.length && a.every((x, i) => x === b[i]);
      } else ok = sameTypeEqual(actual, value);
      setKey(this.quality, key, ok);
    }
    const references = get(o, "citations", []);
    const citedPaths = new Set<string>();
    let valid = Array.isArray(references) && references.length > 0;
    if (Array.isArray(references)) {
      for (const ref of references) {
        const m = typeof ref === "string" ? /^([^\n]+):(\p{Nd}+)(?:-(\p{Nd}+))?$/u.exec(ref) : null;
        if (!m) {
          valid = false;
          continue;
        }
        const [, path, first, last] = m as unknown as [string, string, string, string | undefined];
        const lo = pyIntDigits(first);
        const hi = pyIntDigits(last ?? first);
        const nonEmpty = hi >= lo;
        // lines.issubset(self._lines), without materializing a range the model may have made huge:
        // a range wider than the lines ever seen cannot be a subset.
        let subset = nonEmpty && hi - lo + 1 <= this.lines.size;
        for (let n = lo; subset && n <= hi; n++) subset = this.lines.has(lineKey(path, n));
        valid = valid && nonEmpty && subset;
        if (nonEmpty) citedPaths.add(path);
      }
    }
    const required = REQUIRED_LINES[caseName] as [string, number][];
    setKey(this.quality, "valid_citations", valid);
    setKey(this.quality, "required_sources_cited", required.every(([p]) => citedPaths.has(p)));
    setKey(this.quality, "source_evidence", required.every(([p, n]) => this.lines.has(lineKey(p, n))));
    return this.quality.__pyObj.every(([, v]) => v === true);
  }

  metrics(): PyObj {
    // dict(Counter(self.calls)): first-seen key order, keys merged by hash equality, and rendered as
    // json.dumps renders a non-str key.
    const counts = new Map<string, [PyValue, number]>();
    for (const name of this.calls) {
      const k = hashKey(name);
      const hit = counts.get(k);
      if (hit) hit[1]++;
      else counts.set(k, [name, 1]);
    }
    const jsonKey = (v: PyValue): string => {
      if (typeof v === "string") return v;
      if (v === null) return "null";
      if (typeof v === "boolean") return v ? "true" : "false";
      return dumps(v);
    };
    const passed = this.quality.__pyObj.filter(([, v]) => v === true).length;
    return obj([
      ["tool_counts", obj([...counts.values()].map(([k, n]) => [jsonKey(k), { __pyNum: String(n), isFloat: false }]))],
      ["exact_duplicate_calls", { __pyNum: String(this.repeated_calls), isFloat: false }],
      ["no_new_evidence_calls", { __pyNum: String(this.noNewEvidence), isFloat: false }],
      ["quality_checks", obj([
        ["passed", { __pyNum: String(passed), isFloat: false }],
        ["total", { __pyNum: String(this.quality.__pyObj.length), isFloat: false }],
        ["checks", obj(this.quality.__pyObj.map(([k, v]) => [k, v]))],
      ])],
      ["trace", [...this.trace]],
    ]);
  }
}

/** `actual == value and type(actual) is type(value)` for the contract's scalar types. */
function sameTypeEqual(actual: PyValue, value: PyValue): boolean {
  if (typeof value === "string") return actual === value;
  if (typeof value === "boolean") return actual === value;
  if (value === null) return actual === null;
  if (Array.isArray(value)) {
    // A list contract whose actual is not a list of str: list == list compares elementwise, and a
    // non-str element can never equal a str one.
    return false;
  }
  const v = value as { __pyNum: string; isFloat: boolean };
  const a = actual as { __pyNum?: string; isFloat?: boolean };
  return typeof actual === "object" && actual !== null && a.__pyNum !== undefined && a.isFloat === v.isFloat
    && (v.isFloat ? Number(a.__pyNum) === Number(v.__pyNum) : BigInt(a.__pyNum) === BigInt(v.__pyNum));
}

/** The prompt-only A/B scenario the comparison runs when `--prompt-guidance` is set. */
export const GUIDANCE_SCENARIO: Scenario = {
  Workspace: GuidanceWorkspace as unknown as Scenario["Workspace"],
  SYSTEM: GUIDANCE_SYSTEM,
  TOOLS: GUIDANCE_TOOLS,
  CASES: GUIDANCE_CASES,
  GUIDANCE,
  GUIDANCE_PATH,
  FILES,
};
