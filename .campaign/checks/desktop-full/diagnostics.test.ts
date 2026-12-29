// df-diagnostics: `splice desktop` and `splice doctor` say which mode Claude Desktop is in (off, Claude (Splice) beside
// the person's own, all of the person's own, or a configuration that is not splice's), whether Desktop has been reopened
// since splice changed its configuration, the rows of Desktop's picker, and the last turn sent through the door.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort, mockHead } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { allModels, base, customHeaders, deskJson, gatewayTurn, modelsPage, runHelper, theirConfig } from "./lib/full.ts";

setDefaultTimeout(180_000);

const ASTRA = "claude-astra--astra-large";
const ASTRA_SMALL = "claude-astra--astra-small";

let astra: Upstream;
let vega: Upstream;
let heads: string;
let s: Splice;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large").start();
  vega = new Upstream("vega", "grok-vega").start();
  heads = slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" });
  s = await Splice.boot(heads);
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
  vega?.stop();
});

/** `splice desktop` and `splice doctor` in words. */
function said(): { desktop: string; doctor: string } {
  const a = s.cli(["desktop"]);
  const b = s.cli(["doctor"]);
  return { desktop: a.out + a.err, doctor: b.out + b.err };
}

describe("df-diagnostics", () => {
  test("off: both say Desktop is off", () => {
    expect(deskJson(s).mode).toBe("off");
    expect(deskJson(s).relaunched).toBeNull();
    const w = said();
    expect(w.desktop).toMatch(/^Desktop: off/m);
    expect(w.doctor).toMatch(/Claude Desktop: off/);
  });

  test("all of the person's own Desktop on splice: both say so, and that it has to be reopened", () => {
    const r = s.cli(["desktop", "on", "--replace-default", "--yes", "--model", ASTRA]);
    expect(r.code, r.out + r.err).toBe(0);
    expect(deskJson(s).mode).toBe("app");
    const w = said();
    expect(w.desktop).toMatch(/^Desktop: on: all of Claude Desktop \(Chat, Cowork and the Code tab\) runs on splice; .*quit and reopen/m);
    expect(w.doctor).toMatch(/Claude Desktop: on: all of Claude Desktop \(Chat, Cowork and the Code tab\) runs on splice/);
  });

  test("Claude (Splice) beside it: not reopened until Desktop asks the door after the change, and both say to quit and reopen it", async () => {
    turnOn(s, "--model", ASTRA);
    expect(deskJson(s).mode).toBe("side_by_side");
    expect(deskJson(s).relaunched).toBe(false);
    let w = said();
    expect(w.desktop).toMatch(/^Desktop: on: Claude \(Splice\) gateway mode/m);
    expect(w.desktop).toMatch(/quit and reopen/i);
    expect(w.doctor).toMatch(/Claude Desktop: on: Claude \(Splice\) gateway mode/);
    expect(w.doctor).toMatch(/quit and reopen/i);
    const p = await modelsPage(base(s), { key: runHelper(s).out, headers: customHeaders(s) });
    expect(p.status).toBe(200);
    expect(deskJson(s).relaunched).toBe(true);
    w = said();
    expect(w.desktop).not.toMatch(/quit and reopen/i);
  });

  test("the picker rows Desktop is given are said, as discovery answers them", async () => {
    const rows = await allModels(base(s), runHelper(s).out);
    expect((deskJson(s).picker ?? []).map((r) => r.id)).toEqual(rows.map((r) => r.id));
    for (const r of rows) expect(said().desktop).toContain(r.id);
  });

  test("the last turn sent is said, with its session", async () => {
    for (const model of [ASTRA_SMALL, ASTRA]) {
      const session = crypto.randomUUID();
      expect((await gatewayTurn(s, { key: runHelper(s).out, model, session })).status).toBe(200);
      expect(deskJson(s).last_turn).toEqual(expect.objectContaining({ session_id: session, provider: "astra", model_asked: model }));
      expect(said().desktop).toMatch(new RegExp(`^Last turn sent: .*${session}`, "m"));
    }
  });

  test("a head added after Desktop read its picker: both say the picker changed and to quit and reopen, until Desktop reads it again", async () => {
    expect(deskJson(s).picker_current).toBe(true);
    expect(said().desktop).not.toMatch(/picker changed/i);
    s.writeConfig(heads + mockHead({ key: "vega", command: "claude-vega", port: await freePort(), url: vega.url, model: "grok-vega" }));
    await s.restart();
    expect(deskJson(s).mode).toBe("side_by_side");
    expect(deskJson(s).picker_current).toBe(false);
    let w = said();
    expect(w.desktop).toMatch(/picker changed since Claude Desktop last read it, so quit and reopen Claude Desktop/);
    expect(w.doctor).toMatch(/picker changed since Claude Desktop last read it/);
    expect(w.doctor).toMatch(/quit and reopen Claude Desktop/);
    const p = await modelsPage(base(s), { key: runHelper(s).out, headers: customHeaders(s) });
    expect(p.status).toBe(200);
    expect(p.data.map((r) => r.owned_by)).toContain("vega");
    expect(deskJson(s).picker_current).toBe(true);
    w = said();
    expect(w.desktop).not.toMatch(/picker changed/i);
  }, 240_000);

  test("a configuration of someone else's applied in the person's own Desktop is named, in both", () => {
    s.cli(["desktop", "off"]);
    theirConfig(s);
    expect(deskJson(s).mode).toBe("other");
    const w = said();
    expect(w.desktop).toMatch(/^Desktop: another configuration decides Claude Desktop's provider \(Work Bedrock\)/m);
    expect(w.doctor).toMatch(/Claude Desktop: another configuration decides Claude Desktop's provider \(Work Bedrock\)/);
  });
});
