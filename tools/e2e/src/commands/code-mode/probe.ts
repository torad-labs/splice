import { dumps, isPyObj, loadsBytes, obj, type PyObj, type PyValue } from "../../compat/python-json.ts";
import { httpRequest, httpsConnection, type UpstreamConnection } from "../../compat/python-http.ts";
import {
  AttributeError, cpCompare, get, hashKey, isHTTPException, isKeyError, isOSError, isTypeError, isValueError,
  iter, KeyError, pyEq, pyIn, pyName, pyRoundInt, setKey, sub, truthy, typeName, ValueError,
} from "../../compat/python-values.ts";
import { type Scenario } from "../code-mode-guidance.ts";
import { MAX_BODY, int } from "./protocol.ts";

function definition(name: string, description: string, properties: [string, PyValue][]): PyValue {
  return obj([["name", name], ["description", description], ["input_schema", obj([
    ["type", "object"], ["properties", obj(properties)], ["required", properties.map(([k]) => k)],
    ["additionalProperties", false],
  ])]]);
}
const str = obj([["type", "string"]]);

export const PROBE_TOOLS: PyValue[] = [
  definition("Read", "Read a named file in the synthetic workspace.", [["file_path", str]]),
  definition("Write", "Replace one synthetic workspace file.", [["file_path", str], ["content", str]]),
  definition("Agent", "Start a background arithmetic job. Its result arrives in a completion notification; do not poll.", [
    ["prompt", str],
  ]),
  definition("mcp__release__lookup", "Look up the next release version.", []),
  ...Array.from({ length: 8 }, (_, i) =>
    definition(`mcp__unrelated__operation_${i}`, "An unrelated integration, not needed by these tasks.", [])),
];

export const PROBE_CASES: [string, string][] = [
  ["lookup-edit", "Read settings.json, change timeout from 10 to 20 without losing other fields, and report UPDATED."],
  ["independent-reads", "Read a.txt, b.txt, and c.txt and report the sum of the three numbers."],
  ["optional-discovery", "Use the release lookup integration to obtain the next release version. Report that version."],
  ["background-result", "Start an Agent to calculate 7 times 8, then report the answer from its completion notification. Do not poll."],
];

/** json.dumps(v, sort_keys=True, ...) as an equality signature. */
function sortedDump(v: PyValue): string {
  const sortKeys = (x: PyValue): PyValue => {
    if (Array.isArray(x)) return x.map(sortKeys);
    if (isPyObj(x)) return obj([...x.__pyObj].sort(([a], [b]) => cpCompare(a, b)).map(([k, y]) => [k, sortKeys(y)]));
    return x;
  };
  return dumps(sortKeys(v), ",", ":");
}
/** set(args) == {names...}: iterating args as Python would, hashing every member. */
function setEquals(args: PyValue, names: string[]): boolean {
  const members = new Set(iter(args).map(hashKey));
  return members.size === names.length && names.every((n) => members.has(hashKey(n)));
}

/** A workspace the probe's tools read: files keyed by the hash of the name they were written under. */
export class ProbeWorkspace {
  files = new Map<string, [PyValue, PyValue]>([
    ["settings.json", '{"timeout":10,"enabled":true}'], ["a.txt", "21"], ["b.txt", "34"], ["c.txt", "55"],
  ].map(([k, v]) => [hashKey(k as string), [k, v] as [PyValue, PyValue]]));
  calls: PyValue[] = [];
  private argumentsSeen = new Set<string>();
  repeated_calls = 0;
  private readPaths = new Set<string>();
  notification: string | null = null;

