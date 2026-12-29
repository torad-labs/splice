import { afterEach, expect, test } from "bun:test";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { resolve } from "node:path";
import { sha256 } from "../qualification";
import { assertReviewProviderRun, prepareReviewWorkspace, reviewAttestation, reviewExecutionMarker, reviewFinalText, reviewProviderScenario } from "./review-contract";
import { nativeReviewCompletion } from "./review-native-events";
import { startScriptedUpstream } from "./scripted-upstream";
import type { CliRun, Json } from "./types";

const temporary: string[] = [];
afterEach(async () => { await Promise.all(temporary.splice(0).map(path => rm(path, { recursive: true, force: true }))); });
async function directory() {
  const path = await mkdtemp(resolve(tmpdir(), "splice-review-contract-"));
  temporary.push(path);
  return path;
}

test("the inherited-provider plan is stable while its declared review output belongs to one fresh run", () => {
  expect(reviewProviderScenario()).toEqual(reviewProviderScenario());
  expect(reviewProviderScenario()).toEqual({ schema: 1, id: "review-inherited-provider", review: { kind: "uncommitted" },
    actions: [{ kind: "exec", source: 'text("REVIEW_INHERITED_CODEMODE_PROVIDER");' }] });
  const first = reviewFinalText("a".repeat(32)), second = reviewFinalText("b".repeat(32));
  expect(first).not.toBe(second);
  expect(JSON.parse(first)).toEqual({ findings: [], overall_correctness: "patch is correct",
    overall_explanation: `REVIEW_CURRENT_${"a".repeat(32)}`, overall_confidence_score: 1 });
  expect(() => reviewFinalText("stale")).toThrow();
});

test("review task and final responses remain blocked until their respective actual attestations", async () => {
  const gates = reviewAttestation();
  let task = false, final = false;
  const taskWait = gates.beforeTask().then(() => { task = true; });
  const finalWait = gates.beforeFinal().then(() => { final = true; });
  await Promise.resolve();
  expect([task, final]).toEqual([false, false]);
  expect(() => gates.hostAttested()).toThrow();
  gates.cliAttested();
  await taskWait;
  expect([task, final]).toEqual([true, false]);
  gates.hostAttested();
  await finalWait;
  expect([task, final]).toEqual([true, true]);
  expect(gates.snapshot().cancelled).toBe(false);
});

test("cancelling attestation wakes blocked fixture requests as failures", async () => {
  const gates = reviewAttestation();
  const waits = Promise.allSettled([gates.beforeTask(), gates.beforeFinal()]);
  gates.cancel();
  for (const result of await waits) {
    expect(result.status).toBe("rejected");
    if (result.status === "rejected") expect(String(result.reason)).toContain("cancelled");
  }
  expect(() => gates.cliAttested()).toThrow("cancelled");
});

test("the local producer emits the declared ReviewOutput without rewriting returned packets", async () => {
  const path = await directory(), scenario = reviewProviderScenario();
  expect(() => startScriptedUpstream(scenario, path, "a".repeat(32))).toThrow("attestation gates");
  const gates = reviewAttestation();
  const source = startScriptedUpstream(scenario, path, "a".repeat(32), gates);
  try {
    gates.cliAttested(); gates.hostAttested();
    for (let index = 0; index < 2; index++) {
      const response = await fetch(`http://127.0.0.1:${source.server.port}/v1/responses`, {
        method: "POST", body: JSON.stringify({ input: [] }), headers: { "content-type": "application/json" },
      });
      expect(response.status).toBe(200);
      await response.text();
    }
    expect(source.counts()).toEqual({ taskRequests: 2, auxiliaryRequests: 0, failure: undefined });
    await source.flush();
    const frames = JSON.parse(await readFile(resolve(path, "frames.json"), "utf8"));
    const completed = frames.filter((frame: any) => frame.type === "response.completed");
    expect(completed[1].response.output[0].content[0].text).toBe(reviewFinalText("a".repeat(32)));
    expect(gates.snapshot().taskReleasedAt.length).toBe(2);
    expect(gates.snapshot().finalReleasedAt.length).toBe(1);
  } finally { gates.cancel(); source.server.stop(true); await source.flush(); }
});

