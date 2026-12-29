import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import type { CliRun, CliScenario, Json, ObjectValue } from "./types";
import { compareMcpBoundary, mcpGatewayFields, sourceMcpTranscript, type McpTranscript } from "./mcp-contract";
import { compareFreeformBoundary, freeformGatewayFields, sourceFreeformTranscript, type FreeformTranscript } from "./freeform-contract";
import { compareInterruption, sourceInterruption } from "./interruption-contract";
import { canonicalMcpSearchPackets } from "./mcp-search-contract";
import { canonicalSelectedMcpCall, mcpSearchCallbackPlan, selectedMcpTranscript } from "./mcp-search-call";
import { compareAvailabilityBoundary } from "./availability-contract";
import { execItem, waitItem } from "./call-items";

const callTypes = new Set(["function_call", "custom_tool_call", "function_call_output", "custom_tool_call_output"]);
const status = /^(Script (?:completed|failed|terminated|running with cell ID [^\n]+)\n)Wall time [0-9]+\.[0-9] seconds\nOutput:\n$/;

function measurement(output: Json): Json {
  if (typeof output === "string" && status.test(output)) return output.replace(status, "$1Wall time <measured> seconds\nOutput:\n");
  if (Array.isArray(output) && output.length && output[0] !== null && typeof output[0] === "object" && !Array.isArray(output[0])) {
    const first = output[0];
    if (first.type === "input_text" && typeof first.text === "string") return [{ ...first, text: measurement(first.text) }, ...output.slice(1)];
  }
  return output;
}

/** Only generated optional output-item IDs and exact first status-header measurements are volatile here. */
export function protocolSequence(input: ObjectValue[]): ObjectValue[] {
  return input.filter(item => callTypes.has(String(item.type))).map(item => Object.fromEntries(
    Object.entries(item).filter(([key]) => key !== "id" || !String(item.type).endsWith("_output")).map(([key, value]) => [key, key === "output" ? measurement(value) : value]),
  ));
}

// NativeSessionBinding.publicCellId: the host's own id behind the generation and random id of its session binding.
const binding = "(g1:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}:)(?=\\d+";
const cellHandle = new RegExp(`^()${binding}$)`), waitArgument = new RegExp(`^(\\{"cell_id":")${binding}")`);
const runningHeader = new RegExp(`^(Script running with cell ID )${binding}\\nWall time [0-9]+\\.[0-9] seconds\\nOutput:\\n$)`);
const missingCell = new RegExp(`^(Script error:\\nexec cell )${binding} not found$)`);

/** The host's id behind one of Splice's cell handles. */
export function hostCellId(handle: string): string { return handle.replace(cellHandle, "$1"); }

/** The model gets an opaque cell handle from Splice and the host's id from Codex. One run must keep one binding.
 * Only the texts that the gateway writes itself name a cell: a handle in a script, a notification or a result is the caller's. */
export function hostCellIds(input: ObjectValue[]): ObjectValue[] {
  const bindings = new Set<string>();
  const named = (text: Json | undefined, pattern: RegExp): Json => typeof text !== "string" ? text! : text.replace(pattern, (_all, before: string, session: string) => { bindings.add(session); return before; });
  const result = structuredClone(input);
  for (const item of result) {
    if (item.type === "function_call" && item.name === "wait") item.arguments = named(item.arguments, waitArgument);
    if (!String(item.type).endsWith("_call_output") || item.name === "exec") continue;
    if (!Array.isArray(item.output)) { item.output = named(item.output, runningHeader); continue; }
    for (const [index, part] of (item.output as ObjectValue[]).entries()) {
      if (part.type !== "input_text") continue;
      if (index === 0) part.text = named(part.text, runningHeader);
      else if (item.type === "function_call_output") part.text = named(part.text, missingCell);
    }
  }
  assert.ok(bindings.size <= 1, "Gateway cell handles name more than one session binding");
  return result;
}

/** How much of the final history each request already held. The history only grows, so a call or result that came late shows here
 * although the last request holds it. An interrupted cell's notification reaches the held request whenever its host sends it. */
function historyGrowth(requests: ObjectValue[][], interrupted: boolean): number[] {
  const settled = (items: ObjectValue[]) => interrupted ? items.filter(item => item.type !== "custom_tool_call_output" || item.name !== "exec") : items;
  const final = settled(requests.at(-1)!);
  return requests.map(settled).map(request => {
    assert.deepStrictEqual(request, final.slice(0, request.length), "A model request rewrote or reordered its call history");
    return request.length;
  });
}

