import assert from "node:assert/strict";
import { readFileSync, statSync } from "node:fs";
import { resolve } from "node:path";
import { nativeInterruption } from "./native-events";
import { yieldedCell } from "./scripted-upstream";
import type { CliRun, CliScenario, ObjectValue } from "./types";

export const interruptionScenario: CliScenario = { schema: 1, id: "user-interrupt", interruption: {
  notification: "CODEMODE_INTERRUPT_READY", resumePrompt: "Continue the fixed local CodeMode qualification after interrupting the active cell.", actionIndex: 1,
}, actions: [
  { kind: "exec", source: 'store("stable-store","completed-before-interruption"); text("baseline-stored");' },
  { kind: "exec", source: '// @exec: {"yield_time_ms":1}\nstore("interrupted-store","uncommitted-before-interruption"); notify("CODEMODE_INTERRUPT_READY"); await new Promise(resolve=>setTimeout(resolve,30000)); text("MUST_NOT_RUN_AFTER_INTERRUPT");' },
  { kind: "exec", source: 'text({tag:"after-interruption",stable:load("stable-store"),value:load("interrupted-store")});' },
] };

function bounded(path: string): string {
  assert.ok(statSync(path).size <= 16 * 1024 * 1024, "Interruption evidence exceeds its capture bound");
  return readFileSync(path, "utf8");
}

function submittedPrompt(input: unknown): boolean {
  const prompt = interruptionScenario.interruption!.resumePrompt;
  return Array.isArray(input) && input.some(item => item?.role === "user" && (item.content === prompt ||
    Array.isArray(item.content) && item.content.some((part: any) => part?.text === prompt)));
}

/** A reference user stop is an actual PTY key, native abort and new user turn, not a wait(terminate). */
export function sourceInterruption(source: CliRun): ObjectValue {
  assert.deepEqual(source.scenario, interruptionScenario);
  assert.equal(source.taskRequests, 5); assert.equal(source.observations.length, 5);
  const callId = `probe-${source.scenarioId}-1`, home = resolve(source.directory, "client-state");
  const native = nativeInterruption(home, callId, interruptionScenario.interruption!.notification);
  assert.ok(native?.notified && native.aborted, "The real reference conversation did not notify then abort");
  assert.equal(native.sessionId, source.completion.sessionId); assert.equal(native.sourceFile, source.completion.sourceFile);
  const hold = JSON.parse(bounded(resolve(source.directory, "interruption-hold.json")));
  assert.equal(hold.schema, 1); assert.equal(hold.request, 3);
  assert.equal(hold.cellId, yieldedCell(source.observations[2]!.input, callId));
  assert.ok(Number.isSafeInteger(hold.startedAt) && Number.isSafeInteger(hold.abortedAt) && hold.abortedAt >= hold.startedAt);
  const events = bounded(resolve(source.directory, "terminal/terminal-events.jsonl")).trimEnd().split("\n").map(line => JSON.parse(line));
  const interrupt = events.filter(event => event.kind === "interrupt_after_native_notification");
  const resume = events.filter(event => event.kind === "resume_after_native_abort");
  const submit = events.filter(event => event.kind === "submit_resume_after_native_abort");
  assert.equal(interrupt.length, 1); assert.equal(resume.length, 1); assert.equal(submit.length, 1);
  assert.equal(Buffer.from(interrupt[0]!.raw_base64, "base64").toString(), "\x03");
  assert.equal(Buffer.from(resume[0]!.raw_base64, "base64").toString(), interruptionScenario.interruption!.resumePrompt);
  assert.equal(Buffer.from(submit[0]!.raw_base64, "base64").toString(), "\r");
  assert.ok(hold.startedAt <= interrupt[0]!.at_ms && interrupt[0]!.at_ms <= hold.abortedAt && hold.abortedAt <= resume[0]!.at_ms && resume[0]!.at_ms < submit[0]!.at_ms);
  assert.ok(submittedPrompt(source.observations[3]!.input), "The real client did not submit the resumed user message");
  const final = source.observations[4]!.input, result = final.filter(item => item.type === "custom_tool_call_output" && item.call_id === `probe-${source.scenarioId}-2`);
  assert.equal(result.length, 1); assert.ok(Array.isArray(result[0]!.output));
  const output = result[0]!.output as ObjectValue[];
  assert.equal(output.length, 2); assert.equal(output[1]!.text, '{"tag":"after-interruption","stable":"completed-before-interruption"}', "Actual native user interruption must discard interrupted writes while retaining completed-cell storage");
  assert.ok(!final.some(item => item.type === "custom_tool_call_output" && JSON.stringify(item.output).includes("MUST_NOT_RUN_AFTER_INTERRUPT")), "Interrupted code continued executing");
  return { notification: interruptionScenario.interruption!.notification, resumePrompt: interruptionScenario.interruption!.resumePrompt, actionIndex: 1, callId };
}

export function compareInterruption(source: CliRun, candidate: ObjectValue): void {
  const expected = sourceInterruption(source);
  assert.deepEqual(candidate.interruption, { ...expected, cancelled: true, resumed: true });
  assert.deepEqual(candidate.outcomes, ["Cancelled", "Success"]);
  assert.deepEqual(candidate.nativeNotifications, [expected.notification], "The actual native notification must reach the active client while its yielded model continuation is held");
  assert.ok(Array.isArray(candidate.posted) && candidate.posted.length === 5, "Candidate must cancel its actual post-yield request then continue the same conversation");
  assert.ok(submittedPrompt(candidate.posted[3]), "Candidate did not submit the resumed user message in the request after its interruption");
  const held = candidate.posted[2];
  assert.ok(Array.isArray(held) && held.every(item => item !== null && typeof item === "object" && !Array.isArray(item)), "Candidate interruption needs its own actual held model input");
  const cellId = yieldedCell(held as ObjectValue[], String(expected.callId));
  const session = `session-${source.nonce}`, conversation = `parity-${source.nonce}`, head = "native-interrupt-probe";
  assert.deepEqual(candidate.interruptControl, {
    boundary: "authenticated-production-control-http", method: "POST",
    path: `/api/heads/${head}/sessions/${encodeURIComponent(session)}/interrupt`,
    request: { conversation_key: conversation }, anonymousStatus: 401, sessionKeyStatus: 401, status: 200,
    response: { head, session, conversation_key: conversation, cells: [{ cell_id: cellId, terminated: true, failure: null }] },
  }, "Interruption requires the authenticated production HTTP route to terminate exactly the bound owned native cell");
}
