// What the 0.179 qualification checks accept, and what each of them must still reject.
import { describe, expect, test } from "bun:test";
import { canonical } from "./current-protocol";
import { declaredTools } from "./current-discovery";
import { assertNativeEntries } from "./packaging-cases";
import { probePath } from "./interactive-gateway";

describe("a missing cell in two transcripts", () => {
  const answer = (cell: string, named: string) => canonical([{ cell_id: cell }, { Result: { cell_id: cell, error_text: `exec cell ${named} not found` } }]);
  test("agrees when each side names its own id for the same cell", () => {
    expect(answer("g1:2d8717c5:1", "g1:2d8717c5:1")).toEqual(answer("1", "1"));
  });
  test("differs when the sentence names another cell than the one asked for", () => {
    expect(answer("g1:2d8717c5:1", "1")).not.toEqual(answer("1", "1"));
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

test("the interactive scenarios see system commands and Java, not the developer's own programs", () => {
  expect(probePath("/opt/java/bin/java")).toBe("/opt/java/bin:/usr/bin:/bin");
  expect(probePath("/usr/bin/java")).toBe("/usr/bin:/bin");
  expect(() => probePath(null)).toThrow("need java on PATH");
});
