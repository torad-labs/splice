// count-adds: `count_tokens` counts what splice adds to a request before it sends it (docs/specs/harness.md, decision
// 15). A turn goes upstream carrying more than its client sent: the tool of a capability offered after the client's
// own, and the calls splice answered earlier in the session put back where the model made them. An estimate of the
// client's bytes alone reads short by all of that. Two heads share one provider here; only astra has a capability, so
// the same request counted on both differs by exactly what astra adds to it.

import { afterAll, afterEach, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort } from "../server/lib/harness.ts";
import { type Launched, launch, presentedKey } from "../speed/lib/session.ts";
import { ADVISOR, AgentProvider, agentCapability, answer, asking, assemble, text, toolId } from "./lib/agent.ts";
import { type Block, IDLE, INTERACTIVE, KEYS, type Message, Worker, first, head, opening, second } from "./lib/capability.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(120_000);

/** The estimate's measure: three UTF-8 bytes a token, rounded up. */
const BYTES_A_TOKEN = 3;

const TOOLS = [{ name: "Read", description: "Read a file.", input_schema: { type: "object", properties: { file_path: { type: "string" } }, required: ["file_path"] } }];

let up: AgentProvider;
let worker: Worker;
let s: Splice;

beforeAll(async () => {
  up = new AgentProvider("the provider").start();
  worker = new Worker().start();
  s = await Splice.boot(
    head({ key: "astra", command: "claude-astra", port: await freePort(), url: up.url }) +
      head({ key: "borea", command: "claude-borea", port: await freePort(), url: up.url }) +
      agentCapability("advisor", { heads: ["astra"], url: worker.url }),
    KEYS,
  );
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  up?.stop();
  worker?.stop();
});

afterEach(() => {
  worker.work = IDLE;
  worker.text = () => "The plan is sound.";
});

const mark = () => `m${crypto.randomUUID().slice(0, 8)}`;

/** What `count_tokens` answers for `messages` of `session` on `l`, asked the way Claude Code asks before a turn. */
async function counted(l: Launched, session: string, messages: Message[]): Promise<number> {
  const user = JSON.stringify({ device_id: "c0ffee".repeat(11).slice(0, 64), account_uuid: "", session_id: session });
  const r = await fetch(`${l.sets.ANTHROPIC_BASE_URL}/v1/messages/count_tokens`, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "anthropic-version": "2023-06-01",
      "user-agent": INTERACTIVE,
      "x-app": "cli",
      "x-api-key": presentedKey(l),
      "x-claude-code-session-id": session,
    },
    body: JSON.stringify({ model: l.sets.ANTHROPIC_MODEL, metadata: { user_id: user }, tools: TOOLS, messages }),
  });
  const body = await r.text();
  expect(r.status, body).toBe(200);
  return (JSON.parse(body) as { input_tokens: number }).input_tokens;
}

const bytes = (x: unknown): number => new TextEncoder().encode(JSON.stringify(x)).length;

describe("count-adds", () => {
  test("the tool splice offers is counted: the same request reads larger on the head that adds it, by that tool", async () => {
    const m = mark();
    const astra = await launch(s, "claude-astra");
    const borea = await launch(s, "claude-borea");
    const messages: Message[] = [{ role: "user", content: opening(`Move the retry ladder (${m}).`) }];
    const plain = await counted(borea, crypto.randomUUID(), messages);
    const added = await counted(astra, crypto.randomUUID(), messages);

    // What astra really sends for that turn: the provider saw the advisor's tool after the client's own.
    up.plan(m, [answer(text("Done."))]);
    await first(astra, `Move the retry ladder (${m}).`);
    const sentTools = (up.with(m)[0]!.body as { tools?: { name: string }[] }).tools ?? [];
    const offered = sentTools.find((t) => t.name === ADVISOR.name);
    expect(offered).toBeDefined();

    const more = added - plain;
    const tool = bytes(offered) / BYTES_A_TOKEN;
    expect(more).toBeGreaterThan(0);
    // The tool's own bytes and the comma that joins it to the client's, give or take the rounding of two estimates.
    expect(Math.abs(more - tool)).toBeLessThanOrEqual(2);
  });

  test("the calls splice answered earlier in a session are counted where they go back", async () => {
    const m = mark();
    const astra = await launch(s, "claude-astra");
    // A review long enough to tell from rounding: it goes back to the provider as the call's result on every later turn.
    const review = `The plan is sound. ${"Keep the ladder's third rung. ".repeat(200)}`;
    worker.text = () => review;
    up.plan(m, [asking(toolId(), `Is the plan sound? (${m})`, [text("Asking for a review.")]), answer(text("The plan holds."))]);
    const opened = await first(astra, `Move the retry ladder (${m}).`);
    expect(opened.sent.status).toBe(200);
    const shown = assemble(opened.sent.body).blocks.filter((b: Block) => b.type === "text" || b.type === "thinking");

    // The session's next request as its client holds it: the client never saw the call or its result.
    const next = second(opened.mine).map((msg, i) => (i === 1 ? { ...msg, content: shown } : msg));
    const here = await counted(astra, opened.session, next);
    // The same bytes from a session that keeps nothing.
    const elsewhere = await counted(astra, crypto.randomUUID(), next);
    expect(here - elsewhere).toBeGreaterThanOrEqual(Math.floor(new TextEncoder().encode(review).length / BYTES_A_TOKEN));
  });
});
