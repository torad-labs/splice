// live-held: a compaction whose client hung up, which splice drives on, streams to its followers until it ends; and a
// turn the client asked for without streaming shows as a turn too, its whole answer at once when it is ready.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { until } from "../server/lib/harness.ts";
import { ANT, TwoHeads } from "./lib/heads.ts";
import { COMPACT_ASK, COMPACT_SYSTEM, ClientTurn, received } from "./lib/live.ts";

setDefaultTimeout(180_000);

const heads = new TwoHeads({ gapMs: 150, thoughts: 4, words: 30 });
beforeAll(() => heads.boot(), 900_000);
afterAll(() => heads.dispose());

describe("live-held", () => {
  test("a compaction the client left streams to its followers until it ends", async () => {
    const session = crypto.randomUUID();
    const f = await heads.follow(session);
    await f.hello();
    const t = ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, system: COMPACT_SYSTEM, content: COMPACT_ASK });
    await until("the client has some of the summary", () => t.textDeltas().length >= 3, 60_000);
    const message = t.message()!;
    t.abort();
    await t.done;
    const turn = await f.turnOf(message);
    expect(turn.compact).toBe(true);
    const id = String(turn.turn);
    const end = await f.endOf(id, 90_000);
    expect(end).toEqual({ turn: id, stop_reason: "end_turn", error: null });
    // the whole summary reached the follower, though the client heard only its start
    const text = f.blocks(id).map((b) => b.text).join("");
    expect(text).toBe(heads.ant.text());
    expect(t.textDeltas().join("").length).toBeLessThan(heads.ant.text().length);
  });

  test("a turn that was not streamed shows as a turn, with its whole answer and its end", async () => {
    const session = crypto.randomUUID();
    const f = await heads.follow(session);
    await f.hello();
    const t = ClientTurn.send(heads.d.url, heads.d.key, { model: ANT, session, stream: false, thinking: true, tools: true });
    await t.done;
    expect(t.status).toBe(200);
    expect(t.json).not.toBeNull();
    const turn = await f.turnOf(t.message()!);
    expect(turn.head).toBe("ant");
    expect(turn.compact).toBe(false);
    const id = String(turn.turn);
    const end = await f.endOf(id);
    expect(end).toEqual({ turn: id, stop_reason: t.stopReason(), error: null });
    const got = received(t);
    expect(got.some((b) => b.text === heads.ant.text())).toBe(true);
    expect(f.blocks(id).filter((b) => b.text || b.thinking || b.tool)).toEqual(got);
    for (const secret of [heads.ant.signature, heads.ant.toolMarker]) expect(f.raw).not.toContain(secret);
  });
});
