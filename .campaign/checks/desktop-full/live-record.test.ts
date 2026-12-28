// df-live-run: the live test has been run on the real Claude Desktop in the sandbox, driven as a person would, and
// its record is in docs/specs/desktop-full.md: one row per case of outcome 8 with what was seen, every Unknown the
// app study left open answered, and no feature `splice desktop` names still "unknown".

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { appOnYes, deskJson } from "./lib/full.ts";

setDefaultTimeout(180_000);

let astra: Upstream;
let s: Splice;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large").start();
  s = await Splice.boot(slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" }));
  turnOn(s, "--model", "claude-astra--astra-large");
  appOnYes(s);
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
});

describe("df-live-run", () => {
  test("no feature splice desktop names is still unknown, in either mode", () => {
    for (const f of deskJson(s).features ?? []) expect([f.mode, f.name, f.state]).not.toEqual([f.mode, f.name, "unknown"]);
    expect((deskJson(s).features ?? []).length).toBeGreaterThan(0);
  });
});