test("the actual private Git workspace retains an exact baseline and uncommitted fixture change", async () => {
  const path = await directory();
  await mkdir(resolve(path, "workspace"), { mode: 0o700 });
  await mkdir(resolve(path, "client-state"), { mode: 0o700 });
  await prepareReviewWorkspace(path);
  const receipt = JSON.parse(await readFile(resolve(path, "review-workspace.json"), "utf8"));
  expect(receipt.head).toMatch(/^[a-f0-9]{40}$/);
  const git = ["git", "-C", resolve(path, "workspace")];
  expect(receipt.commands.map((command: any) => [command.argv, command.exitCode])).toEqual([
    [[...git, "init", "--quiet"], 0], [[...git, "add", "--", "fixture.txt"], 0],
    [[...git, "-c", "user.name=splice-fixture", "-c", "user.email=fixture@example.com", "commit", "--quiet", "-m", "test: establish private review fixture"], 0],
    [[...git, "rev-parse", "HEAD"], 0],
  ]);
  expect(receipt.beforeSha256).toBe(sha256("first\n"));
  expect(receipt.afterSha256).toBe(sha256("second\n"));
  expect(await readFile(resolve(path, "workspace/fixture.txt"), "utf8")).toBe("second\n");

  // A complete review run beside that workspace: only the inherited provider's own result decides it.
  const nonce = "a".repeat(32), id = (last: number) => `00000000-0000-7000-8000-00000000000${last}`, cwd = resolve(path, "workspace");
  const conversation = (session: number, turn: number, meta: object, message: string | null) => [
    { type: "session_meta", payload: { id: id(session), cwd, cli_version: "0.179.0", ...meta } },
    { type: "event_msg", payload: { type: "task_started", turn_id: id(turn) } },
    { type: "event_msg", payload: { type: "task_complete", root_turn_id: id(3), turn_id: id(turn), last_agent_message: message } },
  ].map(row => JSON.stringify(row)).join("\n") + "\n";
  await mkdir(resolve(path, "client-state/sessions"));
  await writeFile(resolve(path, "client-state/sessions/parent.jsonl"), conversation(1, 3, { source: "exec", thread_source: "user" }, null));
  await writeFile(resolve(path, "client-state/sessions/child.jsonl"), conversation(2, 4,
    { source: { subagent: "review" }, thread_source: "subagent", parent_thread_id: id(1) }, reviewFinalText(nonce)));
  await writeFile(resolve(path, "review-attestation.json"), JSON.stringify({ schema: 1, cancelled: false, cliAttestedAt: 1, hostAttestedAt: 2, taskReleasedAt: [1, 2], finalReleasedAt: [3] }));
  const host = { path: "host", sha256: "c".repeat(64) };
  const run = (output: Json) => ({ scenario: reviewProviderScenario(), nonce, directory: path, taskRequests: 2, reference: { host }, hostProcesses: [{ pid: 1, sha256: host.sha256 }],
    completion: nativeReviewCompletion(resolve(path, "client-state"), cwd, reviewFinalText(nonce)),
    observations: [{ request: 1, input: [] }, { request: 2, input: [{ type: "custom_tool_call_output", call_id: "probe-review-inherited-provider-0", output }] }] }) as unknown as CliRun;
  const result = (status: string, text: string) => [{ type: "input_text", text: `Script ${status}\nWall time 0.0 seconds\nOutput:\n` }, { type: "input_text", text }];
  await expect(assertReviewProviderRun(run(result("completed", reviewExecutionMarker)))).resolves.toBeUndefined();
  const script = `text(${JSON.stringify(reviewExecutionMarker)});`;
  await expect(assertReviewProviderRun(run(result("failed", script)))).rejects.toThrow("did not complete");
  await expect(assertReviewProviderRun(run(result("completed", script)))).rejects.toThrow("did not execute");
  await expect(assertReviewProviderRun(run(script))).rejects.toThrow("did not execute");
});
