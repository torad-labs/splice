// EVERY CONSOLE PAGE LOADS ITS SCRIPTS AND RUNS THEM, so no page is dead on arrival. The pages share one global scope:
// each loads api.js, the Night Deck kit's scripts and pilot.js as classic scripts before its own, so a top-level name
// declared in two of them is a SyntaxError that stops the later script before its first line, and the page never draws
// (the old kit's textOf beside the old Models page's own, c5203799a, Nov 2 2026: the page died while every file passed
// `node --check`). The pages are listed from the folder, so a page added later is covered the day it lands, and the
// folder holds the six Night Deck pages and no other. Through the real pages in Chromium against
// a stub daemon that answers every read empty, the way nav-current.test.ts reads them.
import { afterAll, beforeAll, expect, test } from "bun:test";
import { chromium, type Browser } from "@playwright/test";
import { existsSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../gate/src/lib/repo.ts";

const consoleDir = join(layout().repoRoot, "app/src/main/resources/console");
const pages = readdirSync(consoleDir).filter((name) => name.endsWith(".html")).sort();
const server = Bun.serve({
  port: 0,
  fetch(req) {
    const path = new URL(req.url).pathname;
    if (path.startsWith("/api/")) return Response.json({});
    const file = join(consoleDir, path.slice(1));
    return path !== "/" && existsSync(file) && file.startsWith(consoleDir) ? new Response(Bun.file(file)) : new Response("no", { status: 404 });
  },
});

let browser: Browser;
beforeAll(async () => {
  browser = await chromium.launch({ executablePath: process.env.SCREEN_REVIEW_BROWSER || undefined, args: ["--no-sandbox"] });
}, 20_000);
afterAll(async () => {
  await browser.close();
  server.stop(true);
});

test("the console folder holds the eight Night Deck pages and no other", () => {
  expect(pages).toEqual(["accounts.html", "activity.html", "gateway.html", "providers.html", "server.html", "sessions.html", "settings.html", "teams.html"]);
});

// AN ADDRESS NAMES ONLY THE PAGE'S OWN TOPICS. Settings' topic table inherits Object.prototype, so an address naming an
// inherited key once passed a plain lookup and opened a pane that drew what the lookup found: Object's native source for
// #constructor and #toString, "[object Object]" for #__proto__. The gate reads the table's own keys (review of PR 450,
// round 3; PR 453, rounds 1 and 2, which asked for the page to hold the whole class in place).
for (const [hash, drawn] of [["constructor", "native code"], ["toString", "native code"], ["__proto__", "[object Object]"]] as const) {
  test(`settings.html#${hash} opens no pane`, async () => {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
    try {
      await page.goto(`http://127.0.0.1:${server.port}/settings.html#${hash}`, { waitUntil: "load" });
      expect(await page.locator("body").innerText()).not.toContain(drawn);
    } finally {
      await page.close();
    }
  }, 30_000);
}

for (const name of pages) {
  test(`${name} loads every script and runs it without an error`, async () => {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
    try {
      const errors: string[] = [];
      page.on("pageerror", (err) => errors.push(err.message));
      await page.goto(`http://127.0.0.1:${server.port}/${name}`, { waitUntil: "load" });
      expect(errors).toEqual([]);
    } finally {
      await page.close();
    }
  }, 30_000);
}
