// df-app-on: `splice desktop on` sets up Claude (Splice), a Claude Desktop profile of splice's own with splice as its gateway
// provider, by writing one configuration into that profile's library and applying it. Nothing is pasted: the credential
// is a helper splice names, and no key is written. It leaves the person's own Claude Desktop alone. `splice desktop off`
// closes the door.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { statSync } from "node:fs";
import { isAbsolute } from "node:path";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { doorTurn, slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { applied, base, deskJson, gatewayTurn, libraryFiles, meta, runHelper, theirConfig, theirLibrary } from "./lib/full.ts";

setDefaultTimeout(180_000);

const ASTRA_BIG = "claude-astra--astra-large";

let astra: Upstream;
let s: Splice;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large").start();
  s = await Splice.boot(slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" }));
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
});

/** The desktop key the helper gives Desktop. */
function helperKey(): string {
  const h = runHelper(s);
  expect(h.code).toBe(0);
  return h.out;
}

describe("df-app-on", () => {
  test("it says what it set up, that the person's own Desktop is untouched and what to reopen, and applies its configuration", () => {
    const r = s.cli(["desktop", "on"]);
    expect(r.code, r.out + r.err).toBe(0);
    expect(r.out + r.err).toMatch(/your regular Claude Desktop stays untouched/);
    expect(r.out + r.err).toMatch(/Open Claude \(Splice\)/);
    const m = meta(s)!;
    expect(m.appliedId).toMatch(/^[a-f0-9-]{36}$/);
    expect(m.entries.filter((e) => e.id === m.appliedId)).toEqual([expect.objectContaining({ id: m.appliedId, name: "splice" })]);
  });

  test("the configuration makes splice's door Desktop's gateway, with discovery on and every model in the door listed", () => {
    const c = applied(s)!;
    expect(c.inferenceProvider).toBe("gateway");
    expect(base(s)).toMatch(/^http:\/\/127\.0\.0\.1:\d+\/door$/);
    expect(base(s)).toBe(deskJson(s).door);
    expect(c.modelDiscoveryEnabled).toBe(true);
    expect((c.inferenceModels as { name: string }[]).map((m) => m.name)).toEqual(deskJson(s).models.map((m) => m.model));
    expect(c.autoModeEnabled).toBe(true);
    expect(c.inferenceGatewayAutoModeServerChecks).toBe(false);
  });

  test("the credential is a helper Desktop runs, an absolute path to an executable file, and no key is in the library", () => {
    const c = applied(s)!;
    expect(typeof c.inferenceCredentialHelper).toBe("string");
    const helper = c.inferenceCredentialHelper as string;
    expect(isAbsolute(helper)).toBe(true);
    expect(statSync(helper).isFile()).toBe(true);
    expect(statSync(helper).mode & 0o111).not.toBe(0);
    expect(c.inferenceGatewayApiKey).toBeUndefined();
    const key = helperKey();
    expect(key.length).toBeGreaterThan(16);
    for (const [name, text] of Object.entries(libraryFiles(s))) expect([name, text.includes(key)]).toEqual([name, false]);
  });

  test("a turn sent as Desktop's Code tab sends it, with the helper's key, runs on the head", async () => {
    for (const scheme of ["bearer", "x-api-key"] as const) {
      const t = await gatewayTurn(s, { key: helperKey(), scheme, model: ASTRA_BIG, session: crypto.randomUUID() });
      expect([scheme, t.status, t.reply]).toEqual([scheme, 200, astra.reply()]);
    }
  });

  test("on again keeps one configuration of splice's", () => {
    turnOn(s);
    const m = meta(s)!;
    expect(m.entries.filter((e) => e.name === "splice").length).toBe(1);
    expect(Object.keys(libraryFiles(s)).filter((n) => n !== "_meta.json").length).toBe(1);
  });

  test("off closes the door", async () => {
    const key = helperKey();
    expect(s.cli(["desktop", "off"]).code).toBe(0);
    const t = await doorTurn(deskJson(s).door, { key, model: ASTRA_BIG, session: crypto.randomUUID() });
    expect(t.status).toBe(400);
    expect(t.error?.type).toBe("invalid_request_error");
    expect(t.error?.message).toContain("the door is off; `splice desktop on`");
    expect(deskJson(s).on).toBe(false);
  });

  test("a configuration applied in the person's own Desktop is kept byte for byte by on and off", () => {
    theirConfig(s);
    const theirs = libraryFiles(s, theirLibrary(s));
    turnOn(s, "--model", ASTRA_BIG);
    expect(libraryFiles(s, theirLibrary(s))).toEqual(theirs);
    expect(s.cli(["desktop", "off"]).code).toBe(0);
    expect(libraryFiles(s, theirLibrary(s))).toEqual(theirs);
  });
});
