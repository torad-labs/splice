// desktop-terminal: with Desktop on, the terminal is as it was. A head started from a shell that carries the door's
// variables, as a shell inside a Code tab session does, still runs on its head with the terminal's own key, and splice
// writes nothing in the `claude` command's folder. (Rewritten for 0.6.1, when the door left the settings file.)

import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { under } from "../door/lib/claude.ts";
import { Splice, freePort, until } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { ask, launch } from "../speed/lib/session.ts";
import { type Door, type Recipe, doorTurn, recipe, rotateKey, rows, slottedHead, turnOn } from "./lib/desktop.ts";

/** Claude Code's provider switches and what goes with them: any of these reaching a session sends it past its head. */
const SWITCHES = [
  "CLAUDE_CODE_USE_BEDROCK",
  "CLAUDE_CODE_USE_MANTLE",
  "CLAUDE_CODE_USE_VERTEX",
  "CLAUDE_CODE_USE_FOUNDRY",
  "ANTHROPIC_BEDROCK_BASE_URL",
  "ANTHROPIC_BEDROCK_MANTLE_BASE_URL",
  "AWS_BEARER_TOKEN_BEDROCK",
];

let astra: Upstream;
let s: Splice;
let d: Door;
let initial: Recipe;
const peerName = `cc-${process.pid}`;
let helper: string;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large").start();
  s = await Splice.boot(slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small" }));
  d = turnOn(s);
  initial = await recipe(s, "claude-astra");
  // The launch registers this Bun PID. Its return helper publishes helper.json after its key.
  // Without observing startup, the cleanup check can see an empty directory before the key arrives.
  helper = join(s.state, "peers", peerName, "helper.json");
  await until("the launch peer publishes its return socket", () => existsSync(helper), 30_000);
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
});

describe("desktop-terminal", () => {
  test("a launch's recipe unsets Claude Code's provider switches, and its key is the terminal's, not Desktop's", async () => {
    const r = initial;
    for (const name of SWITCHES) expect([name, r.unset.includes(name)]).toEqual([name, true]);
    for (const name of SWITCHES) expect([name, name in r.env]).toEqual([name, false]);
    expect(r.env.ANTHROPIC_AUTH_TOKEN ?? "").not.toBe("");
    expect(r.env.ANTHROPIC_AUTH_TOKEN).not.toBe(d.key);
  });

  test("a head started from a shell inside a Code tab session runs on its head as a terminal session, not as Desktop's", async () => {
    // the shell of a Code tab session carries the door's address and key, as splice's launcher starts Claude Code with them
    const desktops = { ANTHROPIC_BASE_URL: d.url, CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST: "1", CLAUDE_CODE_HOST_AUTH_ENV_VAR: "ANTHROPIC_AUTH_TOKEN" };
    const shell = s.cli(["desktop", "launch", "sh", "-c", 'printf %s "$ANTHROPIC_AUTH_TOKEN"'], undefined, desktops);
    expect(shell.out).toBe(d.key);
    const carried: Record<string, string> = { ...desktops, ANTHROPIC_AUTH_TOKEN: shell.out };
    const saved = Object.fromEntries(Object.keys(carried).map((k) => [k, process.env[k]]));
    Object.assign(process.env, carried);
    try {
      const l = await launch(s, "claude-astra");
      for (const name of SWITCHES) expect([name, l.env[name]]).toEqual([name, undefined]);
      expect(l.env.ANTHROPIC_AUTH_TOKEN).not.toBe(d.key);
      expect(l.dir).not.toBe(join(s.home, ".claude"));
      const session = crypto.randomUUID();
      const before = astra.completions().length;
      expect((await ask(l, session, "from a shell in the Code tab")).status).toBe(200);
      expect(astra.completions().length).toBe(before + 1);
      let found = await rows(s, "astra", session);
      await until("the head's row of the session", async () => (found = await rows(s, "astra", session)).length > 0);
      expect(found[0]!.door).toBe("terminal");
    } finally {
      for (const [k, v] of Object.entries(saved)) {
        if (v === undefined) delete process.env[k];
        else process.env[k] = v;
      }
    }
  });

  test("a head with a config folder of its own carries nothing of the door in its settings", async () => {
    const l = await launch(s, "claude-astra");
    const env = (l.settings.env ?? {}) as Record<string, string>;
    for (const name of SWITCHES) expect([name, env[name]]).toEqual([name, undefined]);
    expect(JSON.stringify(l.settings)).not.toContain(d.key);
  });

  test("splice writes nothing in the claude command's folder", async () => {
    expect((await doorTurn(d.url, { key: d.key, model: d.model, session: crypto.randomUUID() })).status).toBe(200);
    await launch(s, "claude-astra");
    rotateKey(s);
    expect(existsSync(helper)).toBe(true);
    const revoked = await s.api(`/api/peers/${peerName}`, { method: "DELETE" });
    expect(revoked.status).toBe(200);
    expect(((await revoked.json()) as { revoked: string }).revoked).toBe(peerName);
    await until("the launched peer finishes retiring", () => !existsSync(helper));
    expect(under(join(s.home, ".claude"))).toEqual([]);
    expect(s.cli(["desktop", "off"]).code).toBe(0);
    expect(under(join(s.home, ".claude"))).toEqual([]);
  });
});
