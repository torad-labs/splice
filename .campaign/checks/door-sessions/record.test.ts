// door-launch-record: `claude` started on this machine's door starts without the
// warning that its launch could not be recorded, and splice keeps that launch's record: the command it was started as,
// and the door's address its Claude Code sends its turns to. A head's command is recorded as it always was.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { gatewayMode, lane } from "../door/lib/claude.ts";
import type { Splice } from "../server/lib/harness.ts";
import { NOT_RECORDED, type Started, address, launchRecord, start } from "./lib/launch.ts";
import { Machines } from "./lib/machines.ts";

setDefaultTimeout(300_000);

let machines: Machines;
let s: Splice;
let started: Started[];

beforeAll(async () => {
  machines = await Machines.boot();
  ({ s, started } = machines);
}, 600_000);

afterAll(async () => {
  await machines?.dispose();
});

describe("door-launch-record", () => {
  test("claude on this machine's door starts without the warning, and its launch is recorded at the door", async () => {
    const x = await start(s, "claude");
    started.push(x);
    expect(gatewayMode(x.env)).toBe(true);
    expect(address(x)).toBe(lane(s).door!);
    expect(x.said()).not.toContain(NOT_RECORDED);
    const r = launchRecord(s, x.pid);
    expect(r).not.toBeNull();
    expect([r?.head, r?.baseUrl, r?.kind]).toEqual(["claude", lane(s).door!, "session"]);
  });

  test("a head's own command is recorded as before, at its head", async () => {
    const x = await start(s, "claude-astra");
    started.push(x);
    expect(x.said()).not.toContain(NOT_RECORDED);
    const r = launchRecord(s, x.pid);
    expect([r?.head, r?.baseUrl, r?.kind]).toEqual(["astra", address(x), "session"]);
  });
});
