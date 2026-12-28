// Controlled external ACP peer for H4a.gemini. Splice itself budgets, sends and resumes every prompt.
import assert from "node:assert/strict";
import { appendFileSync, readFileSync, writeSync } from "node:fs";
import { createInterface } from "node:readline";

assert(process.argv.includes("acp"), "expected acp subcommand");
const out = process.env.OUT ?? "/tmp/.cell-out";
const model = "gemini-4-neon";
const pid = process.pid;
const parent = process.ppid;
let nativeId = "";
let resumed = false;

function mark(event: string, fields: Record<string, unknown> = {}): void {
  appendFileSync(
    `${out}/gemini-events.jsonl`,
    JSON.stringify({ ms: Number(process.hrtime.bigint() / 1_000_000n), event, ...fields }) + "\n",
  );
}

function send(fields: Record<string, unknown>): void {
  writeSync(1, JSON.stringify({ jsonrpc: "2.0", ...fields }) + "\n");
}

function update(payload: Record<string, unknown>): void {
  send({ method: "session/update", params: { sessionId: nativeId, update: payload } });
}

function chunk(text: string): void {
  update({ sessionUpdate: "agent_message_chunk", content: { type: "text", text } });
  mark("acp:chunk", { pid, text });
}

interface PromptParams {
  sessionId?: string;
  prompt?: Array<{ text?: string }>;
}

async function handlePrompt(id: number, params: PromptParams): Promise<void> {
  assert.equal(params.sessionId, nativeId);
  const plan = JSON.parse(readFileSync(`${out}/gemini-plan.json`, "utf8")) as {
    opening: string;
    next: string;
    gate: string;
  };
  const text = (params.prompt ?? []).map((part) => part.text ?? "").join("");
  const opening = text.split(plan.opening).length - 1;
  const next = text.split(plan.next).length - 1;
  mark("acp:prompt", { pid, parent, native: nativeId, resumed, opening, next, history: text.includes("αβ") });
  if (next > 0) {
    chunk(`continued:${nativeId}`);
  } else {
    chunk("α");
    const barrier = await fetch(plan.gate);
    assert.equal(await barrier.text(), "go");
    chunk("β");
  }
  send({ id, result: { stopReason: "end_turn" } });
}

interface RpcLine {
  id?: number;
  method?: string;
  params?: Record<string, unknown>;
}

const input = createInterface({ input: process.stdin });
input.on("close", () => process.exit(0));
for await (const line of input) {
  const rpc = JSON.parse(line) as RpcLine;
  if (rpc.method === "initialize" && rpc.id !== undefined) {
    send({
      id: rpc.id,
      result: { protocolVersion: 1, agentCapabilities: { _meta: { antigravity: { systemPrompt: { append: true } } } } },
    });
  } else if ((rpc.method === "session/new" || rpc.method === "session/resume") && rpc.id !== undefined) {
    resumed = rpc.method === "session/resume";
    const requested = typeof rpc.params?.sessionId === "string" ? rpc.params.sessionId : "";
    nativeId = resumed ? requested : crypto.randomUUID();
    mark(`acp:${rpc.method}`, { pid, parent, native: nativeId });
    send({
      id: rpc.id,
      result: {
        sessionId: nativeId,
        configOptions: [{ id: "model", currentValue: model, options: [{ value: model, name: "Gemini 4 Neon" }] }],
      },
    });
    update({ sessionUpdate: "usage_update", used: 0, size: 1_048_576 });
  } else if (rpc.method === "session/prompt" && rpc.id !== undefined) {
    await handlePrompt(rpc.id, (rpc.params ?? {}) as PromptParams);
  } else if (rpc.method === "session/cancel") {
    mark("acp:cancel", { pid });
  } else if (rpc.id !== undefined && rpc.method) {
    send({ id: rpc.id, result: {} });
  }
}
