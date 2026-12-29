// live-door-model: a turn's `model` is the model Claude Code asked for, also when the turn came through the door, which
// hands its head the model under the name that head runs it as.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { ANT, ASTRA, TwoHeads } from "./lib/heads.ts";
import { ClientTurn } from "./lib/live.ts";

setDefaultTimeout(180_000);

const heads = new TwoHeads({ gapMs: 20 });
beforeAll(() => heads.boot(), 900_000);
afterAll(() => heads.dispose());

describe("live-door-model", () => {
  test("a door turn's model is the one Claude Code named, on every head", async () => {
    const session = crypto.randomUUID();
    const f = await heads.follow(session);
    await f.hello();
    for (const model of [ANT, ASTRA]) {
      const t = ClientTurn.send(heads.d.url, heads.d.key, { model, session, content: `which model: ${model}` });
      await t.done;
      expect(t.status).toBe(200);
      const turn = await f.turnOf(t.message()!);
      expect(turn.model).toBe(model);
      await f.endOf(String(turn.turn));
    }
  });
});
