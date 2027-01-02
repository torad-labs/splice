// loop-bill: what a turn costs is true when splice runs tools inside it (docs/specs/server-mode.md, F5, and
// docs/specs/harness.md, decision 15). One client request whose model calls a tool splice answers is several requests
// to the provider; its one ledger row carries every one's bill, how many there were, how many calls splice answered
// and how long their work took, and which limit ended it when one did between two of its rounds. A turn with no such call keeps the row it always had.
import { afterAll, afterEach, beforeAll, expect, setDefaultTimeout, test } from "bun:test";
import { AgentProvider, type Bill, type Reply, agentCapability, answer, asking, assemble, text, toolId } from "../harness/lib/agent.ts";
import { type Block, IDLE, KEYS, Worker, head } from "../harness/lib/capability.ts";
import { json, until } from "./lib/harness.ts";
import { COMMAND, Server } from "./lib/server.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(120_000);

const MODEL = "mock-large";
/** The rate card of the head's model, in USD per million tokens (capability.ts, head). */
const RATE = { input: 2.0, cacheRead: 0.5, output: 8.0 };

export interface Row {
  person: string;
  model: string;
  status: number;
  outcome: string;
  prompt_tokens: number;
  cached_tokens: number;
  completion_tokens: number;
  cost_usd: number | null;
  duration_ms: number;
  rounds?: number;
  tool_calls?: number;
  tool_ms?: number;
  ended_by_limit?: string | null;
  [k: string]: unknown;
}

/** The fields of a ledger row before it said what a turn was beyond one request (ledger.test.ts reads each). */
const BEFORE = [
  "at", "person", "team", "device", "command", "model", "route", "upstream", "status", "outcome",
  "prompt_tokens", "cached_tokens", "completion_tokens", "ttft_ms", "duration_ms", "prefill_tps", "decode_tps", "cost_usd",
];

let up: AgentProvider;
let worker: Worker;
let srv: Server;

beforeAll(async () => {
  up = new AgentProvider("the provider").start();
  worker = new Worker().start();
  srv = await Server.boot({
    env: KEYS,
    head: (_, port) => head({ key: "mock", command: COMMAND, port, url: up.url, model: MODEL }) + agentCapability("advisor", { heads: ["mock"], url: worker.url }),
  });
}, 900_000);

afterAll(async () => {
  await srv?.dispose();
  up?.stop();
  worker?.stop();
}, 60_000);

afterEach(() => {
  worker.work = IDLE;
});

/** How many calls the worker has been asked since `since`, a count of them taken as a test began. */
const workedSince = (since: number) => worker.asked.length - since;

const mark = () => `m${crypto.randomUUID().slice(0, 8)}`;
const rowsOf = (person: string) => json<{ rows: Row[] }>(srv.cli(["server", "usage", "rows", "--json", "--since", "1h", "--person", person])).rows;
const rowOf = async (person: string) => {
  await until(`a ledger row for ${person}`, () => rowsOf(person).length >= 1, 20_000);
  const rows = rowsOf(person);
  expect(rows.length).toBe(1);
  return rows[0]!;
};

/** `person`'s rows as `splice server usage rows` prints them: each line's cells under its column's name. */
function printed(person: string): Record<string, string>[] {
  const ran = srv.cli(["server", "usage", "rows", "--since", "1h", "--person", person]);
  expect(ran.code, ran.err).toBe(0);
  const lines = ran.out.trimEnd().split("\n");
  const names = lines[0]!.trim().split(/ {2,}/);
  return lines.slice(1).map((l) => Object.fromEntries(l.trim().split(/ {2,}/).map((cell, i) => [names[i]!, cell])));
}

/** How many turns of `person`'s a limit ended, as the report counts them. */
const endedByLimit = (person: string): unknown =>
  json<{ groups: { key: string; errors: number; ended_by_limit: number }[] }>(srv.cli(["server", "usage", "report", "--since", "1h", "--format", "json"])).groups
    .filter((g) => g.key === person)
    .map((g) => [g.errors, g.ended_by_limit]);

/** What the provider bills `bills` together, as a ledger row counts it: every prompt token, the share read from the
 *  cache, the answers' tokens, and the price at the model's rate card. */
function billed(bills: Bill[]) {
  const sum = (f: (b: Bill) => number) => bills.reduce((n, b) => n + f(b), 0);
  const fresh = sum((b) => b.input);
  const cached = sum((b) => b.cacheRead ?? 0);
  const out = sum((b) => b.output);
  return { prompt: fresh + cached, cached, completion: out, usd: (fresh * RATE.input + cached * RATE.cacheRead + out * RATE.output) / 1e6 };
}

const TOOLS = [{ name: "Read", description: "Read a file.", input_schema: { type: "object", properties: { file_path: { type: "string" } }, required: ["file_path"] } }];

