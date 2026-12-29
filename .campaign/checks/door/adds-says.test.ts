// adds-says: what splice tells a person once `claude` on its head carries the other accounts' models. The launch of
// another provider's own command says the command is deprecated and what to type in `claude` to run its model, and a
// launch of `claude` on its head says the same with no model to name. `splice doctor` says which lane `claude` is on and
// calls neither deprecated. `splice claude door` says what moving costs a person on a Claude plan. (docs/specs/door-default.md,
// decisions 7 and 9.)

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { recipe, slottedHead } from "../desktop/lib/desktop.ts";
import { Provider } from "../harness/lib/capability.ts";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { claudeHead } from "./lib/adds.ts";
import { lane, toDoor } from "./lib/claude.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(120_000);

const ASTRA_BIG = "claude-astra--astra-large";
const DOOR_FIRST = "splice claude door";

let anthropic: Provider;
let astra: Upstream;
let alone: Upstream;
/** A machine whose `claude` is a head on the person's own Claude login. */
let s: Splice;
/** A machine with no head keyed `claude`, and `claude` not on the door. */
let bare: Splice;

beforeAll(async () => {
  anthropic = new Provider("anthropic").start();
  astra = new Upstream("astra", "astra-large").start();
  alone = new Upstream("astra", "astra-large").start();
  s = await Splice.boot(
    claudeHead({ port: await freePort(), url: anthropic.url }) +
      slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" }),
  );
  bare = await Splice.boot(
    slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: alone.url, big: "astra-large", small: "astra-small" }),
  );
}, 600_000);

afterAll(async () => {
  await s?.dispose();
  await bare?.dispose();
  anthropic?.stop();
  astra?.stop();
  alone?.stop();
});

/** The notice a launch of `command` carries for the shim to print, or "" when it carries none. */
async function notice(on: Splice, command: string): Promise<string> {
  return String(((await recipe(on, command)) as unknown as { warning?: string }).warning ?? "");
}

describe("adds-says", () => {
  test("the launch of another provider's command says it is deprecated and what to type in claude for its model", async () => {
    const said = await notice(s, "claude-astra");
    expect(said).toMatch(/deprecated/i);
    expect(said).toContain("/model");
    expect(said).toContain(ASTRA_BIG);
    expect(said).toContain("claude-splice");
    // claude is on its head here, so moving it to the door is the other way
    expect(said).toContain(DOOR_FIRST);
  });

  test("with no claude head, claude is on the door already, and the same notice names no move", async () => {
    const said = await notice(bare, "claude-astra");
    expect(said).toMatch(/deprecated/i);
    expect(said).toContain("/model");
    expect(said).toContain(ASTRA_BIG);
    expect(said).not.toContain(DOOR_FIRST);
  });

  test("a launch of claude on its head says the head is deprecated, naming no model of it", async () => {
    expect(lane(s).lane).toBe("head");
    const said = await notice(s, "claude");
    expect(said).toMatch(/deprecated/i);
    expect(said).toMatch(/type `\/model`$/);
  });

  test("splice doctor says claude is on its head, and does not say that lane is deprecated", () => {
    const r = s.cli(["doctor"]);
    const line = (r.out + r.err).split("\n").find((l) => /\bclaude\b[^\n]*\bhead\b/i.test(l)) ?? "";
    expect(line).not.toBe("");
    expect(line).not.toMatch(/deprecated/i);
  }, 240_000);

  test("splice claude says claude is on the person's own login, and how to reach the other accounts' models", () => {
    const r = s.cli(["claude"]);
    expect(r.code).toBe(0);
    expect(r.out).toContain("on your own Claude login");
    expect(r.out).toContain(DOOR_FIRST);
    expect(r.out).toContain(ASTRA_BIG);
    expect(r.out + r.err).not.toMatch(/deprecated/i);
  });

  test("splice claude door moves claude and says Claude's models stop running in it until a Claude account is added", async () => {
    const said = toDoor(s);
    expect(lane(s).lane).toBe("door");
    expect(said).toContain("Claude's models no longer run in claude");
    expect(said).toContain("add an account with `splice console`");
    // on the door lane too, a launch of claude carries no notice
    expect(await notice(s, "claude")).toBe("");
  });
});