  execute(tool: { name: PyValue; input: PyValue }): PyValue {
    const name = tool.name;
    const args = tool.input;
    this.calls.push(name);
    const signature = sortedDump([name, args]);
    this.repeated_calls += this.argumentsSeen.has(signature) ? 1 : 0;
    this.argumentsSeen.add(signature);
    if (pyEq(name, "Read") && setEquals(args, ["file_path"])) {
      const path = sub(args, "file_path");
      this.readPaths.add(hashKey(path));
      const hit = this.files.get(hashKey(path));
      if (hit === undefined) throw new KeyError(typeof path === "string" ? `'${path}'` : dumps(path));
      return hit[1];
    }
    if (pyEq(name, "Write") && setEquals(args, ["file_path", "content"])) {
      const path = sub(args, "file_path");
      const key = hashKey(path);
      if (!this.files.has(key)) throw new ValueError("write outside synthetic workspace");
      (this.files.get(key) as [PyValue, PyValue])[1] = sub(args, "content");
      return "Updated synthetic file.";
    }
    if (pyEq(name, "mcp__release__lookup") && !truthy(args)) return '{"version":"0.4.0"}';
    if (pyEq(name, "Agent") && setEquals(args, ["prompt"]) && this.calls.filter((c) => pyEq(c, "Agent")).length === 1) {
      this.notification = "Background job probe-job completed: 7 times 8 = 56.";
      return "Background job probe-job queued; wait for its completion notification, not polling.";
    }
    throw new ValueError("unexpected tool or arguments in synthetic task");
  }

  metrics(): PyObj {
    return obj([]);
  }

  correct(caseName: string, text: string): boolean {
    const called = (n: string) => pyIn(n, this.calls);
    if (caseName === "lookup-edit") {
      const settings = (this.files.get(hashKey("settings.json")) as [PyValue, PyValue])[1];
      if (typeof settings !== "string") {
        throw new TypeError(`the JSON object must be str, bytes or bytearray, not ${typeName(settings)}`);
      }
      return pyEq(loadsBytes(Buffer.from(settings, "utf8")), obj([["timeout", int(20)], ["enabled", true]]))
        && called("Read") && called("Write") && text.includes("UPDATED");
    }
    if (caseName === "independent-reads") {
      // re.search(r"\b110\b", text), with Python's Unicode \w on both sides of the boundary.
      return ["a.txt", "b.txt", "c.txt"].every((p) => this.readPaths.has(hashKey(p)))
        && /(?<![\p{L}\p{N}_])110(?![\p{L}\p{N}_])/u.test(text);
    }
    if (caseName === "optional-discovery") return called("mcp__release__lookup") && text.includes("0.4.0");
    return this.calls.filter((c) => pyEq(c, "Agent")).length === 1 && text.includes("56");
  }
}

/** request_json: one HTTP/1.1 exchange with the loopback daemon, JSON in and out. */
export async function requestJson(port: number, method: string, path: string, body: PyValue | undefined = undefined,
  headers: [string, string][] | null = null, timeoutSeconds = 180): Promise<PyValue> {
  const payload = body !== undefined ? Buffer.from(dumps(body), "utf8") : null;
  const conn = await httpRequest("127.0.0.1", port, method, path, payload, headers ?? [], timeoutSeconds);
  try {
    const data = await conn.response.read(MAX_BODY + 1);
    if (data.length > MAX_BODY) throw new ValueError("probe response exceeded byte limit");
    if (conn.response.status !== 200) throw new ValueError(`probe HTTP ${conn.response.status}`);
    return loadsBytes(data);
  } finally {
    conn.close();
  }
}

