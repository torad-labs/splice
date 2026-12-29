// door-session-relaunch: a running session started on the door is relaunched as a head's session is, on the command
// it was started with: a relaunch is never refused because the session "runs on no splice command". Here no terminal
// holds either session, so neither can be ended and started again; each is refused for that, by name, as a head's is.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { type Splice, until } from "../server/lib/harness.ts";
import { type Started, row, start } from "./lib/launch.ts";
import { Machines } from "./lib/machines.ts";

setDefaultTimeout(300_000);

let machines: Machines;
let s: Splice;
let n: Splice;
let started: Started[];

beforeAll(async () => {
  machines = await Machines.boot();
  ({ s, n, started } = machines);
}, 600_000);

afterAll(async () => {
  await machines?.dispose();
});

/** The answer to relaunching the session `x`, once `on` lists it as a door session. */
async function relaunch(on: Splice, x: Started): Promise<{ status: number; error: string; reason?: string }> {
  await until("the session is listed as a door session", async () => (await row(on, x.session))?.route === "door");
  const r = await on.api(`/api/sessions/${x.session}/relaunch`, { method: "POST" });
  const body = (await r.json()) as { error?: string; reason?: string };
  return { status: r.status, error: body.error ?? "", reason: body.reason };
}

describe("door-session-relaunch", () => {
  test("a session on this machine's door is relaunched on its command, not refused for having none", async () => {
    const x = await start(s, "claude");
    started.push(x);
    const a = await relaunch(s, x);
    expect(a.reason).not.toBe("head_unknown");
    expect(a.error).not.toContain("runs on no splice command");
    expect(a.error).toMatch(/\bclaude\b/);
  });

  test("a session on another machine's door is relaunched on its command here", async () => {
    const x = await start(n, "claude");
    started.push(x);
    const a = await relaunch(n, x);
    expect(a.reason).not.toBe("head_unknown");
    expect(a.error).not.toContain("runs on no splice command");
    expect(a.error).toMatch(/\bclaude\b/);
  });
});
