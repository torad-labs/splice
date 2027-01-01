// df-models: the door answers Claude Desktop's model discovery, `GET /door/v1/models`, with the rows of the terminal's
// picker in the shape Desktop reads, so every model splice serves is in Desktop's picker and passes its filter. A row's
// id is the picker's own name for the model, and a turn naming it runs the model. Only Claude's own models carry a tier
// and are its default, and 1M is offered only where the model takes 1M. The rows are read from the lineup at each
// request, so a head added to splice is listed at Desktop's next discovery.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { readFileSync } from "node:fs";
import { Provider } from "../harness/lib/capability.ts";
import { Splice, freePort, json, mockHead } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { launch } from "../speed/lib/session.ts";
import { type Door, doorTurn, slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { type ModelRow, WINDOWS_TOML, addClaudeAccount, allModels, claudeHeadToml, desktopKeeps, modelsPage } from "./lib/full.ts";

setDefaultTimeout(120_000);

let anthropic: Provider;
let astra: Upstream;
let orion: Upstream;
let vega: Upstream;
let s: Splice;
let d: Door;
let heads: string;

beforeAll(async () => {
  anthropic = new Provider("anthropic").start();
  astra = new Upstream("astra", "gpt-astra-large").start();
  orion = new Upstream("orion", "gpt-orion").start();
  vega = new Upstream("vega", "grok-vega").start();
  heads =
    WINDOWS_TOML +
    slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "gpt-astra-large", small: "gpt-astra-small" }) +
    mockHead({ key: "orion", command: "claude-orion", port: await freePort(), url: orion.url, model: "gpt-orion", window: 1_048_576 }) +
    claudeHeadToml({ port: await freePort(), url: anthropic.url });
  s = await Splice.create(heads);
  addClaudeAccount(s, "claude", "work", "sk-ant-oat01-models-check");
  await s.start();
  // The saved default is a model that is not first in the picker, so moving it first is seen.
  d = turnOn(s, "--model", DEFAULT);
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  anthropic?.stop();
  astra?.stop();
  orion?.stop();
  vega?.stop();
});

/** The rows the terminal's picker lists, as `splice claude --json` says them. */
function terminalPicker(): { model: string; label: string; provider: string }[] {
  const r = s.cli(["claude", "--json"]);
  if (r.code !== 0) throw new Error(`splice claude --json exited ${r.code}:\n${r.out}\n${r.err}`);
  return json<{ models: { model: string; label: string; provider: string }[] }>(r).models;
}

const DEFAULT = "claude-orion--oai-orion";
const ASTRA_LARGE = "claude-astra--oai-astra-large";
const ASTRA_SMALL = "claude-astra--oai-astra-small";
const OPUS = "claude-opus-5-5";
const HAIKU = "claude-haiku-5-5";

/** The rows by their ids. */
const byId = (rows: ModelRow[]): Record<string, ModelRow> => Object.fromEntries(rows.map((r) => [r.id, r]));

const low = process.platform === "linux"
  ? Number(readFileSync("/proc/sys/net/ipv4/ip_local_port_range", "utf8").trim().split(/\s+/)[0])
  : 0;

// The shared allocator has no low pool on machines with a very wide ephemeral range.
test.skipIf(low <= 5000)("the running daemon and its heads use distinct ports outside the ephemeral pool", async () => {
  const response = await fetch(`http://127.0.0.1:${s.controlPort}/api/heads`, {
    headers: { authorization: `Bearer ${s.mgmtKey()}` },
  });
  expect(response.status).toBe(200);
  const { heads } = await response.json() as { heads: { port: number }[] };
  expect(heads.length).toBeGreaterThan(0);
  const ports = [s.controlPort, ...heads.map((head) => head.port)];
  expect(new Set(ports).size).toBe(ports.length);
  for (const port of ports) expect(port).toBeLessThan(low);
});

