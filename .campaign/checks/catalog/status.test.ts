// gw-status: `splice doctor` says, for every head the install still has, that custom heads are
// deprecated and will be removed in a coming release, what to type instead (`claude`, then `/model <selector>`), and
// how to retire it (`splice claude retire <command>`); `splice claude door` first only where `claude` is not on the
// Splice gateway. `splice status` shows what the gateway serves, and names no head.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { existsSync, lstatSync, rmSync } from "node:fs";
import { join } from "node:path";
import { toDoor } from "../door/lib/claude.ts";
import type { Splice } from "../server/lib/harness.ts";
import { type Catalog, bootCatalog } from "./lib/boot.ts";

setDefaultTimeout(240_000);

const HEADS = [
  { command: "claude-astra", selector: "claude-astra--oai-6-astra" },
  { command: "claude-borealis", selector: "claude-borealis--borealis-large" },
];
const DEPRECATED = /deprecated and will be removed in a coming release/i;

let catalog: Catalog;
let s: Splice;
let bin: string;

beforeAll(async () => {
  catalog = await bootCatalog();
  ({ s } = catalog);
  // A head the install still has: its command link splice laid in the install's bin folder. `splice install` lays
  // both heads' links in the home's .local/bin, as it does on a machine; no head is launched, so no head folder holds
  // a settings.json of splice's, and the link alone is what makes each head one the install still has.
  bin = join(s.home, ".local", "bin");
  expect(s.cli(["install"]).code).toBe(0);
  for (const h of HEADS) expect([h.command, lstatSync(join(bin, h.command)).isSymbolicLink()]).toEqual([h.command, true]);
}, 300_000);

afterAll(async () => {
  await catalog?.dispose();
});

/** The line of `verb`'s output that names `command`'s deprecation. */
async function lineOf(verb: "doctor", command: string): Promise<string> {
  const r = await s.gatewayReport(verb);
  const text = (r.out + r.err).replace(/\x1b\[[0-9;]*m/g, "");
  return text.split("\n").find((l) => l.includes(command) && DEPRECATED.test(l)) ?? "";
}

describe("gw-status", () => {
  test("on the gateway, doctor names every head as deprecated, with what to type and how to retire it, and status names none", async () => {
    toDoor(s);
    for (const h of HEADS) {
      const line = await lineOf("doctor", h.command);
      expect([h.command, line !== ""]).toEqual([h.command, true]);
      expect([h.command, line.includes(`/model ${h.selector}`)]).toEqual([h.command, true]);
      expect([h.command, line.includes(`splice claude retire ${h.command}`)]).toEqual([h.command, true]);
      expect([h.command, line.includes("splice claude door")]).toEqual([h.command, false]);
    }
    // status shows what the gateway serves instead
    const r = await s.gatewayReport("status");
    expect(r.code).toBe(0);
    for (const h of HEADS) expect(r.out + r.err).not.toContain(h.command);
  });


  test("a head whose command link is gone and whose folder holds no settings of splice's is not listed", async () => {
    toDoor(s);
    rmSync(join(bin, "claude-borealis"), { force: true });
    expect(existsSync(join(s.home, ".claude-borealis", "settings.json"))).toBe(false);
    expect(await lineOf("doctor", "claude-borealis")).toBe("");
    expect(await lineOf("doctor", "claude-astra")).not.toBe("");
    rmSync(join(bin, "claude-astra"), { force: true });
    for (const h of HEADS) expect([h.command, await lineOf("doctor", h.command)]).toEqual([h.command, ""]);
  });
});