export async function runCase(port: number, model: string, caseName: string, prompt: string,
  scenario: Scenario | null = null, instructionSuffix = ""): Promise<PyObj> {
  const workspace = scenario ? new scenario.Workspace() : new ProbeWorkspace();
  let system = scenario ? scenario.SYSTEM : (
    "Use tools to verify the requested facts. Keep the final answer concise. " +
    "If a script tool is available, it may batch related tool operations. " +
    "Only synthetic tools exist; do not invent results or poll background jobs."
  );
  if (instructionSuffix) system += "\n\n" + instructionSuffix;
  const messages: PyValue[] = [obj([["role", "user"], ["content", prompt]])];
  const headers: [string, string][] = [["Content-Type", "application/json"], ["x-claude-code-session-id", crypto.randomUUID()]];
  const token = process.env.SPLICE_PROBE_BEARER;
  if (token) headers.push(["Authorization", "Bearer " + token]);
  const start = performance.now() / 1000;
  let final = "";
  let turn = 0;
  let error: string | null = null;
  let failedTools = 0;
  let clientBytes = 0;
  let bridgeCallbacks = 0;
  let bridgeBatches = 0;
  let maxBridgeBatch = 0;
  const seenCallIds = new Set<string>();
  let passed: boolean;
  try {
    for (turn = 0; turn < 12; turn++) { // Local script resumptions do not each invoke the model.
      const payload = obj([
        ["model", model], ["stream", false], ["max_tokens", int(2048)],
        ["system", system],
        ["output_config", obj([["effort", "high"]])], ["tools", scenario ? scenario.TOOLS : PROBE_TOOLS],
        ["messages", messages],
      ]);
      clientBytes += Buffer.byteLength(dumps(payload), "utf8");
      const response = await probeSeams.requestJson(port, "POST", "/v1/messages", payload, headers);
      const content = get(response, "content", []);
      messages.push(obj([["role", "assistant"], ["content", content]]));
      const calls = iter(content).filter((b) => pyEq(get(b, "type"), "tool_use"));
      if (calls.length === 0) {
        const parts = iter(content).filter((b) => pyEq(get(b, "type"), "text")).map((b) => get(b, "text", ""));
        parts.forEach((p, i) => {
          if (typeof p !== "string") throw new TypeError(`sequence item ${i}: expected str instance, ${typeName(p)} found`);
        });
        final = parts.join("");
        if (!pyIn(get(response, "stop_reason"), ["end_turn", "stop_sequence"])) throw new ValueError("unexpected terminal reason");
        break;
      }
      let bridgeCount = 0;
      for (const t of calls) {
        const id = sub(t, "id");
        if (typeof id !== "string") throw new AttributeError(`'${typeName(id)}' object has no attribute 'startswith'`);
        bridgeCount += id.startsWith("toolu_splice_") ? 1 : 0;
      }
      bridgeCallbacks += bridgeCount;
      bridgeBatches += bridgeCount ? 1 : 0;
      maxBridgeBatch = Math.max(maxBridgeBatch, bridgeCount);
      const results: PyValue[] = [];
      for (const t of calls) {
        let output: PyValue;
        try {
          const key = hashKey(sub(t, "id"));
          if (seenCallIds.has(key)) throw new ValueError("duplicate callback identity");
          seenCallIds.add(key);
          output = workspace.execute({ name: sub(t, "name"), input: get(t, "input", obj([])) });
        } catch (e) {
          if (isKeyError(e) || isTypeError(e) || isValueError(e)) failedTools += 1;
          throw e;
        }
        results.push(obj([["type", "tool_result"], ["tool_use_id", sub(t, "id")], ["content", output]]));
      }
      const notification = (workspace as { notification?: string | null }).notification;
      if (notification) {
        results.push(obj([["type", "text"], ["text", notification]]));
        (workspace as unknown as { notification: string | null }).notification = null;
      }
      messages.push(obj([["role", "user"], ["content", results]]));
    }
    if (turn === 12) turn = 11; // range(12) leaves the loop variable at its last value
    passed = workspace.correct(caseName, final);
  } catch (exc) {
    if (!(isOSError(exc) || isValueError(exc) || isKeyError(exc) || isTypeError(exc) || isHTTPException(exc))) throw exc;
    // Only the exception class enters the receipt; never vendor output or fixture content.
    error = pyName(exc);
    passed = false;
  }
  const row = obj([
    ["case", caseName], ["passed", passed], ["error", error], ["client_requests", int(turn + 1)],
    ["tool_calls", int(workspace.calls.length)], ["repeated_tool_calls", int(workspace.repeated_calls)],
    ["failed_tool_calls", int(failedTools)], ["client_request_bytes", int(clientBytes)],
    ["bridge_callbacks", int(bridgeCallbacks)], ["bridge_callback_batches", int(bridgeBatches)],
    ["max_bridge_batch", int(maxBridgeBatch)],
    ["elapsed_ms", int(pyRoundInt((performance.now() / 1000 - start) * 1000))],
  ]);
  if (scenario) for (const [k, v] of workspace.metrics().__pyObj) setKey(row, k, v);
  return row;
}

/** The globals the test suite replaces (mock.patch targets in the original). */
export const probeSeams = {
  requestJson,
  runCase,
  httpsConnection: httpsConnection as (host: string, timeoutS: number) => UpstreamConnection,
};
