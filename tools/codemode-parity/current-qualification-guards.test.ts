import { describe, expect, test } from "bun:test";
import { canonical } from "./current-protocol";
import { assertDeferredDiscovery, declaredTools } from "./current-discovery";
import { assertNativeEntries } from "./packaging-cases";
import { probePath } from "./interactive-gateway";
import { assertApiCandidateLaunch } from "./current-core-api-witness";
import { candidateCommand } from "./candidate-command";
import { inJsonCorpus } from "./current-json-fixtures";

describe("a missing cell in two transcripts", () => {
  const answer = (cell: string, named: string) => canonical([{ cell_id: cell }, { Result: { cell_id: cell, error_text: `exec cell ${named} not found` } }]);
  test("agrees when each side names its own id for the same cell", () => {
    expect(answer("g1:2d8717c5:1", "g1:2d8717c5:1")).toEqual(answer("1", "1"));
  });
  test("differs when the sentence names another cell than the one asked for", () => {
    expect(answer("g1:2d8717c5:1", "1")).not.toEqual(answer("1", "1"));
    const passed = (cell_id: string, ...input: unknown[]) => canonical([{ cell_id, runtime_tool_call_id: `call-${cell_id}`, input }]);
    expect(passed("a", { cell_id: "x", result_buffered_for_ns: "1" })).toEqual(passed("b", { cell_id: "x", result_buffered_for_ns: "1" }));
    expect(passed("a", { cell_id: "x" })).not.toEqual(passed("a", { cell_id: "y" }));
    expect(passed("a", { result_buffered_for_ns: "1" })).not.toEqual(passed("a", {}));
  });
  test("gives each session its own numbering, and still tells two cells of one session apart", () => {
    const host = canonical({ sessions: [{ first: { cell_id: "1" }, again: { cell_id: "1" } }, { reopened: { cell_id: "1" } }] });
    expect(canonical({ sessions: [{ first: { cell_id: "a:1" }, again: { cell_id: "a:1" } }, { reopened: { cell_id: "b:1" } }] })).toEqual(host);
    expect(canonical({ sessions: [{ first: { cell_id: "a:1" }, again: { cell_id: "a:2" } }, { reopened: { cell_id: "b:1" } }] })).not.toEqual(host);
  });
  test("keeps every other error text as it is", () => {
    expect(canonical([{ cell_id: "1" }, { Result: { error_text: "cell 1 failed" } }])[1]).toEqual({ Result: { error_text: "cell 1 failed" } });
  });
});

describe("the tools a request declares", () => {
  const exec = { type: "custom", name: "exec" }, wait = { type: "function", name: "wait" };
  test("are found at the top level, in a namespace and in an additional_tools item", () => {
    expect(declaredTools({ tools: [exec, wait] })).toEqual([exec, wait]);
    expect(declaredTools({ input: [{ type: "additional_tools", tools: [{ type: "namespace", name: "functions", tools: [exec, wait] }] }] })).toEqual([exec, wait]);
    const search = (name: string) => JSON.stringify({ tools: [{ name, description: `${name}(args: { value: string }): Promise<unknown> // Lookup value` }] });
    const answered = (call_id: string, ...texts: string[]) => ({ type: "custom_tool_call_output", call_id, output: ["Script completed\n", ...texts].map(text => ({ type: "input_text", text })) });
    const turn = { tools: [{ ...exec, description: "await tools.tool_search Shared MCP Types:" }] };
    const observed = { schema: 1, caseId: "runtime.deferred-search", nonce: "n", scope: "real-native-runtime-through-production-gateway", outcomes: ["Success", "Success", "Success"], declarations: [turn, turn, turn],
      callbacks: [{ id: "1", name: "hidden-tool", arguments: { value: "old-n" }, result: "client-result-0-n" }, { id: "2", name: "fresh.tool", arguments: { value: "new-n" }, result: "client-result-1-n" }],
      posted: [[answered("discover-old-n", search("hidden_tool")), answered("invoke-old-n", "hidden_tool", "client-result-0-n"), answered("discover-new-n", search("fresh_tool")), answered("invoke-new-n", "fresh_tool", "client-result-1-n")]] };
    expect(() => assertDeferredDiscovery(observed, "n")).not.toThrow();
    expect(() => assertDeferredDiscovery({ ...observed, outcomes: [] }, "n")).toThrow("did not finish all production turns");
    expect(() => assertDeferredDiscovery({ ...observed, declarations: [] }, "n")).toThrow("every production turn must declare its tools");
  });
  test("are not taken from any other input item", () => {
    expect(declaredTools({ input: [{ type: "message", tools: [exec] }, { type: "tool_search_output", tools: [exec] }] })).toEqual([]);
  });
});

describe("the native files in the jar", () => {
  const root = "splice/codemode/native/";
  const shipped = ["linux-amd64/codex-code-mode-host.gz", "linux-amd64/host.properties", "grpc/codex.code_mode.v1.proto", "grpc/codex.code_mode.v1.desc", "platforms"].map(name => root + name);
  test("are the host of each shipped target, the wire schema and the target list", () => {
    expect(() => assertNativeEntries(shipped, ["linux-amd64"])).not.toThrow();
  });
  test("may not include a file no one named, nor miss one", () => {
    for (const extra of ["grpc/other.proto", "freebsd-amd64/host.properties", "linux-amd64/helper"]) expect(() => assertNativeEntries([...shipped, root + extra], ["linux-amd64"])).toThrow();
    for (const name of shipped) expect(() => assertNativeEntries(shipped.filter(entry => entry !== name), ["linux-amd64"])).toThrow();
  });
});

test("a ranking case's list of documents is not the JSON corpus", () => {
  expect([{ corpus: "json-value-bytes" }, { corpus: ["json-reader"] }, { corpus: "documents" }, {}].map(inJsonCorpus)).toEqual([true, false, false, false]);
});

test("API rows count only when this jar and this probe runner produced them in this run", () => {
  const jar = { path: "/jars/cand.jar" }, probes = { path: "/jars/probes.jar" }, launch = (...parts: [string, string, string]) => candidateCommand("/opt/java/bin/java", parts[0], parts[1], "--current-core-fixture", parts[2]);
  const check = (argv: string[], runner: typeof probes | undefined = probes) => () => assertApiCandidateLaunch(argv, jar, runner, "run-1");
  expect(check(launch(jar.path, probes.path, "run-1"))).not.toThrow();
  for (const argv of [launch("/jars/other.jar", probes.path, "run-1"), launch(jar.path, "/jars/other-probes.jar", "run-1"), launch(jar.path, probes.path, "run-2"), launch(jar.path + ":/jars/patched.jar", probes.path, "run-1")]) expect(check(argv)).toThrow();
  expect(() => assertApiCandidateLaunch(launch(jar.path, probes.path, "run-1"), jar, undefined, "run-1")).toThrow("names no probe runner");
});

test("the interactive scenarios see system commands and Java, not the developer's own programs", () => {
  expect(probePath("/opt/java/bin/java")).toBe("/opt/java/bin:/usr/bin:/bin");
  expect(probePath("/usr/bin/java")).toBe("/usr/bin:/bin");
  expect(() => probePath(null)).toThrow("need java on PATH");
});
