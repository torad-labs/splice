// door-session-route: a session started on the door reads as a door session in `GET /api/sessions`, in
// `splice sessions` and in `splice sessions --json`, with the model splice served it, and never as "unknown head": on
// this machine's door. A turn it runs through the door leaves it a door session. A session splice never
// launched reads as it always did.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { doorTurn } from "../desktop/lib/desktop.ts";
import { lane } from "../door/lib/claude.ts";
import { plain } from "../harness/lib/held.ts";
import { type Splice, json, until } from "../server/lib/harness.ts";
import { type Row, type Started, address, row, start } from "./lib/launch.ts";
import { Machines } from "./lib/machines.ts";

setDefaultTimeout(300_000);

let machines: Machines;
let s: Splice;
let started: Started[];
let local: Started;

beforeAll(async () => {
  machines = await Machines.boot();
  ({ s, started } = machines);
  local = await start(s, "claude");
  started.push(local);
}, 600_000);

afterAll(async () => {
  await machines?.dispose();
});

/** The session's row, once the list holds it. */
async function listed(on: Splice, session: string): Promise<Row> {
  let r: Row | null = null;
  await until("the session is listed", async () => (r = await row(on, session)) !== null);
  return r!;
}

/** `splice sessions` on `on`, the line of the session whose pid is `pid`. */
function line(on: Splice, pid: number): string {
  const r = on.cli(["sessions"]);
  expect(r.code).toBe(0);
  return plain(r.out).split("\n").find((l) => l.includes(`pid ${pid}`)) ?? "";
}

/** `splice sessions --json` on `on`, the session's entry. */
function entry(on: Splice, session: string): Record<string, unknown> | undefined {
  const r = on.cli(["sessions", "--json"]);
  expect(r.code).toBe(0);
  return json<{ sessions: Record<string, unknown>[] }>(r).sessions.find((e) => e.sessionId === session);
}

describe("door-session-route", () => {
  test("a session on this machine's door reads as a door session, before and after a turn", async () => {
    const door = lane(s).door!;
    expect(address(local)).toBe(door);
    const before = await listed(s, local.session);
    expect([before.route, before.head]).toEqual(["door", "door"]);
    expect(before.door).toEqual({ command: "claude", address: door, machine: null });

    const t = await doorTurn(door, { key: local.env.AWS_BEARER_TOKEN_BEDROCK ?? local.env.ANTHROPIC_AUTH_TOKEN, model: "claude-astra--astra-large", session: local.session });
    expect(t.status).toBe(200);
    // the turn names the head that ran it; the session is still the door's, on the model splice served it
    await until("the turn is counted", async () => (await row(s, local.session))?.served_model === "astra-large");
    const after = (await row(s, local.session))!;
    expect([after.route, after.head]).toEqual(["door", "door"]);
    expect(after.door).toEqual({ command: "claude", address: door, machine: null });
  });

  test("splice sessions and splice sessions --json say the same of it", async () => {
    const said = line(s, local.pid);
    expect(said).toContain("door");
    expect(said).not.toContain("unknown head");
    const e = entry(s, local.session);
    expect(e?.route).toBe("door");
    expect(e?.door).toEqual({ command: "claude", address: lane(s).door!, machine: null });
  });

  test("a session splice never launched reads as it always did", async () => {
    const x = await start(s, "claude", true);
    started.push(x);
    const r = await listed(s, x.session);
    expect([r.route, r.head]).toEqual(["direct", "unknown head"]);
    expect(r.door ?? null).toBeNull();
  });
});
