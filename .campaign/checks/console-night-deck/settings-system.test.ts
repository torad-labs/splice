// nd-settings-system: the system parts of the Settings machine open their glass with their own controls, in the
// names Settings uses: MCP servers, Storage's retention, and Splice itself with its version and its restarts.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { browser, daemon, lens, open, WIDE, world, type Daemon } from "./lib/deck.ts";

// Settings draws a setting only where the daemon reports it (GET /api/config's knobs)
const effective = { mcpIdleTimeoutMs: 900_000, historyRetentionDays: 14, keepTranscriptCopies: true, transcriptCopyDays: 30, traceRetentionDays: 3 };
const knobs = Object.fromEntries(Object.entries(effective).map(([k, v]) => [k, { value: v, scope: "default", disposition: "live", editable: true }]));
let b: Browser;
let d: Daemon;
beforeAll(async () => {
  b = await browser();
  d = daemon(world({
    "/api/config": { effective, layers: { defaults: {}, toml: {}, perHead: {}, file: {}, env: {}, runtime: {} }, knobs },
    // usage history draws the window GET /api/history resolves, not a setting of its own
    "/api/history": { window: { forever: false, days: 14 } },
  }));
}, 30_000);
afterAll(async () => { await b?.close(); d?.stop(); });

test("MCP servers, Storage and Splice open their own controls", async () => {
  for (const size of [undefined, WIDE]) {
    const o = await open(b, d, "settings.html", size);
    try {
      const parts: [string, string[]][] = [
        ["mcp", ["Server instances", "Stop idle servers after"]],
        ["storage", ["Usage history", "Full prompts", "Conversation backups"]],
        ["splice", ["9.8.7", "Restart now", "Restart when idle"]],
      ];
      for (const [part, words] of parts) {
        await o.page.locator(`[data-part="${part}"]`).click();
        const l = await lens(o.page);
        for (const w of words) await expect(l).toContainText(w);
        await o.page.keyboard.press("Escape");
        await expect(o.page.locator(".lens:not([hidden])")).toHaveCount(0, { timeout: 5_000 });
      }
      expect(o.errors).toEqual([]);
    } finally {
      await o.close();
    }
  }
}, 60_000);