/** One turn of a new session through the server's listener, as Claude Code sends one, read to its end. */
async function turn(key: string, typed: string): Promise<{ status: number; body: string }> {
  const session = crypto.randomUUID();
  const r = await fetch(srv.turnUrl, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "anthropic-version": "2023-06-01",
      "user-agent": "claude-cli/2.1.326 (external, cli)",
      "x-app": "cli",
      "x-api-key": key,
      "x-claude-code-session-id": session,
    },
    body: JSON.stringify({
      model: MODEL,
      max_tokens: 1024,
      stream: true,
      metadata: { user_id: JSON.stringify({ device_id: "c0ffee".repeat(11).slice(0, 64), account_uuid: "", session_id: session }) },
      tools: TOOLS,
      messages: [{ role: "user", content: [{ type: "text", text: typed }] }],
    }),
  });
  return { status: r.status, body: await r.text() };
}

const said = (body: string): string =>
  assemble(body)
    .blocks.filter((b: Block) => b.type === "text")
    .map((b: Block) => b.text ?? "")
    .join("");

const ask = (m: string, bill: Bill): Reply => ({ ...asking(toolId(), `Is the plan sound? (${m})`, [text("Asking for a review.")]), bill });

test("a three-round turn's row is the provider's three bills, with its rounds, its tool calls and their time", async () => {
  const m = mark();
  const bills: Bill[] = [
    { input: 1000, output: 50 },
    { input: 100, cacheRead: 1000, output: 30 },
    { input: 60, cacheRead: 1150, output: 80 },
  ];
  up.plan(m, [ask(m, bills[0]!), ask(m, bills[1]!), { ...answer(text("The plan holds.")), bill: bills[2]! }]);
  worker.work = { ...IDLE, waitMs: 300 };
  const began = worker.asked.length;
  const k = srv.mint("ana@example.com");
  const sent = await turn(k.key, `Move the retry ladder (${m}).`);
  expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
  expect(said(sent.body)).toContain("The plan holds.");
  expect(up.with(m).length).toBe(3);
  expect(workedSince(began)).toBe(2);

  const row = await rowOf("ana@example.com");
  const want = billed(bills);
  expect(row.outcome).toBe("ok");
  expect([row.prompt_tokens, row.cached_tokens, row.completion_tokens]).toEqual([want.prompt, want.cached, want.completion]);
  expect(row.cost_usd).toBeCloseTo(want.usd, 9);
  expect(row.rounds).toBe(3);
  expect(row.tool_calls).toBe(2);
  expect(row.tool_ms).toBeGreaterThanOrEqual(600);
  expect(row.tool_ms).toBeLessThanOrEqual(row.duration_ms);
  expect(row.ended_by_limit).toBeNull();
  expect(printed("ana@example.com")[0]).toMatchObject({ ROUNDS: "3", TOOL_CALLS: "2", TOOL_MS: String(row.tool_ms), ENDED_BY_LIMIT: "-" });
});

test("a budget that runs out between a turn's rounds ends the turn there: the next tools are not run, the person is told, the row holds what was spent", async () => {
  const m = mark();
  // The first round costs 0.0024 USD and the second 0.00094: under the budget after one, over it after two.
  const bills: Bill[] = [
    { input: 1000, output: 50 },
    { input: 100, cacheRead: 1000, output: 30 },
  ];
  expect(srv.cli(["server", "budget", "set", "--person", "bea@example.com", "--daily-usd", "0.003", "--action", "block"]).code).toBe(0);
  up.plan(m, [ask(m, bills[0]!), ask(m, bills[1]!), answer(text("This round is never asked for."))]);
  const began = worker.asked.length;
  const k = srv.mint("bea@example.com");
  const sent = await turn(k.key, `Move the retry ladder (${m}).`);

  // The answer is whole: it opened, it ended once as an answer, and it says why it ended here.
  expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
  const got = assemble(sent.body);
  expect(got.count("message_stop")).toBe(1);
  expect(got.stops).toEqual(["end_turn"]);
  expect(got.count("error")).toBe(0);
  expect(got.blocks.filter((b: Block) => b.type === "tool_use")).toEqual([]);
  const words = said(sent.body);
  expect(words).toContain("Asking for a review.");
  expect(words).toContain("[splice: this turn ended here and the model's last tool calls were not run: the daily budget of bea@example.com is spent");
  expect(words).toContain("ask the server's operator to raise it");
  // The second round's call was not worked, and the provider was not asked a third time.
  expect(workedSince(began)).toBe(1);
  expect(up.with(m).length).toBe(2);

  const row = await rowOf("bea@example.com");
  const want = billed(bills);
  expect([row.status, row.outcome]).toEqual([200, "ok"]);
  expect([row.prompt_tokens, row.cached_tokens, row.completion_tokens]).toEqual([want.prompt, want.cached, want.completion]);
  expect(row.cost_usd).toBeCloseTo(want.usd, 9);
  expect([row.rounds, row.tool_calls]).toEqual([2, 1]);
  // The row, the printed table and the report say a budget ended it, though it is no error.
  expect(row.ended_by_limit).toBe("person_budget");
  expect(printed("bea@example.com")[0]).toMatchObject({ STATUS: "200", OUTCOME: "ok", ROUNDS: "2", TOOL_CALLS: "1", ENDED_BY_LIMIT: "person_budget" });
  expect(endedByLimit("bea@example.com")).toEqual([[0, 1]]);

  // The budget holds what the turn spent: the next turn is refused before any provider, and its row says no round.
  const next = await turn(k.key, `And now (${m}b)?`);
  expect(next.status).toBe(400);
  expect(next.body).toContain("budget");
  expect(up.with(`${m}b`).length).toBe(0);
  await until("the refused turn's row", () => rowsOf("bea@example.com").length >= 2, 20_000);
  const refused = rowsOf("bea@example.com")[1]!;
  expect([refused.outcome, refused.rounds, refused.tool_calls, refused.tool_ms]).toEqual(["refused", 0, 0, 0]);
  // Refused before it began, which its outcome says: no limit ended it between two rounds.
  expect(refused.ended_by_limit).toBeNull();
});