describe("df-models", () => {
  test("discovery lists the terminal picker's rows under their own names and labels: Claude's first, then the saved default, then the rest in the picker's order", async () => {
    const rows = await allModels(d.url, d.key);
    const picker = terminalPicker();
    expect(picker.map((p) => p.model)).toEqual([OPUS, HAIKU, ASTRA_LARGE, ASTRA_SMALL, DEFAULT]);
    const order = [OPUS, HAIKU, DEFAULT, ASTRA_LARGE, ASTRA_SMALL];
    expect(rows.map((r) => r.id)).toEqual(order);
    expect(rows.map((r) => r.display_name)).toEqual(order.map((id) => picker.find((p) => p.model === id)!.label));
  });

  test("a turn naming a row's id runs that row's model, and one naming the provider's own id for it still does", async () => {
    for (const [id, model, up] of [[ASTRA_LARGE, "gpt-astra-large", astra], [DEFAULT, "gpt-orion", orion]] as const) {
      for (const name of [id, id.replace("--oai-", "--gpt-")]) {
        const before = up.completions().length;
        const t = await doorTurn(d.url, { key: d.key, model: name, content: "hi" });
        expect([name, t.status]).toEqual([name, 200]);
        expect([name, up.completions()[before]?.body?.model]).toEqual([name, model]);
      }
    }
  });

  test("a session that starts on a row's id is on that row's head, so its tier aliases run there, and the Claude row's id runs Claude on the added account", async () => {
    const session = crypto.randomUUID();
    expect((await doorTurn(d.url, { key: d.key, model: ASTRA_LARGE, content: "hi", session })).status).toBe(200);
    const atAstra = astra.completions().length;
    expect((await doorTurn(d.url, { key: d.key, model: "haiku", content: "hi", session })).status).toBe(200);
    expect(astra.completions()[atAstra]?.body?.model).toBe("gpt-astra-small");
    const atAnthropic = anthropic.turns.length;
    expect((await doorTurn(d.url, { key: d.key, model: OPUS, content: "hi", session: crypto.randomUUID() })).status).toBe(200);
    expect(anthropic.turns[atAnthropic]?.body?.model).toBe("claude-opus-5-5");
    expect(JSON.stringify(anthropic.turns[atAnthropic]?.headers ?? {})).toContain("sk-ant-oat01-models-check");
  });

  test("each row says which provider serves it", async () => {
    const rows = byId(await allModels(d.url, d.key));
    for (const p of terminalPicker()) expect([p.model, rows[p.model]?.owned_by]).toEqual([p.model, p.provider]);
  });

  test("every row passes Desktop's filter: its id reads as Claude", async () => {
    for (const r of await allModels(d.url, d.key)) expect([r.id, desktopKeeps(r)]).toEqual([r.id, true]);
  });

  test("Claude's own models carry their tier and are its default, and no other model claims one", async () => {
    const said = (await allModels(d.url, d.key)).map((r) => [r.id, r.anthropic_family_tier, r.is_family_default]);
    expect(said).toEqual([[OPUS, "opus", true], [HAIKU, "haiku", true], ...[DEFAULT, ASTRA_LARGE, ASTRA_SMALL].map((id) => [id, undefined, undefined])]);
  });

  test("1M only where the model takes 1M; max_input_tokens is the model's own window", async () => {
    const said = (await allModels(d.url, d.key)).map((r) => [r.id, r.supports_1m, r.max_input_tokens]);
    expect(said).toEqual([[OPUS, false, 200_000], [HAIKU, false, 200_000], [DEFAULT, true, 1_048_576], [ASTRA_LARGE, false, 131_072], [ASTRA_SMALL, false, 131_072]]);
  });

  test("no two rows share a display name, so Desktop never folds two models into one row", async () => {
    const names = (await allModels(d.url, d.key)).map((r) => r.display_name);
    expect(new Set(names).size).toBe(names.length);
  });

  test("Desktop is given every row in one answer, and Claude Code's discovery pages by limit, has_more and last_id through every row once", async () => {
    const whole = await modelsPage(d.url, { key: d.key, limit: 2 });
    expect([whole.data.length, whole.has_more]).toEqual([terminalPicker().length, false]);
    const key = (await launch(s, "claude-astra")).sets.ANTHROPIC_AUTH_TOKEN!;
    const all = (await allModels(d.url, key)).map((r) => r.id);
    expect(all.length).toBeGreaterThan(2);
    const first = await modelsPage(d.url, { key, limit: 2 });
    expect([first.status, first.has_more, first.first_id, first.last_id]).toEqual([200, true, all[0]!, all[1]!]);
    expect(first.data.map((r) => r.id)).toEqual(all.slice(0, 2));
    expect((await allModels(d.url, key, 2)).map((r) => r.id)).toEqual(all);
  });

  test("the desktop key opens it as a Bearer or as x-api-key, never redirected", async () => {
    for (const scheme of ["bearer", "x-api-key"] as const) expect([scheme, (await modelsPage(d.url, { key: d.key, scheme })).status]).toEqual([scheme, 200]);
  });

  test("no key, a wrong key or the management key is refused in Anthropic's shape, naming splice desktop", async () => {
    for (const key of [undefined, "sk-wrong", s.mgmtKey()]) {
      const p = await modelsPage(d.url, { key });
      expect(p.status).toBe(400);
      expect(p.error?.type).toBe("invalid_request_error");
      expect(p.error?.message ?? "").toContain("Splice credentials expired or invalid");
    }
  });

  test("a head added to splice is listed at the next discovery, and every row it had keeps its id", async () => {
    const before = byId(await allModels(d.url, d.key));
    s.writeConfig(heads + mockHead({ key: "vega", command: "claude-vega", port: await freePort(), url: vega.url, model: "grok-vega" }));
    await s.restart();
    const rows = byId(await allModels(d.url, d.key));
    const added = Object.values(rows).filter((r) => r.owned_by === "vega");
    expect(added.map((r) => [r.display_name, desktopKeeps(r)])).toEqual([["Grok Vega", true]]);
    // Desktop keeps the model id in each conversation it stores, so a row's id is the same at every launch.
    expect(Object.keys(rows)).toEqual(expect.arrayContaining(Object.keys(before)));
  }, 240_000);
});
