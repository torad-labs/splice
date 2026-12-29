// EVERY CONSOLE PAGE LOADS ITS SCRIPTS AND RUNS THEM, so no page is dead on arrival. The pages share one global scope:
// each loads api.js, the Night Deck kit's scripts and pilot.js as classic scripts before its own, so a top-level name
// declared in two of them is a SyntaxError that stops the later script before its first line, and the page never draws
// (the old kit's textOf beside the old Models page's own, c5203799a, Nov 2 2026: the page died while every file passed
// `node --check`). The pages are listed from the folder, so a page added later is covered the day it lands, and the
// folder holds the Night Deck pages and no other. Through the real pages in Chromium against
// a stub daemon that answers every read empty, the way nav-current.test.ts reads them.
import { expect, test } from "bun:test";
import { pages, servePages } from "./page-server.ts";

const site = servePages();

// AN ADDRESS NAMES ONLY THE PAGE'S OWN TOPICS. Settings' topic table inherits Object.prototype, so an address naming an
// inherited key once passed a plain lookup and opened a pane that drew what the lookup found: Object's native source for
// #constructor and #toString, "[object Object]" for #__proto__. The gate reads the table's own keys (review of PR 450,
// round 3; PR 453, rounds 1 and 2, which asked for the page to hold the whole class in place).
for (const [hash, drawn] of [["constructor", "native code"], ["toString", "native code"], ["__proto__", "[object Object]"]] as const) {
  test(`settings.html#${hash} opens no pane`, async () => {
    const page = await site.newPage({ viewport: { width: 1440, height: 1000 } });
    try {
      await page.goto(`${site.url}/settings.html#${hash}`, { waitUntil: "load" });
      expect(await page.locator("body").innerText()).not.toContain(drawn);
    } finally {
      await page.close();
    }
  }, 30_000);
}

/** The scripts every page loads before its own, which is deck-<page>.js. */
const KIT = ["api.js", "deck-lens.js", "deck.js", "deck-common.js", "pilot.js"];
/** What each page's own script draws once its empty answers are in, and the page's HTML does not hold. */
const DRAWN: Record<string, string> = {
  "accounts.html": "#starter .st-num",
  "activity.html": "#figs > *",
  "gateway.html": "#gwBody > *",
  "providers.html": '[data-part="add"] .pt-name',
  "server.html": "#srvBody > *",
  "sessions.html": '#board [data-lane="new"]',
  "settings.html": '[data-part="splice"] .pt-name',
  "teams.html": '#more [data-open="new"]',
};

for (const name of pages) {
  test(`${name} loads every script and runs it without an error`, async () => {
    const page = await site.newPage({ viewport: { width: 1440, height: 1000 } });
    try {
      const errors: string[] = [];
      page.on("pageerror", (err) => errors.push(err.message));
      const scripts: Record<string, number> = {};
      page.on("response", (answer) => {
        const path = new URL(answer.url()).pathname.slice(1);
        if (path.endsWith(".js")) scripts[path] = answer.status();
      });
      await page.goto(`${site.url}/${name}`, { waitUntil: "load" });
      expect(errors).toEqual([]);
      const own = `deck-${name.replace(".html", ".js")}`;
      expect([...KIT, own].filter((script) => !(script in scripts))).toEqual([]);
      expect(Object.entries(scripts).filter(([, status]) => status !== 200)).toEqual([]);
      const drawn = DRAWN[name];
      if (!drawn) throw new Error(`${name} is new: name in DRAWN what its own script draws`);
      await page.locator(drawn).first().waitFor({ timeout: 15_000 });
      expect(errors).toEqual([]);
    } finally {
      await page.close();
    }
  }, 30_000);
}
