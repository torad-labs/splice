// What the capture proof accepts from the core reader's process and from a front that is killed under a call. The front
// here is a small HTTP one in front of the real counter.ts, and writes the ledger and the carriers the native one does.
import { afterEach, expect, test } from "bun:test";
import { type ChildProcess, spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { CaptureProbe, type ReaderMode } from "./capture";

type Row = Record<string, unknown>;

/** Stands in for `java ReceiptReader.java`: its last byte reaches stdout after the process has exited. */
const LATE_READER = `#!/bin/bash
if [[ "$7" == '{"wrong":true}' ]]; then answer='{"status":"refused"}'
else answer=$(grep -hF "$6" "$5"/mcp-tool-results/*.json); fi
printf %s "\${answer%?}"
{ sleep 0.3; printf '}'; } &
`;

let home: string;
let counter: ChildProcess;
let front: ReturnType<typeof Bun.serve>;
let capture: CaptureProbe;
/** Drops every connection and serves the same port again, as a killed front's replacement does. */
let restart: () => Promise<void>;
afterEach(async () => {
  capture.stop();
  await front.stop(true);
  await new Promise((done) => { counter.once("exit", done); counter.kill(); });
  rmSync(home, { recursive: true, force: true });
});

/** With [stalls], a delayed call's answer is captured but its HTTP request is left open without one. */
async function start(readerMode: ReaderMode, stalls = false): Promise<void> {
  home = mkdtempSync(join(tmpdir(), "hub-capture-"));
  const state = join(home, "state"), peerLog = join(home, "peer.jsonl"), java = join(home, "java");
  for (const folder of [join(state, "mcp-hub"), join(state, "mcp-tool-results")]) mkdirSync(folder, { recursive: true });
  writeFileSync(java, LATE_READER, { mode: 0o700 });
  counter = spawn(process.execPath, [join(import.meta.dir, "counter.ts")], {
    stdio: ["pipe", "pipe", "inherit"], env: { SPLICE_HUB_CAPTURE_LOG: peerLog },
  });
  const waiting = new Map<unknown, (answer: Row) => void>();
  createInterface({ input: counter.stdout! }).on("line", (line) => {
    const answer = JSON.parse(line) as Row;
    waiting.get(answer.id)?.(answer);
  });
  const calls: Row = {};
  const serve = (port: number) => Bun.serve({
    hostname: "127.0.0.1",
    port,
    idleTimeout: 60,
    async fetch(request) {
      const message = await request.json() as { id?: string; method: string; params?: { name: string; arguments: Row; _meta: Row } };
      if (message.id === undefined) return new Response(null, { status: 202 });
      const { id, params } = message;
      const called = message.method === "tools/call" && params
        ? { callbackId: String(params._meta["claudecode/toolUseId"]), server: "counter", tool: params.name, arguments: params.arguments } : undefined;
      if (called) {
        calls[id] = { tool_result: called };
        writeFileSync(join(state, "mcp-hub", "front.json"), JSON.stringify({ relay: { calls } }));
      }
      const answer = await new Promise<Row>((done) => {
        waiting.set(id, done);
        counter.stdin!.write(`${JSON.stringify(message)}\n`);
      });
      if (called) {
        const outcome = answer.result === undefined ? { type: "RpcError", error: answer.error } : { type: "RawResult", value: answer.result };
        const carrier = join(state, "mcp-tool-results", `${createHash("sha256").update(called.callbackId).digest("hex")}.json`);
        writeFileSync(carrier, JSON.stringify({ schema: 1, ...called, capturedAtMs: Date.now(), outcome }), { mode: 0o600 });
        if (stalls && called.arguments.delayMs !== undefined) await new Promise(() => {});
      }
      return Response.json(answer);
    },
  });
  front = serve(0);
  restart = async () => {
    const { port } = front;
    await front.stop(true);
    front = serve(port!);
  };
  capture = new CaptureProbe(new URL("/mcp/counter", front.url), async () => "stand-in", {}, {
    state, peerLog, java, jar: "splice.jar", readerSource: "ReceiptReader.java", readerMode, receiptDir: home,
  });
  await capture.initialize();
}

test("the core reader's receipt is read to the end of its output", async () => {
  await start("jvm-core");
  await capture.prove("late output");
  expect(capture.proofs.map((proof) => proof.coreReader)).toEqual(["PASS", "PASS"]);
});

test("recovery is proven when the front's death broke the call's connection", async () => {
  await start("native-json");
  const delayed = await capture.beforeRecovery();
  await restart();
  await capture.afterRecovery(delayed);
  expect(capture.proofs[0]).toMatchObject({ callbackId: delayed.identity.callbackId, nativeCarrier: "PASS" });
}, 30_000);

test("recovery is not proven by a connection that only stalled to its deadline", async () => {
  await start("native-json", true);
  const delayed = await capture.beforeRecovery();
  await expect(capture.afterRecovery(delayed)).rejects.toThrow("The old HTTP connection was not lost to the abrupt front kill");
}, 30_000);
