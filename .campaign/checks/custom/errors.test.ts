// cp-errors: what a team's gateway says reaches the person. A 503 that says when to come back (a model that is loading)
// is waited out by splice when that is seconds away, and the turn is answered. A refusal splice does not know is asked
// once more, then ends the turn. A provider that sets `error_messages = "whole"` has its own error messages shown as it
// wrote them, whole, on a 503 and on a 4xx (an outdated client told to update), instead of cut to their first readable
// sentence. A provider that does not set it keeps splice's filter.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort, type Turn } from "../server/lib/harness.ts";
import { ask, session, toDoor } from "../door/lib/claude.ts";
import { Gateway, MODEL, TeamCli, errorOf, keyProvider } from "./lib/team.ts";

setDefaultTimeout(120_000);

const LOADING = "GLM-5.3-Flash is loading on the Acme cluster. About 40 seconds are left; please wait and try again.";
const FULL = "GLM-5.3-Flash is at capacity on the Acme cluster. Every replica is busy; please wait and try again.";
const OUTDATED =
  "Your acme-ai CLI 1.2.0 is out of date. Run `acme-ai update` to get 1.4.0, then start claude again. Details: https://wiki.acme.example/ai/update.";

let cli: TeamCli;
let whole: Gateway;
let filtered: Gateway;
let s: Splice;

async function turn(key: string, marker: string): Promise<Turn> {
  return ask(await session(s), { model: `claude-${key}--${MODEL}`, content: marker });
}

beforeAll(async () => {
  cli = new TeamCli();
  whole = new Gateway(cli).start();
  whole.open = true;
  filtered = new Gateway(cli).start();
  filtered.open = true;
  s = await Splice.boot(
    keyProvider({ key: "acme", url: whole.url, port: await freePort(), provider: 'error_messages = "whole"' }) +
      keyProvider({ key: "plain", url: filtered.url, port: await freePort() }),
  );
  toDoor(s);
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  whole?.stop();
  filtered?.stop();
  cli?.dispose();
});

describe("cp-errors", () => {
  test("a 503 whose Retry-After is seconds away is waited out, and the turn is answered", async () => {
    for (const [key, gw] of [["acme", whole], ["plain", filtered]] as const) {
      gw.next.push({ status: 503, message: LOADING, headers: { "retry-after": "7" } });
      const marker = `cp-errors-503-${key}-${crypto.randomUUID()}`;
      const from = Date.now();
      const t = await turn(key, marker);
      expect(t.status).toBe(200);
      expect(t.reply).toBe(gw.model.reply());
      expect(Date.now() - from).toBeGreaterThanOrEqual(7000);
      expect(gw.turnsWith(marker).length).toBe(2);
    }
  });

  test("with error_messages = whole, a 503 that does not pass is shown in the provider's own words, whole", async () => {
    // an overload with no time stated is asked again five times over about a minute
    for (let i = 0; i < 6; i++) whole.next.push({ status: 503, message: FULL });
    const t = await turn("acme", `cp-errors-503-words-${crypto.randomUUID()}`);
    expect(errorOf(t)?.message ?? "").toContain(FULL);
    expect(whole.next).toEqual([]);
  }, 150_000);

  test("with error_messages = whole, a 4xx the gateway wrote is shown whole, after one more try", async () => {
    whole.next.push({ status: 426, message: OUTDATED }, { status: 426, message: OUTDATED });
    const marker = `cp-errors-426-${crypto.randomUUID()}`;
    const t = await turn("acme", marker);
    expect(t.status).toBeGreaterThanOrEqual(400);
    expect(t.status).toBeLessThan(500);
    expect(errorOf(t)?.message ?? "").toContain(OUTDATED);
    expect(whole.turnsWith(marker).length).toBe(2);
  });

  test("a provider that does not ask keeps splice's filter on its messages", async () => {
    filtered.next.push({ status: 426, message: OUTDATED }, { status: 426, message: OUTDATED });
    const t = await turn("plain", `cp-errors-426-plain-${crypto.randomUUID()}`);
    expect(t.status).toBeGreaterThanOrEqual(400);
    expect(t.status).toBeLessThan(500);
    const said = errorOf(t)?.message ?? "";
    expect(said).toContain("Your acme-ai CLI 1.2.0 is out of date");
    expect(said).not.toContain("https://wiki.acme.example");
  });
});
