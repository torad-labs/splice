// agent-call-bounds: the loop that answers the model's calls of a tool is bounded, and no bound ends a turn
// (docs/specs/harness.md, decision 14). A worker that never answers is given up at its tool's `timeout_s`, the model is
// told so in the call's result, and it goes on. A result larger than its tool's `max_result_bytes` (256 KiB unless
// set) is cut there and says so. Nothing caps the rounds of one request unless a tool sets `max_rounds`; at a set cap
// the calls past it are not run, the model is told, and the turn still ends with an answer. A person who leaves stops
// a model that calls a tool forever: the provider is not asked again and the worker is not asked again.

import { afterAll, afterEach, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { TOOL, modesTable, requireTemplate } from "../modes/lib/modes.ts";
import { Splice, freePort, until } from "../server/lib/harness.ts";
import { type Launched, launch } from "../speed/lib/session.ts";
import { ADVISOR, AgentProvider, type Reply, agentCapability, answer, asking, assemble, call, resultText, text, toolId } from "./lib/agent.ts";
import { type Block, IDLE, KEYS, type SeenTurn, Worker, blocks, first, head, opening, send } from "./lib/capability.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(120_000);

const KIB = 1024;
/** The size a result is cut at when nobody set one. */
const DEFAULT_CAP = 256 * KIB;

let up: AgentProvider;
/** On astra: nothing set beside a two-second time limit. On cirrus: three rounds and 2 KiB a result. */
let open: Worker;
let capped: Worker;
let s: Splice;

beforeAll(async () => {
  requireTemplate();
  up = new AgentProvider("the provider").start();
  open = new Worker().start();
  capped = new Worker().start();
  s = await Splice.boot(
    head({ key: "astra", command: "claude-astra", port: await freePort(), url: up.url }) +
      head({ key: "cirrus", command: "claude-cirrus", port: await freePort(), url: up.url }) +
      head({ key: "draco", command: "claude-draco", port: await freePort(), url: up.url }) +
      agentCapability("advisor", { heads: ["astra"], url: open.url, timeout: 2 }) +
      agentCapability("bounded", { heads: ["cirrus"], url: capped.url, extra: "max_rounds = 3\nmax_result_bytes = 2048" }) +
      modesTable("template", "heads = { draco = true }", "max_result_bytes = 1024"),
    KEYS,
  );
}, 300_000);

/** A session launched on the head `command` serves, the way the `splice-launch` shim launches one: every test
 *  enters the daemon through its launch route and then through the address and key that route hands out. */
async function on(command: "claude-astra" | "claude-cirrus" | "claude-draco"): Promise<Launched> {
  return launch(s, command);
}

afterAll(async () => {
  await s?.dispose();
  for (const each of [up, open, capped]) each?.stop();
});

afterEach(() => {
  for (const each of [open, capped]) {
    each.work = IDLE;
    each.text = () => "The plan is sound.";
  }
});

/** A marker that ties a test's requests together. */
const mark = () => `m${crypto.randomUUID().slice(0, 8)}`;

/** The model's message that calls the advisor again. */
const again = (m: string): Reply => asking(toolId(), `Is the plan sound? (${m})`, [text("Asking for a review.")]);

/** The tool results the request's last message carries. */
const results = (turn: SeenTurn): Block[] => blocks(turn.body.messages.at(-1)).filter((b) => b.type === "tool_result");

/** The text the client was sent, its text blocks joined. */
const said = (body: string): string =>
  assemble(body)
    .blocks.filter((b) => b.type === "text")
    .map((b) => b.text ?? "")
    .join("");

describe("agent-call-bounds", () => {
  test("a worker that never answers is given up at timeout_s: the model is told and the turn goes on", async () => {
    const m = mark();
    up.plan(m, [again(m), answer(text("Going on without the review."))]);
    open.work = { ...IDLE, waitMs: 60_000 };
    const started = Date.now();
    const { session, sent } = await first(await on("claude-astra"), `Move the retry ladder (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(sent.error).toBeNull();
    expect(Date.now() - started, "the turn did not wait for the worker").toBeLessThan(30_000);
    expect(said(sent.body)).toContain("Going on without the review.");
    const asked = up.with(m);
    expect(asked.length).toBe(2);
    const told = results(asked[1]!);
    expect(told.length).toBe(1);
    expect(told[0]!.is_error).toBe(true);
    expect(resultText(told[0])).toContain("advisor");
    expect(resultText(told[0])).toContain("it passed its time limit of 2 s");
    await until("the worker's request is dropped", () => open.dropped.includes(session), 5000);
  });

  test("a result over 256 KiB is cut there and says so, when nobody set a size", async () => {
    const m = mark();
    up.plan(m, [again(m), answer(text("Read what fits."))]);
    const big = 300 * KIB;
    open.text = () => "r".repeat(big);
    const { sent } = await first(await on("claude-astra"), `Move the retry ladder (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(said(sent.body)).toContain("Read what fits.");
    const got = resultText(results(up.with(m)[1]!)[0]);
    expect(Buffer.byteLength(got)).toBeLessThanOrEqual(DEFAULT_CAP);
    expect(Buffer.byteLength(got), "cut at the size, not far under it").toBeGreaterThan(DEFAULT_CAP - KIB);
    expect(got.startsWith("rrrr")).toBe(true);
    expect(got.endsWith(`[splice cut this result here: advisor returned ${big} bytes and its limit is ${DEFAULT_CAP} (max_result_bytes). Ask for less at a time to read the rest.]`)).toBe(true);
  });

  test("a result within 256 KiB reaches the model whole", async () => {
    const m = mark();
    up.plan(m, [again(m), answer(text("Read it all."))]);
    const whole = "w".repeat(200 * KIB);
    open.text = () => whole;
    await first(await on("claude-astra"), `Move the retry ladder (${m}).`);
    expect(resultText(results(up.with(m)[1]!)[0])).toBe(whole);
  });

  test("a capability's max_result_bytes is the size its results are cut at", async () => {
    const m = mark();
    up.plan(m, [again(m), answer(text("Read what fits."))]);
    capped.text = () => "é".repeat(3000);
    await first(await on("claude-cirrus"), `Move the retry ladder (${m}).`);
    const got = resultText(results(up.with(m)[1]!)[0]);
    expect(Buffer.byteLength(got)).toBeLessThanOrEqual(2048);
    expect(got.startsWith("ééé")).toBe(true);
    expect(got, "cut where a character ends").not.toContain("\uFFFD");
    expect(got).toContain("bounded returned 6000 bytes and its limit is 2048 (max_result_bytes)");
  });

  test("a mode's max_result_bytes, in its table in splice.toml, is the size its tools' results are cut at", async () => {
    const m = mark();
    const id = toolId();
    up.plan(m, [{ blocks: [call(id, TOOL, { text: `${m} ${"s".repeat(3000)}` })], stop: "tool_use" }, answer(text("Heard it back."))]);
    const { sent } = await first(await on("claude-draco"), `Say it back (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(said(sent.body)).toContain("Heard it back.");
    const told = results(up.with(m)[1]!);
    expect(told[0]!.tool_use_id).toBe(id);
    const got = resultText(told[0]);
    expect(Buffer.byteLength(got)).toBeLessThanOrEqual(1024);
    expect(got).toContain(m);
    expect(got).toContain("its limit is 1024 (max_result_bytes)");
  });

  test("nothing caps the rounds when no cap is set: a model that calls the tool thirty times is answered thirty times", async () => {
    const m = mark();
    up.loop(m, (_raw, before) => (before < 30 ? again(m) : answer(text("Thirty reviews later."))));
    const { session, sent } = await first(await on("claude-astra"), `Move the retry ladder (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(said(sent.body)).toContain("Thirty reviews later.");
    expect(open.of(session).length).toBe(30);
    expect(up.with(m).length).toBe(31);
    expect(assemble(sent.body).count("message_stop")).toBe(1);
  });

  test("at max_rounds the calls are not run, the model is told so, and it answers", async () => {
    const m = mark();
    up.loop(m, (raw) => (raw.includes("max_rounds") ? answer(text("Here is what I have so far.")) : again(m)));
    const { session, sent } = await first(await on("claude-cirrus"), `Move the retry ladder (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(sent.error).toBeNull();
    const got = assemble(sent.body);
    expect(got.count("message_start")).toBe(1);
    expect(got.count("message_stop")).toBe(1);
    expect(got.stops).toEqual(["end_turn"]);
    expect(got.blocks.some((b) => b.type === "tool_use")).toBe(false);
    expect(sent.body).not.toContain(ADVISOR.name);
    expect(said(sent.body)).toContain("Here is what I have so far.");
    expect(capped.of(session).length, "the worker is asked for three rounds and no more").toBe(3);
    const asked = up.with(m);
    expect(asked.length, "three rounds answered, the round past the cap told, then the answer").toBe(5);
    for (const at of [1, 2, 3]) expect(results(asked[at]!)[0]!.is_error ?? false).toBe(false);
    const told = results(asked[4]!)[0]!;
    expect(told.is_error).toBe(true);
    expect(resultText(told)).toBe(
      "bounded was not run: this turn reached its limit of 3 rounds of tool calls (max_rounds). Call no more tools in this turn. Answer now with what you have, and say what is left to do.",
    );
  });

  test("a model that calls again after it is told still ends the turn as an answer, and the session goes on", async () => {
    const m = mark();
    const n = mark();
    // It calls the tool whatever it is told, until the person's next message.
    up.loop(m, (raw) => (raw.includes(n) ? answer(text("Going on from there.")) : again(m)));
    const typed = opening(`Move the retry ladder (${m}).`);
    const session = crypto.randomUUID();
    const cirrus = await on("claude-cirrus");
    const sent = await send(cirrus, session, [{ role: "user", content: typed }]);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(sent.error).toBeNull();
    const got = assemble(sent.body);
    expect(got.count("message_stop")).toBe(1);
    expect(got.stops).toEqual(["end_turn"]);
    expect(got.blocks.some((b) => b.type === "tool_use")).toBe(false);
    expect(said(sent.body)).toContain(
      "[splice: this turn reached its limit of 3 rounds of tool calls (max_rounds), and the model's last calls were not run. Ask it to continue, or raise max_rounds.]",
    );
    expect(capped.of(session).length).toBe(3);
    expect(up.with(m).length, "the provider is asked once after the model is told, and no more").toBe(5);

    // The next turn carries the client's copy of that answer: the provider takes the history back.
    const refusedBefore = up.refused.length;
    const next = await send(cirrus, session, [
      { role: "user", content: typed.map(({ cache_control: _, ...b }) => b) as Block[] },
      { role: "assistant", content: got.blocks },
      { role: "user", content: [{ type: "text", text: `Go on (${n}).` }] },
    ]);
    expect(next.status, next.body.slice(0, 2000)).toBe(200);
    expect(up.refused.length, up.refused.at(-1)?.why).toBe(refusedBefore);
    expect(said(next.body)).toContain("Going on from there.");
    const history = JSON.stringify(up.with(n).at(-1)!.body.messages);
    expect(history, "the answered calls are put back with their results").toContain("tool_result");
  });

  test("the person leaves while a model calls the tool forever: the provider and the worker are not asked again", async () => {
    const m = mark();
    up.loop(m, () => again(m));
    open.work = { ...IDLE, waitMs: 150 };
    const session = crypto.randomUUID();
    const gone = new AbortController();
    const astra = await on("claude-astra");
    const sending = send(astra, session, [{ role: "user", content: opening(`Move the retry ladder (${m}).`) }], { signal: gone.signal }).catch(() => null);
    await until("the loop is under way", () => open.of(session).length >= 4);
    gone.abort();
    await sending;
    // One call may have been under way when the person left; after it nothing more is asked of anyone.
    await Bun.sleep(1500);
    const worker = open.of(session).length;
    const provider = up.with(m).length;
    await Bun.sleep(3000);
    expect(open.of(session).length).toBe(worker);
    expect(up.with(m).length).toBe(provider);
  }, 60_000);
});
