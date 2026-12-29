import assert from "node:assert/strict";
import type { TraceEvent } from "./native-reference";

/** A killed production child must produce its typed operation failure, rather than a hung adapter. Since the move to Codex's
 *  gRPC host the failure is Codex's own sentence, given to the model as the answer to its wait (rust-v0.179.0,
 *  code-mode/src/grpc_session/deadline.rs request). */
export function assertCandidateWorkerLoss(transcript: TraceEvent[]): void {
  const killed = transcript.findIndex(event => event.direction === "harness" && event.frame.type === "harness/native-host-kill");
  assert.ok(killed >= 0, "candidate worker-loss proof has no actual owned-child kill");
  const waited = transcript.findIndex((event, index) => index > killed && event.direction === "sent" &&
    event.frame.type === "operation/request" && event.frame.request?.method === "session/wait");
  assert.ok(waited >= 0, "candidate worker loss was not observed through wait");
  const reply = transcript.slice(waited + 1).find(event => event.direction === "received" &&
    event.frame.type === "operation/response" && event.frame.id === transcript[waited]!.frame.id)?.frame;
  assert.ok(reply, "candidate adapter did not serialize its worker-loss operation response");
  assert.equal(reply.result?.status, "error", "worker loss became successful model output");
  assert.equal(reply.result?.errorType, "splice.upstream.failure.CodeModeToolException",
    "worker loss lost its distinct exception type");
  assert.equal(reply.result?.message, "gRPC code-mode session closed");
}
