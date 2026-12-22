import { expect, test } from "bun:test";
import { assertClearedResults, assertUnacceptedClear } from "./gateway-cases";

const nonce = "0123456789abcdef0123456789abcdef";
function observation(): any {
  const record = { id: "retained-durable-record", outerCallId: `outer-${nonce}`, source: "text(await tools.Read({}));",
    updatedAt: 1000, revision: 16,
    results: { owned: { output: "accepted" } }, pending: [], issued: [{ calls: [{ clientId: "owned" }] }],
    nativeSegments: [{ items: [{ type: "reasoning", id: `rs-${nonce}` }] }] };
  const packet = [
    { type: "function_call", call_id: `toolu_splice_unaccepted-clear-${nonce}`, name: "Read", arguments: "{}" },
    { type: "function_call_output", call_id: `toolu_splice_unaccepted-clear-${nonce}`, output: "[Old tool result content cleared]" },
  ];
  return structuredClone({ clientInput: packet, postedInput: packet, beforeRecords: [record], afterRecords: [record],
    callbackId: `toolu_splice_unaccepted-clear-${nonce}`, oldRecordId: record.id, oldOuterCallId: record.outerCallId });
}
test("accepts an actual unknown clear pair preserved upstream with the durable branch retained", () => {
  expect(() => assertUnacceptedClear(observation(), nonce)).not.toThrow();
});
test("rejects missing observations and a clear pair replaced by the old canonical source", () => {
  expect(() => assertUnacceptedClear(undefined, nonce)).toThrow();
  const old = observation(); old.postedInput = [{ type: "custom_tool_call", call_id: old.oldOuterCallId, input: "old source" }];
  expect(() => assertUnacceptedClear(old, nonce)).toThrow();
  const appended = observation(); appended.postedInput.push({ type: "custom_tool_call_output", call_id: appended.oldOuterCallId, output: "old result" });
  expect(() => assertUnacceptedClear(appended, nonce)).toThrow();
});
test("rejects changed callback identity, fabricated clear text or missing raw marker", () => {
  for (const edit of [
    (value: any) => value.callbackId = "different-callback",
    (value: any) => value.clientInput[1].output = "cleared",
    (value: any) => value.postedInput.splice(1, 1),
  ]) {
    const value = observation(); edit(value);
    expect(() => assertUnacceptedClear(value, nonce)).toThrow();
  }
});
test("rejects destroying retained authority or claiming an owned callback was unaccepted", () => {
  const removed = observation(); removed.afterRecords = [];
  expect(() => assertUnacceptedClear(removed, nonce)).toThrow();
  const mutated = observation(); mutated.afterRecords = structuredClone(mutated.beforeRecords); mutated.afterRecords[0].source = "changed";
  expect(() => assertUnacceptedClear(mutated, nonce)).toThrow();
  const owned = observation(); owned.beforeRecords[0].results[owned.callbackId] = { output: "accepted" };
  expect(() => assertUnacceptedClear(owned, nonce)).toThrow();
  const clock = observation(); clock.afterRecords = structuredClone(clock.beforeRecords); clock.afterRecords[0].updatedAt = 999;
  expect(() => assertUnacceptedClear(clock, nonce)).toThrow();
  const saved = (edit: (record: any) => void) => { const value = observation(); value.afterRecords = structuredClone(value.beforeRecords); edit(value.afterRecords[0]); return () => assertUnacceptedClear(value, nonce); };
  expect(saved(record => { record.updatedAt = 1007; record.revision = 18; })).not.toThrow();
  for (const revision of [15, 16.5, "17", undefined]) expect(saved(record => { record.revision = revision; })).toThrow();
  expect(saved(record => { record.revision = 18; record.source = "changed"; })).toThrow();
});

function acceptedClear(): any {
  const unknown = observation();
  const record = unknown.beforeRecords[0];
  const prefix = ["start", "branch"].map(name => ({ role: "user", content: `${name}-${nonce}` }));
  const output = `accepted-client-result-${nonce}`;
  record.phase = "COMPLETED";
  record.issued[0].calls[0].runtimeId = "read";
  record.results.owned = { output, isError: false };
  unknown.clientInput = [...prefix, ...unknown.clientInput, { role: "user", content: `continue-unaccepted-${nonce}` }];
  unknown.postedInput = structuredClone(unknown.clientInput);
  return {
    callbackId: "owned", unacceptedClear: unknown, records: [structuredClone(record)],
    accepted: [{ id: "read", output, isError: false }],
    canonical: [...prefix,
      { type: "reasoning", encrypted_content: `opaque-${nonce}` },
      { type: "custom_tool_call", call_id: record.outerCallId, input: record.source },
      { type: "custom_tool_call_output", call_id: record.outerCallId, output: `accepted-native-output-${nonce}` },
    ],
    postedInput: [...prefix,
      { type: "function_call", call_id: "owned", name: "Read", arguments: "{}" },
      { type: "function_call_output", call_id: "owned", output: "[Old tool result content cleared]" },
      { role: "user", content: `continue-${nonce}` },
    ],
  };
}

test("a verified clear posts the client's changed result while retaining the original native branch", () => {
  expect(() => assertClearedResults(acceptedClear(), nonce)).not.toThrow();
});

test("rejects stale canonical replay, leaks, altered callback packets, missing continuation or lost authority", () => {
  for (const edit of [
    (value: any) => value.postedInput = [...value.canonical, value.postedInput.at(-1)],
    (value: any) => value.postedInput.splice(2, 0, value.canonical[2]),
    (value: any) => value.postedInput[2].call_id = "unowned",
    (value: any) => value.postedInput[2].arguments = '{"changed":true}',
    (value: any) => value.postedInput[3].output = value.accepted[0].output,
    (value: any) => value.postedInput.pop(),
    (value: any) => value.canonical.pop(),
    (value: any) => value.records[0].source = "changed",
    (value: any) => value.unacceptedClear.afterRecords = [],
  ]) {
    const value = acceptedClear(); edit(value);
    expect(() => assertClearedResults(value, nonce)).toThrow();
  }
});
