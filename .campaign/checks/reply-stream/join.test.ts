// live-join: a follower that connects while a reply is being written gets, right after `hello`, that turn's `turn`
// event and one event per block holding everything written so far, then the live deltas, so it shows the whole reply.
// Every follower of a session gets every event, and a turn that has ended is no longer named in flight.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { until } from "../server/lib/harness.ts";
import { ANT, TwoHeads } from "./lib/heads.ts";
import { ClientTurn, received } from "./lib/live.ts";

setDefaultTimeout(180_000);

// about seven seconds a reply: time to join one halfway
const heads = new TwoHeads({ gapMs: 150, thoughts: 10, words: 30 });
beforeAll(() => heads.boot(), 900_000);
afterAll(() => heads.dispose());

const nonEmpty = <T extends { text: string; thinking: string; tool?: unknown }>(bs: T[]) => bs.filter((b) => b.text || b.thinking || b.tool);

describe("live-join", () => {
  test("a follower that joins mid-reply gets what was written so far at once, then the rest", async () => {
    const session = crypto.randomUUID();
    const t = ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, thinking: true, tools: true });
    await until("the client has some of the text", () => t.textDeltas().length >= 5, 60_000);
    const sofar = t.textDeltas().join("");
    const f = await heads.follow(session);
    const hello = await f.hello();
    expect(hello.session).toBe(session);
    expect(Array.isArray(hello.live)).toBe(true);
    expect((hello.live as unknown[]).length).toBe(1);
    const id = String((hello.live as unknown[])[0]);

    // right after hello: the turn, then the blocks so far, one event each
    await f.until("the turn after hello", (me) => me.events.length >= 2);
    expect(f.events[0]!.event).toBe("hello");
    expect(f.events[1]!.event).toBe("turn");
    expect(f.events[1]!.data!.turn).toBe(id);
    await f.until("the text so far", (me) => me.events.some((e) => e.event === "text" && e.data?.turn === id));
    const snapshot = f.events.find((e) => e.event === "text" && e.data?.turn === id)!;
    expect(String(snapshot.data!.delta).startsWith(sofar)).toBe(true);

    await t.done;
    expect(t.status).toBe(200);
    expect(f.events[1]!.data!.message).toBe(t.message());
    await f.endOf(id);
    // the whole reply, as the client received it
    const got = received(t);
    expect(got.some((b) => b.text === heads.ant.text())).toBe(true);
    expect(nonEmpty(f.blocks(id))).toEqual(got);
    // and fewer events than the client had deltas: what was written before it joined came as one event per block
    const textEvents = f.of(id).filter((e) => e.event === "text").length;
    expect(textEvents).toBeLessThan(t.textDeltas().length);
  });

  test("every follower of a session gets every event", async () => {
    const session = crypto.randomUUID();
    const a = await heads.follow(session);
    const b = await heads.follow(session);
    await Promise.all([a.hello(), b.hello()]);
    const t = ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, thinking: true, tools: true });
    await t.done;
    const turn = await a.turnOf(t.message()!);
    const id = String(turn.turn);
    await Promise.all([a.endOf(id), b.endOf(id)]);
    expect(b.of(id)).toEqual(a.of(id));
    expect(nonEmpty(a.blocks(id))).toEqual(received(t));
  });

  test("once a turn has ended, a new follower's hello names no turn in flight", async () => {
    const session = crypto.randomUUID();
    const f = await heads.follow(session);
    await f.hello();
    const t = ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, content: "short" });
    await t.done;
    await f.endOf(String((await f.turnOf(t.message()!)).turn));
    const late = await heads.follow(session);
    expect(await late.hello()).toEqual({ session, live: [] });

    // only what the person might say next is still sent then, until the session's next turn
    const ask = (content?: string) => ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, ...(content ? { content } : {}) });
    const suggested = ask("[SUGGESTION MODE: Suggest what the user might naturally type next into Claude Code.]");
    await suggested.done;
    const joined = await heads.follow(session);
    expect(await joined.hello()).toEqual({ session, live: [] });
    const turn = await joined.turnOf(suggested.message()!);
    expect(turn.suggestion).toBe(true);
    await joined.until("the suggestion's end", (me) => me.of(String(turn.turn)).some((e) => e.event === "end"), 15_000);
    const reply = ask();
    await reply.done;
    expect((await joined.turnOf(reply.message()!)).suggestion).toBe(false);
    const after = await heads.follow(session);
    await after.hello();
    await Bun.sleep(1_000);
    expect(after.turnEvent(suggested.message()!)).toBeUndefined();
  });
});
