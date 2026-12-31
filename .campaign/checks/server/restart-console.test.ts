// restart-at-once, console-restart-press: the console's Restart now says what a restart does now. On a daemon that
// hands over (GET /api/daemon/restart's `hands_over`), a request answering on a command that hands over (GET
// /api/heads' `hands_over`) is not cut, so the press restarts at once and the row says answers in progress finish. A
// request on a command that stops whole is still cut, so the press asks first, counting that one alone. A daemon that
// does not hand over asks with every running request. Through the real Settings page against a stub daemon.

import { expect, test } from "bun:test";
import { type Locator, type Page, expect as see } from "@playwright/test";
import { UPGRADE, browserBeside, unscripted } from "./lib/console-stub.ts";

let inflight = { alpha: 0, beta: 0 };
let handsOver = true;
let draining = 0;
const restarts: string[] = [];

const server = Bun.serve({
  port: 0,
  async fetch(req) {
    const url = new URL(req.url), path = url.pathname;
    if (path === "/api/daemon/restart") {
      if (req.method === "POST") {
        restarts.push(url.search);
        draining = 1;
        return Response.json({ status: "draining", hands_over: handsOver }, { status: 202 });
      }
      return Response.json({ status: draining-- > 0 ? "draining" : "idle", drain_ms: 45_000, hands_over: handsOver });
    }
    if (path === "/api/heads") {
      return Response.json({ heads: [
        { key: "alpha", label: "alpha", hands_over: true, gate: { inflight: inflight.alpha } },
        { key: "beta", label: "beta", hands_over: false, gate: { inflight: inflight.beta } },
      ] });
    }
    if (path === "/api/upgrade") return Response.json(UPGRADE);
    if (path === "/api/upgrade/run") return Response.json({ run: null });
    return unscripted(path);
  },
});

const browser = browserBeside(server);

/** Settings' Splice glass, open, on a daemon that [hands] over, with [running] requests on each command. */
async function restartRow(hands: boolean, running: typeof inflight): Promise<{ page: Page; row: Locator }> {
  handsOver = hands;
  inflight = running;
  draining = 0;
  restarts.length = 0;
  const page = await browser().newPage({ viewport: { width: 1440, height: 900 } });
  await page.goto(`http://127.0.0.1:${server.port}/settings.html`);
  await page.locator('[data-part="splice"]').click();
  const row = page.locator('.lens:not([hidden]) [data-item="restart"]');
  await see(row).toContainText(`${running.alpha + running.beta} running`, { timeout: 15_000 });
  return { page, row };
}

test("an answer arriving on a command that hands over does not arm the press: it restarts at once and says answers finish", async () => {
  const { page, row } = await restartRow(true, { alpha: 1, beta: 0 });
  try {
    await see(row).toContainText("Answers in progress finish");
    await row.getByRole("button", { name: "Restart now" }).click();
    await see.poll(() => restarts, { timeout: 10_000 }).toEqual([""]);
    await see(row.locator(".lr-ask")).toHaveCount(0);
    await see(row.locator(".sv")).toContainText("Back", { timeout: 10_000 });
  } finally {
    await page.close();
  }
}, 60_000);

test("a request on a command that stops whole still asks first, counting that one alone", async () => {
  const { page, row } = await restartRow(true, { alpha: 1, beta: 1 });
  try {
    await see(row).not.toContainText("Answers in progress finish");
    await row.getByRole("button", { name: "Restart now" }).click();
    await see(row.locator(".lr-ask")).toContainText("Restarting will interrupt 1 request.");
    expect(restarts).toEqual([]);
    await row.locator(".lr-ask").getByRole("button", { name: "Restart now" }).click();
    await see.poll(() => restarts, { timeout: 10_000 }).toEqual([""]);
  } finally {
    await page.close();
  }
}, 60_000);

test("a daemon that does not hand over asks with every running request, and on the yes restarts at once", async () => {
  const { page, row } = await restartRow(false, { alpha: 1, beta: 1 });
  try {
    await row.getByRole("button", { name: "Restart now" }).click();
    await see(row.locator(".lr-ask")).toContainText("Restarting will interrupt 2 requests.");
    expect(restarts).toEqual([]);
    await row.locator(".lr-ask").getByRole("button", { name: "Restart now" }).click();
    await see.poll(() => restarts, { timeout: 10_000 }).toEqual(["?now=1"]);
  } finally {
    await page.close();
  }
}, 60_000);