test("the provider's own daily budget ends a turn between its rounds, and the row names it", async () => {
  const m = mark();
  const set = (daily_usd: number | null) =>
    srv.s.api("/api/budgets", {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ budgets: daily_usd === null ? [] : [{ head: "mock", daily_usd, action: "block" }] }),
    });
  // What earlier tests spent counts in the provider's day too, so the one round here passes whatever is left of it.
  const capped = await set(1);
  expect(capped.status, await capped.text()).toBe(200);
  try {
    up.plan(m, [ask(m, { input: 1_000_000, output: 50 }), answer(text("This round is never asked for."))]);
    const sent = await turn(srv.mint("eli@example.com").key, `Move the retry ladder (${m}).`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    expect(said(sent.body)).toContain("the model's last tool calls were not run");
    expect(up.with(m).length).toBe(1);
    const row = await rowOf("eli@example.com");
    expect([row.status, row.outcome, row.rounds, row.ended_by_limit]).toEqual([200, "ok", 1, "provider_budget"]);
  } finally {
    expect((await set(null)).status).toBe(200);
  }
});

test("the tokens a person may use in a minute end a turn between its rounds too", async () => {
  const m = mark();
  expect(srv.cli(["server", "person", "set", "cy@example.com", "--tpm", "1500"]).code).toBe(0);
  // 1,050 tokens after one round, 2,180 after two: under the 1,500 a minute, then over it.
  const bills: Bill[] = [
    { input: 1000, output: 50 },
    { input: 100, cacheRead: 1000, output: 30 },
  ];
  up.plan(m, [ask(m, bills[0]!), ask(m, bills[1]!), answer(text("This round is never asked for."))]);
  const sent = await turn(srv.mint("cy@example.com").key, `Move the retry ladder (${m}).`);
  expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
  expect(assemble(sent.body).stops).toEqual(["end_turn"]);
  expect(said(sent.body)).toContain("cy@example.com's turns used 2180 tokens in the last minute");
  expect(up.with(m).length).toBe(2);
  const row = await rowOf("cy@example.com");
  expect([row.prompt_tokens + row.completion_tokens, row.rounds, row.tool_calls]).toEqual([2180, 2, 1]);
  expect(row.ended_by_limit).toBe("tokens_per_minute");
});

test("a turn with no tool of splice's keeps the row it had: one round, no tool call, and nothing else new", async () => {
  const m = mark();
  const bill: Bill = { input: 1000, cacheRead: 200, output: 40 };
  up.plan(m, [{ ...answer(text("Done.")), bill }]);
  const began = worker.asked.length;
  const sent = await turn(srv.mint("dov@example.com").key, `Say done (${m}).`);
  expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
  expect(workedSince(began)).toBe(0);
  const row = await rowOf("dov@example.com");
  const want = billed([bill]);
  expect([row.status, row.outcome, row.model]).toEqual([200, "ok", MODEL]);
  expect([row.prompt_tokens, row.cached_tokens, row.completion_tokens]).toEqual([want.prompt, want.cached, want.completion]);
  expect(row.cost_usd).toBeCloseTo(want.usd, 9);
  expect([row.rounds, row.tool_calls, row.tool_ms]).toEqual([1, 0, 0]);
  expect(row.ended_by_limit).toBeNull();
  // Every field a row had before, by name, and the four it gained.
  expect(Object.keys(row).sort()).toEqual([...BEFORE, "rounds", "tool_calls", "tool_ms", "ended_by_limit"].sort());
});
