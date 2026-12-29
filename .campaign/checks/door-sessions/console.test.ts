// door-session-console: on the Sessions page, a door session's row says it goes through a door, "door" for this
// machine's or "door on <machine>" for another's, never "Direct", which says a session goes around splice. A session
// splice cannot place says Unknown, and one that does go around splice says Direct. The rows are the ones
// `GET /api/sessions` answers (door-session-route).

import { afterAll, beforeAll, describe, test } from "bun:test";
import { type Browser, expect } from "@playwright/test";
import { type Daemon, WIDE, browser, daemon, open, session, world } from "../console-night-deck/lib/deck.ts";

const HERE = "dddd1111-0000-4000-8000-000000000001";
const THERE = "eeee2222-0000-4000-8000-000000000002";
const UNPLACED = "ffff3333-0000-4000-8000-000000000003";
const AROUND = "abcd4444-0000-4000-8000-000000000004";

const SESSIONS = {
  reading: true,
  sessions: [
    session(HERE, "door-here", "harbor", {
      head: "door", route: "door",
      door: { command: "claude", address: "http://127.0.0.1:3096/desktop", machine: null },
    }),
    session(THERE, "door-there", "harbor", {
      head: "door", route: "door",
      door: { command: "claude", address: "http://devbox.lan:3097/door", machine: "devbox.lan" },
    }),
    session(UNPLACED, "unplaced", "harbor", { head: "unknown head", route: "unknown" }),
    session(AROUND, "around", "harbor", { head: "unknown head", route: "direct" }),
  ],
};

let b: Browser;
let d: Daemon;
beforeAll(async () => {
  b = await browser();
  d = daemon(world({ "/api/sessions": SESSIONS }));
}, 30_000);
afterAll(async () => {
  await b?.close();
  d?.stop();
});

describe("door-session-console", () => {
  test("a session's row says where it goes: its door, on this machine or another, or around splice", async () => {
    for (const size of [undefined, WIDE]) {
      const o = await open(b, d, "sessions.html", size);
      try {
        await o.page.getByRole("button", { name: "Expand all" }).click();
        for (const [id, place] of [[HERE, "door"], [THERE, "door on devbox.lan"], [UNPLACED, "Unknown"], [AROUND, "Direct"]] as const) {
          const row = o.page.locator(`article[data-sid="${id}"]`);
          await expect(row.locator(".srow-chip").filter({ hasText: new RegExp(`^${place}$`) })).toBeVisible({ timeout: 10_000 });
        }
        for (const id of [HERE, THERE, UNPLACED]) await expect(o.page.locator(`article[data-sid="${id}"]`)).not.toContainText("Direct");
        expect(o.errors).toEqual([]);
      } finally {
        await o.close();
      }
    }
  }, 90_000);

  test("an open door session is not said to be outside splice", async () => {
    const o = await open(b, d, `sessions.html#${THERE}`);
    try {
      await expect(o.page.locator("#sub")).toContainText("No model yet", { timeout: 10_000 });
      await expect(o.page.locator("body")).toContainText("door on devbox.lan");
      await expect(o.page.locator("body")).not.toContainText("Not through Splice");
      expect(o.errors).toEqual([]);
    } finally {
      await o.close();
    }
  }, 90_000);
});
