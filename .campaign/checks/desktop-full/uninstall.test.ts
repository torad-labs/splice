// df-uninstall: `splice uninstall` of the whole of splice takes Claude (Splice)'s configuration away, as it already takes
// away the units and logins splice laid, and leaves the person's own Claude Desktop as it was. Retiring one head leaves
// both alone.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { applied, libraryFiles, theirConfig, theirLibrary } from "./lib/full.ts";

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

describe("df-uninstall", () => {
  test("retiring one head leaves splice's configuration applied in Desktop", () => {
    expect(s.cli(["install"]).code).toBe(0);
    turnOn(s, "--model", ASTRA_BIG);
    const before = libraryFiles(s);
    const r = s.cli(["claude", "retire", "claude-astra"]);
    expect(r.code, r.out + r.err).toBe(0);
    expect(libraryFiles(s)).toEqual(before);
    expect(applied(s)?.inferenceProvider).toBe("gateway");
  });

  test("uninstalling splice takes Claude (Splice)'s configuration away and leaves the person's own Desktop as it was", () => {
    theirConfig(s);
    const theirs = libraryFiles(s, theirLibrary(s));
    turnOn(s, "--model", ASTRA_BIG);
    expect(applied(s)?.inferenceProvider).toBe("gateway");
    const r = s.cli(["uninstall"]);
    expect(r.out + r.err).toMatch(/Claude Desktop|Claude \(Splice\)/);
    expect(applied(s)).toBeNull();
    expect(libraryFiles(s, theirLibrary(s))).toEqual(theirs);
  });
});
