// live-door-model: a turn's `model` is the model Claude Code asked for, under the name the door lists it by, also
// though the door hands its head the model under the name that head runs it as. A Claude model asked for by its
// provider's selector is listed, and named back, by its own id.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { ANT, ASTRA, TwoHeads } from "./lib/heads.ts";
import { ClientTurn } from "./lib/live.ts";

setDefaultTimeout(180_000);

const heads = new TwoHeads({ gapMs: 20 });
beforeAll(() => heads.boot(), 900_000);
afterAll(() => heads.dispose());

describe("live-door-model", () => {
  test("a door turn's model is the one Claude Code asked for, by its listed name, on every head", async () => {
    const session = crypto.randomUUID();
    const f = await heads.follow(session);
    await f.hello();
    for (const [model, listed] of [[ANT, "claude-opus-5-5"], [ASTRA, ASTRA]] as const) {
      const t = ClientTurn.send(heads.d.url, heads.d.key, { model, session, content: `which model: ${model}` });
      await t.done;
      expect(t.status).toBe(200);
      const turn = await f.turnOf(t.message()!);
      expect(turn.model).toBe(listed);
      await f.endOf(String(turn.turn));
    }
  });
});