export function compareControlPackets(source: CliRun, candidate: ObjectValue, candidateDirectory?: string): void {
  const hash = (value: string) => createHash("sha256").update(value).digest("hex");
  assert.equal(source.inputSha256, hash(JSON.stringify(source.scenario)), "Reference scenario identity differs");
  assert.equal(candidate.nonce, source.nonce, "Gateway result belongs to a different run");
  assert.equal(candidate.inputSha256, hash(sourceGatewayInputBytes(source)), "Gateway did not consume the bound scenario bytes");
  if (!Array.isArray(candidate.posted) || !candidate.posted.length) throw Error("Candidate gateway supplied no actual model requests");
  if (!source.observations.length) throw Error("Actual reference supplied no actual model requests");
  const posted = candidate.posted.map(input => {
    if (!Array.isArray(input) || input.some(item => item === null || typeof item !== "object" || Array.isArray(item))) throw Error("Invalid candidate model input");
    return protocolSequence(hostCellIds(input as ObjectValue[]));
  });
  const observed = source.observations.map(observation => protocolSequence(observation.input));
  const reference = observed.at(-1)!, actual = posted.at(-1)!;
  const mcp = source.scenario.mcp ? sourceMcpTranscript(source) : undefined;
  let packets = [reference, actual];
  if (mcp && source.scenario.rankedSearch) {
    packets = canonicalSelectedMcpCall(source, mcp, reference, actual);
    packets = canonicalMcpSearchPackets(source, packets[0]!, packets[1]!);
  }
  assert.deepStrictEqual(packets[1], packets[0], "Actual source and gateway calls/results/history order differ");
  const interrupted = Boolean(source.scenario.interruption);
  assert.deepStrictEqual(historyGrowth(posted, interrupted), historyGrowth(observed, interrupted), "A call or result reached the gateway's model requests in another round than the source's");
  if (mcp) compareMcpBoundary(source.scenario.rankedSearch ? selectedMcpTranscript(source, mcp, actual) : mcp, candidate);
  if (source.scenario.applyPatch) {
    assert.ok(candidateDirectory, "Freeform comparison requires the actual candidate directory");
    compareFreeformBoundary(sourceFreeformTranscript(source), candidate, candidateDirectory);
  }
  if (source.scenario.interruption) compareInterruption(source, candidate);
  if (source.scenario.availability) compareAvailabilityBoundary(source, candidate);
}

export function candidateOutcomesMatch(source: CliRun, candidate: ObjectValue): boolean {
  if (source.scenario.interruption) return JSON.stringify(candidate.outcomes) === JSON.stringify(["Cancelled", "Success"]);
  return Array.isArray(candidate.outcomes) && candidate.outcomes.length > 0 && candidate.outcomes.every(value => value === "Success");
}

/** The real gateway fixture accepts exactly the same resolved outer scripts and wait operations. */
export function gatewayInput(scenario: CliScenario, mcp?: McpTranscript, freeform?: FreeformTranscript, interruption?: ObjectValue): ObjectValue {
  if (scenario.mcp && !mcp) throw Error("MCP result envelopes require the actual reference peer transcript");
  if (!scenario.mcp && mcp) throw Error("A generic scenario cannot claim MCP origin");
  if (scenario.applyPatch && !freeform) throw Error("Freeform effects require the actual reference transcript and tool build");
  if (!scenario.applyPatch && freeform) throw Error("A generic scenario cannot claim builtin freeform effects");
  if (scenario.interruption && !interruption) throw Error("User interruption requires the actual PTY and native aborted-turn evidence");
  if (!scenario.interruption && interruption) throw Error("A generic scenario cannot claim user interruption");
  const actions = scenario.actions.map((action, index): ObjectValue => {
    const id = `probe-${scenario.id}-${index}`;
    if (action.kind === "wait") return waitItem(id, {
      cell_id: action.cellId ?? "last_yielded_cell", yield_time_ms: action.yieldTimeMs ?? 1000, ...(action.terminate ? { terminate: true } : {}),
    }, action.members?.id, action.members);
    const calls = [action.source, ...(action.followingSources ?? [])].map((input, extra) =>
      execItem(id + (extra ? `-${extra}` : ""), input, action.members?.id, action.members));
    return calls.length > 1 ? { calls } : calls[0]!;
  });
  return {
    schema: 1,
    tools: [{ name: "Ping", description: "Unused control-case catalog entry", input_schema: { type: "object", properties: {} } }],
    declarations: [{ type: "function", name: "Ping", description: "Unused control-case catalog entry", parameters: { type: "object", properties: {} } }],
    actions, callbacks: [],
    ...(mcp ? mcpGatewayFields(mcp) : {}),
    ...(freeform ? freeformGatewayFields(freeform) : {}),
    ...(interruption ? { interruption } : {}),
    ...(scenario.rankedSearch ? { rankedSearch: true } : {}),
    ...(scenario.availability ? { availability: scenario.availability } : {}),
  };
}

export function gatewayInputBytes(scenario: CliScenario, mcp?: McpTranscript, freeform?: FreeformTranscript, interruption?: ObjectValue): string { return JSON.stringify(gatewayInput(scenario, mcp, freeform, interruption)) + "\n"; }

/** MCP candidate inputs are derived from measured source exchanges, never invented from a case label. */
export function sourceGatewayInputBytes(source: CliRun): string {
  const mcp = source.scenario.mcp ? sourceMcpTranscript(source) : undefined;
  const input = gatewayInput(source.scenario, mcp, source.scenario.applyPatch ? sourceFreeformTranscript(source) : undefined,
    source.scenario.interruption ? sourceInterruption(source) : undefined);
  if (mcp && source.scenario.rankedSearch) input.callbacks = mcpSearchCallbackPlan(source, mcp);
  return JSON.stringify(input) + "\n";
}
