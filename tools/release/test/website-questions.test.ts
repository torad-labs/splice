// The questions band in a real browser, on the built site: a row that opens is read from its question down, clear of the
// page's fixed bars, and the page is as long afterwards as it was made.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import type { Browser, Page } from "@playwright/test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { launchBrowser } from "../../lib/browser.ts";

const BUILD = join(import.meta.dir, "../downloads/website/build.ts");
const root = mkdtempSync(join(tmpdir(), "splice-site-questions-"));
let browser: Browser;
let server: ReturnType<typeof Bun.serve>;

beforeAll(async () => {
  for (const film of ["splice-0.4.0.mp4", "splice-0.4.0.en.vtt"]) writeFileSync(join(root, film), "stand-in");
  const built = Bun.spawnSync([process.execPath, BUILD, join(root, "site"), "--media", root], { stderr: "pipe" });
  if (built.exitCode !== 0) throw new Error(built.stderr.toString());
  server = Bun.serve({ port: 0, fetch: (request) => {
    const path = new URL(request.url).pathname;
    return new Response(Bun.file(join(root, "site", path === "/" ? "index.html" : path)));
  } });
  browser = await launchBrowser();
}, 60_000);
afterAll(async () => {
  await browser?.close();
  server?.stop(true);
  rmSync(root, { recursive: true, force: true });
});

async function open(viewport: { width: number; height: number }, reducedMotion: "reduce" | "no-preference"): Promise<Page> {
  const context = await browser.newContext({ viewport, reducedMotion });
  const page = await context.newPage();
  await page.goto(server.url.toString());
  return page;
}

describe("a question that opens", () => {
  test("comes clear of both fixed bars when they cover it", async () => {
    const page = await open({ width: 1000, height: 1100 }, "reduce");
    // the first question 50 px from the top of the window, where the bars are over it, with room for its answer below
    await page.evaluate(`window.scrollBy(0, document.querySelector(".qa-q").getBoundingClientRect().top - 50)`);
    const at = () => page.evaluate<number>(`document.querySelector(".qa-q").getBoundingClientRect().top`);
    const bars = () => page.evaluate<number>(`Math.max(...[...document.querySelectorAll(".fr-bar, .fr-sub")].map((bar) => bar.getBoundingClientRect().bottom))`);
    await page.waitForFunction(`document.documentElement.classList.contains("pg-sub")`);
    expect(Math.abs((await at()) - 50)).toBeLessThan(2);
    expect(await bars()).toBeGreaterThan(100);
    await page.evaluate(`document.querySelector(".qa-q > summary").click()`);
    await page.waitForFunction(`document.querySelector(".qa-q").getBoundingClientRect().top > 60`, undefined, { timeout: 5_000 }).catch(() => undefined);
    // 16 px of air under the lower bar, give or take its hairline
    expect(Math.abs((await at()) - (await bars()) - 16)).toBeLessThan(2);
    await page.context().close();
  }, 30_000);

  test("leaves no blank room under the page when another opens right after it", async () => {
    const page = await open({ width: 1440, height: 2600 }, "no-preference");
    await page.evaluate(`document.querySelector(".qa-list").scrollIntoView({ block: "end", behavior: "instant" })`);
    const lent = await page.evaluate<string[]>(`new Promise((done) => {
      const lent = [];
      new MutationObserver(() => lent.push(document.body.style.paddingBottom)).observe(document.body, { attributes: true, attributeFilter: ["style"] });
      const rows = [...document.querySelectorAll(".qa-q")].slice(-2);
      rows[0].querySelector("summary").click();
      requestAnimationFrame(() => requestAnimationFrame(() => rows[1].querySelector("summary").click()));
      setTimeout(() => done(lent), 2000);
    })`);
    // both rows had to be lent room, or this shows nothing
    expect(lent.filter((room) => room !== "").length).toBeGreaterThanOrEqual(2);
    expect(await page.evaluate<string>(`document.body.style.paddingBottom`)).toBe("");
    await page.context().close();
  }, 30_000);
});
