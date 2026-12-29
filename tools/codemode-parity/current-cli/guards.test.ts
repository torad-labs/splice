import { describe, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { copyFileSync, appendFileSync, existsSync, mkdtempSync, mkdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { compareControlPackets, gatewayInputBytes, hostCellId, hostCellIds, protocolSequence } from "./compare";
import { compareGatewayScenario } from "./gateway";
import { nativeCompletion } from "./native-events";
import { actionItems, isTitleRequest, yieldedCell } from "./scripted-upstream";
import { runTerminal } from "./terminal";
import type { CliRun, CliScenario, ObjectValue } from "./types";

const scenario: CliScenario = { schema: 1, id: "guard", actions: [{ kind: "exec", source: 'text("value");' }] };
const hash = (value: string | Uint8Array) => createHash("sha256").update(value).digest("hex");
const header = "Script completed\nWall time 0.0 seconds\nOutput:\n";
const input: ObjectValue[] = [
  { type: "custom_tool_call", call_id: "probe-guard-0", name: "exec", input: scenario.actions[0]!.kind === "exec" ? scenario.actions[0]!.source : "" },
  { type: "custom_tool_call_output", call_id: "probe-guard-0", id: "generated-output", output: [{ type: "input_text", text: header }, { type: "input_text", text: "value" }] },
];
const source = (): CliRun => ({
  schema: 1, scenarioId: "guard", scenario, nonce: "a".repeat(32), inputSha256: hash(JSON.stringify(scenario)),
  reference: { cli: { path: "cli", sha256: "b".repeat(64) }, host: { path: "host", sha256: "c".repeat(64) }, sourceRevision: "d".repeat(40) },
  directory: "owned", completion: { sessionId: "native", finalText: "final", sourceFile: "native.jsonl" },
  observations: [{ request: 2, input: structuredClone(input) }], taskRequests: 2, auxiliaryRequests: 0, hostProcesses: [{ pid: 1, sha256: "c".repeat(64) }],
  cliProcess: { pid: 2, sha256: "b".repeat(64), startTicks: "3", exit: 0 },
});
const candidate = (): ObjectValue => ({ nonce: "a".repeat(32), inputSha256: hash(gatewayInputBytes(scenario)), posted: [structuredClone(input)] });

/** Stands in for Java: it answers as the packaged gateway does, and writes its output in the middle of a letter. */
const gatewayStandIn = `import { appendFileSync, existsSync, readFileSync } from "node:fs";
import { createHash } from "node:crypto";
const [, classpath, , , caseId, nonce, directory] = process.argv.slice(2);
if (existsSync(import.meta.dir + "/change-runner")) appendFileSync(classpath.split(":")[1], "changed");
const posted = JSON.parse(readFileSync(import.meta.dir + "/posted.json", "utf8"));
console.error(JSON.stringify({ type: "parity/identity", nativeHostPid: 1 }));
const bytes = Buffer.from(JSON.stringify({ pid: process.pid, caseId, nonce, posted, scope: "real-native-runtime-through-production-gateway",
  outcomes: ["Success"], inputSha256: createHash("sha256").update(readFileSync(directory + "/scenario.json")).digest("hex") }));
const inside = bytes.indexOf(Buffer.from("λ")) + 1;
process.stdout.write(bytes.subarray(0, inside));
await Bun.sleep(150);
process.stdout.write(bytes.subarray(inside));
`;

describe("real-client evidence guards", () => {
  test("native completion cannot come from terminal text, aborted turns, a second conversation or an unpinned host", async () => {
    const directory = mkdtempSync(join(tmpdir(), "codemode-cli-events-"));
    try {
      const sessions = join(directory, "sessions"); mkdirSync(sessions);
      const path = join(sessions, "native.jsonl");
      const rows = [{ type: "session_meta", payload: { id: "native" } }, { type: "event_msg", payload: { type: "task_complete", last_agent_message: "actual" } }];
      writeFileSync(path, rows.map(row => JSON.stringify(row)).join("\n") + "\n");
      expect(nativeCompletion(directory)?.finalText).toBe("actual");
      writeFileSync(path, rows.concat([{ type: "event_msg", payload: { type: "turn_aborted", last_agent_message: "" } }]).map(row => JSON.stringify(row)).join("\n") + "\n");
      expect(nativeCompletion(directory)).toBeNull();
      writeFileSync(path, rows.map(row => JSON.stringify(row)).join("\n") + "\n");
      writeFileSync(join(sessions, "helper.jsonl"), JSON.stringify(rows[1]) + "\n");
      expect(nativeCompletion(directory)).toBeNull();
      rmSync(join(sessions, "helper.jsonl"));
      writeFileSync(path, rows.concat([{ type: "session_meta", payload: { id: "another" } }]).map(row => JSON.stringify(row)).join("\n") + "\n");
      expect(nativeCompletion(directory)).toBeNull();
      if (process.platform !== "linux") return;
      const shell = realpathSync("/bin/sh"), pinned = join(directory, "codex-code-mode-host"), other = join(directory, "codex-code-mode-host-other");
      copyFileSync(shell, pinned); copyFileSync(shell, other); appendFileSync(other, "other");
      const run = (command: string, timeoutMs: number) => runTerminal({ argv: [shell, "-c", command], cwd: directory, home: join(directory, "empty"), directory: join(directory, "terminal"),
        expectedHostSha256: hash(readFileSync(pinned)), expectedCliSha256: hash(readFileSync(shell)), hostExpectation: { kind: "required" }, timeoutMs });
      const child = (host: string) => `"${host}" -c "sleep 4; :" &`;
      await expect(run(`${child(pinned)} wait`, 1000)).rejects.toThrow("before timeout");
      await expect(run(`${child(pinned)} ${child(other)} wait`, 4000)).rejects.toThrow("other than the pinned one");
    } finally { rmSync(directory, { recursive: true }); }
  });

  test("title classification requires both the exact instruction and the sole title schema", () => {
    const body: ObjectValue = { text: { format: { type: "json_schema", schema: { type: "object", properties: { title: { type: "string" } } } } }, input: [{ type: "message", content: [{ text: "ordinary task" }] }] };
    expect(isTitleRequest(body)).toBe(false);
    body.input = [{ type: "message", content: [{ text: "Generate a concise, single-line task title of at most 36 characters for this task" }] }];
    expect(isTitleRequest(body)).toBe(true);
    body.text = { format: { type: "json_schema", schema: { type: "object", properties: { title: { type: "string" }, another: { type: "string" } } } } };
    expect(isTitleRequest(body)).toBe(false);
  });

  test("wait binds the actual primary status rather than a notification or arbitrary later text", () => {
    const yielded = "Script running with cell ID native-7\nWall time 0.0 seconds\nOutput:\n";
    const rows: ObjectValue[] = [
      { type: "custom_tool_call_output", call_id: "exec", output: yielded },
      { type: "custom_tool_call_output", call_id: "exec", name: "exec", output: "notification" },
    ];
    expect(yieldedCell(rows, "exec")).toBe("native-7");
    expect(() => yieldedCell([{ ...rows[0]!, output: [{ type: "input_text", text: header }, { type: "input_text", text: yielded }] }], "exec")).toThrow();
    expect(() => yieldedCell([rows[0]!, rows[0]!], "exec")).toThrow();
    expect(yieldedCell([{ ...rows[0]!, output: [{ type: "input_text", text: yielded }] }], "exec")).toBe("native-7");
    for (const output of [[{ type: "input_image", text: yielded }], [{ type: "input_text", text: yielded.replace("0.0 seconds", "bogus") }]]) {
      expect(() => yieldedCell([{ ...rows[0]!, output }], "exec")).toThrow();
    }
    expect(actionItems({ schema: 1, id: "wait", actions: [{ kind: "wait", terminate: true }] }, 0, rows, "exec")[0]?.arguments).toBe('{"cell_id":"native-7","yield_time_ms":1000,"terminate":true}');
  });

  test("caller bytes, output types, result text, sequence, rounds and bound input and program identity remain material", async () => {
    expect(() => compareControlPackets(source(), candidate())).not.toThrow();
    const changed = candidate(); changed.nonce = "e".repeat(32);
    expect(() => compareControlPackets(source(), changed)).toThrow();
    const stale = candidate(); stale.inputSha256 = "0".repeat(64);
    expect(() => compareControlPackets(source(), stale)).toThrow();
    for (const replacement of [header, [{ type: "input_text", text: header }, { type: "input_text", text: "wrong" }]]) {
      const value = candidate(); (value.posted as ObjectValue[][])[0]![1]!.output = replacement;
      expect(() => compareControlPackets(source(), value)).toThrow();
    }
    const wrongSource = candidate(); (wrongSource.posted as ObjectValue[][])[0]![0]!.input = 'text("different");';
    expect(() => compareControlPackets(source(), wrongSource)).toThrow();
    const wrongOrder = candidate(); (wrongOrder.posted as ObjectValue[][])[0]!.reverse();
    expect(() => compareControlPackets(source(), wrongOrder)).toThrow();
    const callerItemId = structuredClone(input); callerItemId[0]!.id = "caller-owned-item";
    expect(protocolSequence(callerItemId)).not.toEqual(protocolSequence(input));

    const second = input.map(item => ({ ...item, call_id: "probe-guard-1" })), all = [...input, ...second];
    const rounds = source(); rounds.observations = [[], input, all].map((items, index) => ({ request: index + 1, input: items }));
    expect(() => compareControlPackets(rounds, { ...candidate(), posted: [[], input, all] })).not.toThrow();
    expect(() => compareControlPackets(rounds, { ...candidate(), posted: [[], [], all] })).toThrow("another round");
    expect(() => compareControlPackets(rounds, { ...candidate(), posted: [[], all] })).toThrow("another round");
    expect(() => compareControlPackets(rounds, { ...candidate(), posted: [[], second, all] })).toThrow("rewrote or reordered");

    const directory = mkdtempSync(join(tmpdir(), "codemode-cli-gateway-"));
    try {
      const file = (name: string, bytes: string, mode = 0o600) => { const path = join(directory, name); writeFileSync(path, bytes, { mode }); return { path, sha256: hash(bytes) }; };
      const jar = file("splice.jar", "production classes"), probeRunner = file("probes.jar", "probe classes");
      file("gateway.ts", gatewayStandIn);
      const java = file("java", `#!/bin/sh\nexec "${process.execPath}" "${join(directory, "gateway.ts")}" "$@"\n`, 0o700).path;
      const run = source(); run.reference.host = file("host", "host bytes");
      (run.observations[0]!.input[1]!.output as ObjectValue[])[1]!.text = "λ";
      file("posted.json", JSON.stringify(run.observations.map(observation => observation.input)));
      const compare = (name: string, runner = probeRunner) => compareGatewayScenario({ java, jar, probeRunner: runner, source: run, directory: join(directory, name) });
      expect((await compare("accepted")).candidate.posted).toEqual(run.observations.map(observation => observation.input));
      await expect(compare("other-runner", { ...probeRunner, sha256: "0".repeat(64) })).rejects.toThrow("Probe runner identity differs");
      expect(existsSync(join(directory, "other-runner"))).toBe(false);
      file("change-runner", "");
      await expect(compare("changed-runner")).rejects.toThrow("Probe runner changed during execution");
    } finally { rmSync(directory, { recursive: true }); }
  });

  test("Splice's cell handle stands for the host id only in its exact form and for one session binding", () => {
    const binding = "g1:3394cc31-3a2b-4223-a04a-7d1974aecc5a:", other = "g1:af8fc1c8-dba3-4f1e-88c8-1725987c10b6:";
    const wait = (cell: string): ObjectValue => ({ type: "function_call", name: "wait", call_id: "w", arguments: JSON.stringify({ cell_id: cell }) });
    const running = (cell: string): ObjectValue => ({ type: "custom_tool_call_output", call_id: "e", output: `Script running with cell ID ${cell}\nWall time 0.0 seconds\nOutput:\n` });
    expect(hostCellIds([running(binding + "3"), wait(binding + "3")])).toEqual([running("3"), wait("3")]);
    expect(hostCellIds([wait(binding + "4")])).not.toEqual([wait("3")]);
    expect(() => hostCellIds([running(binding + "3"), wait(other + "3")])).toThrow("more than one session binding");
    for (const altered of [binding.replace("g1", "g2") + "3", binding + "x", binding.replace("-4223-", "-1223-") + "3"]) expect(hostCellIds([wait(altered)])).toEqual([wait(altered)]);
    expect(hostCellId(binding + "3")).toBe("3");
    const missing = (text: string): ObjectValue => ({ type: "function_call_output", call_id: "w", output: [{ type: "input_text", text: header }, { type: "input_text", text }] });
    expect(hostCellIds([missing(`Script error:\nexec cell ${binding}3 not found`)])).toEqual([missing("Script error:\nexec cell 3 not found")]);
    // The same text in a script, its result, a notification or a message is the caller's, and names no session either.
    const callers: ObjectValue[] = [{ type: "custom_tool_call", name: "exec", call_id: "e", input: `text("${other}7")` }, { ...running(other + "7"), name: "exec" },
      { type: "custom_tool_call_output", call_id: "e", output: [{ type: "input_text", text: header }, { type: "input_text", text: other + "7" }] }, { role: "user", content: other + "7" }];
    expect(hostCellIds([running(binding + "3"), ...callers])).toEqual([running("3"), ...callers]);
  });
});
