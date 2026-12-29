// What a visitor sees and presses on the built site, in a real browser: the film's words, a copy the browser refuses, the
// accounts rotation, the apps' choices, the dot on the trust band's wire, and the fonts of the link preview.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import type { Browser, Page } from "@playwright/test";
import { cpSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { launchBrowser } from "../../lib/browser.ts";

const BUILD = join(import.meta.dir, "../downloads/website/build.ts");
const CARD = join(import.meta.dir, "../downloads/website/social-card.html");
const BRAND = join(import.meta.dir, "../../../app/src/main/resources/console/brand");
const root = mkdtempSync(join(tmpdir(), "splice-site-page-"));
const WORDS = "What the film says";
let browser: Browser;
let server: ReturnType<typeof Bun.serve>;

/** A minute of silence a video element plays: the browser goes by what a file holds, not by its name. */
function silence(): Buffer {
  const bytes = 60 * 8_000;
  const wav = Buffer.alloc(44 + bytes, 0x80);
  wav.write("RIFF", 0);
  wav.writeUInt32LE(36 + bytes, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20); // PCM
  wav.writeUInt16LE(1, 22); // one channel
  wav.writeUInt32LE(8_000, 24);
  wav.writeUInt32LE(8_000, 28);
  wav.writeUInt16LE(1, 32);
  wav.writeUInt16LE(8, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(bytes, 40);
  return wav;
}

beforeAll(async () => {
  writeFileSync(join(root, "splice-0.4.0.mp4"), silence());
  writeFileSync(join(root, "splice-0.4.0.en.vtt"), `WEBVTT\n\n00:00.000 --> 01:00.000\n${WORDS}\n`);
  const built = Bun.spawnSync([process.execPath, BUILD, join(root, "site"), "--media", root], { stderr: "pipe" });
  if (built.exitCode !== 0) throw new Error(built.stderr.toString());
  cpSync(CARD, join(root, "site/social-card.html"));
  cpSync(BRAND, join(root, "site/console/brand"), { recursive: true });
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

async function open(options: { width?: number; height?: number; reducedMotion?: "reduce" | "no-preference"; path?: string } = {}): Promise<Page> {
  const { width = 1440, height = 900, reducedMotion = "no-preference", path = "/" } = options;
  const page = await (await browser.newContext({ viewport: { width, height }, reducedMotion })).newPage();
  await page.goto(new URL(path, server.url).toString());
  return page;
}

describe("the film's words", () => {
  test("come back when the film is closed and opened again in the middle of them, unless captions are off", async () => {
    const page = await open();
    const words = page.locator(".fr-cue");
    const close = page.locator("[data-film-close]");
    const watch = page.locator(".fr-actions [data-film]");
    const says = (text: string) => page.waitForFunction(`document.querySelector(".fr-cue").textContent === ${JSON.stringify(text)}`, undefined, { timeout: 10_000 });
    await watch.click();
    await says(WORDS);
    await close.click();
    await says("");
    await watch.click();
    await says(WORDS);
    await close.click();
    await page.evaluate(`document.querySelector("#fr-film video").textTracks[0].mode = "disabled"`);
    await watch.click();
    await page.waitForFunction(`!document.querySelector("#fr-film video").paused`);
    expect(await words.textContent()).toBe("");
    await page.context().close();
  }, 60_000);
});

describe("a copy button", () => {
  test("selects the command beside it when the browser refuses the clipboard, and still copies when it may", async () => {
    const page = await open();
    const session = await browser.newBrowserCDPSession();
    const { targetInfo } = await (await page.context().newCDPSession(page)).send("Target.getTargetInfo");
    const clipboard = (setting: "denied" | "granted") =>
      session.send("Browser.setPermission", { permission: { name: "clipboard-write" }, setting, origin: server.url.origin, browserContextId: targetInfo.browserContextId });
    await clipboard("denied");
    const install = page.locator("#install [data-copy]");
    await install.click();
    await page.waitForFunction(`document.querySelector("#install [data-copied-label]").textContent === "Selected"`, undefined, { timeout: 5_000 });
    expect(await page.evaluate<string>("getSelection().getRangeAt(0).toString()")).toBe("curl -fsSL https://splice.torad.ai/download/install.sh | bash");
    // every other copy button finds the command beside it too
    const missed = await page.evaluate<string[]>(`(async () => {
      const missed = [];
      for (const b of document.querySelectorAll("[data-copy]")) {
        getSelection().removeAllRanges();
        b.click();
        await new Promise((r) => setTimeout(r, 100));
        if (!getSelection().rangeCount || getSelection().getRangeAt(0).toString() !== b.dataset.copy) missed.push(b.dataset.copy);
      }
      return missed;
    })()`);
    expect(missed).toEqual([]);
    await page.waitForFunction(`!document.querySelector(".is-copied")`);
    await clipboard("granted");
    await install.click();
    await page.waitForFunction(`document.querySelector("#install [data-copied-label]").textContent === "Copied"`, undefined, { timeout: 5_000 });
    await page.context().close();
  }, 60_000);
});

describe("the accounts band's rotation", () => {
  test("plays when its view is opened, not while another view stands in front of it", async () => {
    const page = await open({ height: 2400 });
    await page.locator("#accounts").evaluate((el) => el.scrollIntoView({ behavior: "instant" }));
    await page.waitForFunction(`document.querySelector(".ac-in").classList.contains("is-seen")`);
    await page.waitForTimeout(1_500);
    const { seen, tall, rail } = await page.evaluate<{ seen: string[]; tall: number[]; rail: number[] }>(`new Promise((done) => {
      const seen = [], tall = [], rail = [];
      const from = performance.now(), until = from + 3000;
      const look = () => {
        const now = [...document.querySelectorAll("[data-rotate] > .card")].map((c) => (c.classList.contains("held") ? "at its limit" : c.classList.contains("serving") ? "serving" : "waiting")).join(", ");
        const line = document.querySelector("[data-rotate]");
        if (seen.at(-1) !== now) { seen.push(now); rail.push(line.offsetHeight); }
        if (performance.now() > from + 100) tall.push(line.parentElement.offsetHeight); // once the view is open
        if (performance.now() < until) requestAnimationFrame(look); else done({ seen, tall, rail });
      };
      document.querySelector('label[for="ac-v-acc"]').click();
      requestAnimationFrame(look);
    })`);
    expect(seen).toEqual(["serving, waiting", "at its limit, waiting", "at its limit, serving"]);
    // nothing below moves, and the line beside the logins ends with them
    expect(new Set(tall).size).toBe(1);
    expect(rail[0]).toBeLessThan(rail[2]!);
    expect(await page.evaluate<string>(`document.querySelector("[data-rotate]").parentElement.style.minHeight`)).toBe("");
    await page.context().close();
  }, 60_000);

  test("stands at its end for a visitor who asks for less motion", async () => {
    const page = await open({ height: 2400, reducedMotion: "reduce" });
    await page.locator('label[for="ac-v-acc"]').click();
    const cards = page.locator("[data-rotate] > .card");
    expect(await cards.first().getAttribute("class")).toContain("held");
    expect(await cards.last().getAttribute("class")).toContain("serving");
    await page.context().close();
  }, 60_000);
});

describe("the apps band's tabs", () => {
  test("are a named group that holds its three choices", async () => {
    const page = await open({ reducedMotion: "reduce" });
    const group = page.getByRole("radiogroup", { name: "Where the app runs" });
    expect(await group.count()).toBe(1);
    const names = await Promise.all((await group.getByRole("radio").all()).map((radio) => radio.evaluate((el) => el.labels[0].textContent)));
    expect(names).toEqual(["On your own machine", "On a team server", "Gemini"]);
    await page.context().close();
  }, 30_000);
});

describe("the trust band's dot", () => {
  test("travels along its wire, across on a wide page and down on a phone", async () => {
    for (const [width, along] of [[1440, "x"], [390, "y"]] as const) {
      const page = await open({ width });
      await page.locator(".tr-wire").evaluate((el) => el.scrollIntoView({ block: "center", behavior: "instant" }));
      await page.waitForTimeout(1_500);
      // the dot's middle on the wire's length and off its side, at the start, midway and at the end of a run
      const [start, middle, end] = await page.evaluate<Array<{ x: number; y: number; long: number }>>(`(() => {
        const wire = document.querySelector(".tr-wire"), dot = wire.querySelector("i"), run = dot.getAnimations()[0];
        run.pause();
        return [0, 1600, 3199].map((at) => {
          run.currentTime = at;
          const w = wire.getBoundingClientRect(), d = dot.getBoundingClientRect();
          return { x: d.x + d.width / 2 - w.x, y: d.y + d.height / 2 - w.y, long: Math.max(w.width, w.height) };
        });
      })()`);
      const side = along === "x" ? "y" : "x";
      for (const at of [start!, middle!, end!]) expect(Math.round(at[side])).toBe(1);
      expect(Math.round(start![along])).toBe(4);
      expect(middle![along]).toBeGreaterThan(start![along]);
      expect(Math.round(end![along])).toBe(Math.round(end!.long) - 4);
      await page.context().close();
    }
  }, 60_000);
});

describe("the link preview's page", () => {
  test("draws its words in Torad's own fonts, from the site's files", async () => {
    const page = await open({ width: 1200, height: 630, path: "/social-card.html" });
    const loaded = await page.evaluate<string[]>(`document.fonts.ready.then(() => [...document.fonts].filter((f) => f.status === "loaded").map((f) => f.family.replaceAll('"', "")))`);
    expect(loaded).toEqual(expect.arrayContaining(["Torad", "JetBrains Mono"]));
    await page.context().close();
  }, 30_000);
});
