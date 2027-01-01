// heads-deprecated: a head's command keeps working, and whoever starts a session through one is told it is going
// away and what replaces it: on the launch itself, and in `splice doctor`, which says `splice claude door` comes first
// while `claude` is on its head. `splice status` shows what the gateway serves and names no head. A `claude` on the door
// carries no such notice. (docs/specs/door-default.md, decision 7.)

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { clientHead, recipe, slottedHead } from "../desktop/lib/desktop.ts";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { ask, launch } from "../speed/lib/session.ts";
import { lane, toDoor } from "./lib/claude.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(120_000);

const MOVE = "splice claude door";

let astra: Upstream;
let anthropic: Upstream;
let s: Splice;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large").start();
  anthropic = new Upstream("anthropic", "claude-opus-5-5").start();
  s = await Splice.boot(
    slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" }) +
      clientHead({ key: "claude", command: "claude", port: await freePort(), url: anthropic.url }),
  );
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
  anthropic?.stop();
});

/** The notice a launch of `command` carries for the shim to print, or "" when it carries none. */
async function notice(command: string): Promise<string> {
  return String((await recipe(s, command) as unknown as { warning?: string }).warning ?? "");
}

describe("heads-deprecated", () => {
  test("the head still launches and answers", async () => {
    const l = await launch(s, "claude-astra");
    const before = astra.completions().length;
    expect((await ask(l, crypto.randomUUID(), "heads-deprecated")).status).toBe(200);
    expect(astra.completions().length).toBe(before + 1);
  });

  test("while claude is on its head, splice doctor says a head is deprecated and how to move, and status names no head", async () => {
    expect(lane(s).lane).toBe("head");
    const doctor = await s.gatewayReport("doctor");
    const said = (doctor.out + doctor.err).split("\n").filter((l) => l.includes("claude-astra") && /deprecated/i.test(l));
    expect(said.join("\n")).toContain(MOVE);
    const status = await s.gatewayReport("status");
    expect(status.code).toBe(0);
    expect(status.out + status.err).not.toContain("claude-astra");
  }, 240_000);

  test("on the door, splice status says to start claude, and its launch carries no such notice", async () => {
    toDoor(s);
    const r = await s.gatewayReport("status");
    expect((r.out + r.err).replace(/\x1b\[[0-9;]*m/g, "")).toMatch(/start\s+`claude`, then \/model/);
    expect(r.out + r.err).not.toContain(MOVE);
    expect(await notice("claude")).not.toMatch(/deprecated/i);
    // a head's own command still says it
    expect(await notice("claude-astra")).toMatch(/deprecated/i);
  }, 120_000);
});
