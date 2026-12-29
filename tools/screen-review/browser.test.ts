// NEW: durable full-page pin, below-fold reload, verdict, edit, and delete proofs through the real UI.
import { afterAll, afterEach, beforeAll, beforeEach, test } from "bun:test";
import { expect, type Browser, type BrowserContext, type Page } from "@playwright/test";
import { mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { launchBrowser } from "../lib/browser.ts";
import { fixture } from "./fixtures/fixture.ts";
import { startReview } from "./server.ts";

let server: Awaited<ReturnType<typeof startReview>>;
let data: ReturnType<typeof fixture>;
let browser: Browser;
let context: BrowserContext;
let page: Page;
beforeAll(async () => {
  browser = await launchBrowser();
}, 15_000);
afterAll(async () => { await browser.close(); });
beforeEach(async () => {
  context = await browser.newContext({ viewport: { width: 1440, height: 900 }, colorScheme: "dark" });
  page = await context.newPage();
  data = fixture();
  server = await startReview({ ...data, port: 0 });
  await page.goto(server.url.toString());
  await expect(page.locator("#screen-title")).toHaveText("Overview");
  // The page opens at a guessed height; a click means a fraction of the mock only once the mock has reported its own.
  await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientHeight)).toBe(5600);
});
afterEach(async () => { await server.stop(true); await context.close(); data.remove(); });
async function saved(page: Page) { await expect(page.locator("#save-status")).toHaveText("Saved"); }
/** How much of the viewport the mock shows between the top edge and the verdict bar. */
async function mockShare(page: Page) {
  return page.locator("#screen-canvas").evaluate((el) => {
    const bounds = el.getBoundingClientRect();
    const verdict = document.getElementById("verdict-bar")!.getBoundingClientRect();
    const visible = Math.max(0, Math.min(bounds.bottom - 1, verdict.top) - Math.max(bounds.top + 1, 0));
    return { viewport: innerHeight, visible, share: visible / innerHeight };
  });
}
async function point(page: Page, x: number, y: number) {
  await page.locator("#screen-canvas").evaluate((el, fraction) => { el.scrollTop = el.scrollHeight * fraction - el.clientHeight / 2; }, y);
  const box = await page.locator("#screen-page").boundingBox();
  if (!box) throw new Error("The mock page is missing.");
  const clickX = Math.round(box.x + box.width * x);
  const clickY = Math.round(box.y + box.height * y);
  await page.mouse.click(clickX, clickY);
  await expect(page.locator("#editor")).toBeVisible();
  return { x: (clickX - box.x) / box.width, y: (clickY - box.y) / box.height };
}
async function fractions(page: Page) {
  return page.locator(".pin").evaluate((pin) => {
    const point = pin.getBoundingClientRect();
    const bounds = document.getElementById("screen-page")!.getBoundingClientRect();
    return { x: (point.x + point.width / 2 - bounds.x) / bounds.width, y: (point.y + point.height / 2 - bounds.y) / bounds.height };
  });
}
test("a below-fold pin reloads at its full-page position and a verdict persists", async () => {
  const drawnWidth = await page.locator("#screen-canvas").evaluate((el) => el.clientWidth);
  const placed = await point(page, .25, .72);
  await page.locator("#note").fill("Synthetic feedback about the lower page.");
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await saved(page);
  const persisted = JSON.parse(readFileSync(data.feedbackFile, "utf8")).screens["01-overview"];
  expect(persisted.verdict).toBe("approved");
  expect(persisted.pins[0].x).toBeCloseTo(placed.x, 5);
  expect(persisted.pins[0].y).toBeCloseTo(placed.y, 5);
  expect(persisted.pins[0].at).toBeTruthy();
  expect(persisted.pins[0].width).toBe(drawnWidth);
  await page.reload();
  await expect(page.locator("#note")).toHaveValue("Synthetic feedback about the lower page.");
  await expect.poll(() => page.locator("#screen-canvas").evaluate((el) => el.scrollTop)).toBeGreaterThan(100);
  let position = await fractions(page);
  expect(position.x).toBeCloseTo(placed.x, 4);
  expect(position.y).toBeCloseTo(placed.y, 4);
  await expect(page.locator("#approve")).toHaveAttribute("aria-pressed", "true");
  await page.setViewportSize({ width: 3394, height: 1889 });
  await expect.poll(async () => (await fractions(page)).y).toBeCloseTo(placed.y, 4);
  position = await fractions(page);
  expect(position.x).toBeCloseTo(placed.x, 4);
  expect(await page.locator("#mock").evaluate((el) => el.clientWidth)).toBe(drawnWidth);
  await page.getByRole("button", { name: "Close pin editor" }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientWidth)).toBe(388);
  await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientHeight)).toBe(9000);
  await page.locator(".note-item").click();
  await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientWidth)).toBe(drawnWidth);
  await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientHeight)).toBe(5600);
  const restored = await fractions(page);
  expect(restored.x).toBeCloseTo(placed.x, 4);
  expect(restored.y).toBeCloseTo(placed.y, 4);
  expect(await page.locator("#mock").evaluate((el) => new DOMMatrix(getComputedStyle(el).transform).a)).toBe(1);
  expect(await page.locator("#screen-canvas").evaluate((el) => el.scrollWidth > el.clientWidth && el.scrollLeft > 0)).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.getByRole("button", { name: "Fit width", exact: true }).click();
  await expect.poll(() => page.locator("#mock").evaluate((el) => new DOMMatrix(getComputedStyle(el).transform).a)).toBeLessThan(1);
  await page.getByRole("button", { name: "Actual size", exact: true }).click();
  await expect.poll(() => page.locator("#mock").evaluate((el) => new DOMMatrix(getComputedStyle(el).transform).a)).toBe(1);
}, 15_000);
test("the review chrome fits wide, light, and narrow viewports without horizontal clipping", async () => {
  for (const view of [
    { width: 3394, height: 1889, colorScheme: "dark" as const },
    { width: 1440, height: 900, colorScheme: "dark" as const },
    { width: 1440, height: 900, colorScheme: "light" as const },
    { width: 390, height: 844, colorScheme: "dark" as const },
  ]) {
    await page.setViewportSize(view);
    await page.emulateMedia({ colorScheme: view.colorScheme });
    await expect(page.locator("html")).toHaveAttribute("data-theme", view.colorScheme);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await expect(page.getByRole("button", { name: "Add a pin", exact: true })).toBeVisible();
    await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientWidth)).toBe(view.width - 2);
    for (const id of ["approve", "decline"]) {
      const bounds = await page.locator(`#${id}`).boundingBox();
      expect(bounds!.y).toBeGreaterThanOrEqual(0);
      expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(view.height);
    }
    await page.getByRole("button", { name: "Add a pin", exact: true }).click();
    await page.locator("#note").fill("Synthetic feedback: make the table labels easier to scan.");
    await saved(page);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    await page.getByRole("button", { name: "Delete pin", exact: true }).click();
    await saved(page);
  }
});
test("unannotated screens give the wide mock three quarters of the viewport", async () => {
  await page.setViewportSize({ width: 3394, height: 1889 });
  await page.evaluate(() => new Promise<void>((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  const measured = await mockShare(page);
  console.log("Unannotated mock height:", JSON.stringify(measured));
  expect(measured.share).toBeGreaterThanOrEqual(.75);
  for (const view of [{ width: 3394, height: 1889 }, { width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(view);
    await expect(page.locator(".feedback")).toBeHidden();
    await expect(page.locator(".footer")).toBeHidden();
    const bar = await page.locator("#verdict-bar").boundingBox();
    const caption = await page.locator(".canvas-caption").boundingBox();
    expect(caption!.y).toBeGreaterThanOrEqual(bar!.y);
    expect(caption!.y + caption!.height).toBeLessThanOrEqual(bar!.y + bar!.height);
    await page.getByRole("button", { name: "Add a pin", exact: true }).click();
    await expect(page.locator(".feedback")).toBeVisible();
    await expect(page.locator(".footer")).toBeVisible();
    await page.getByRole("button", { name: "Delete pin", exact: true }).click();
    await saved(page);
    await expect(page.locator(".feedback")).toBeHidden();
    await expect(page.locator(".footer")).toBeHidden();
  }
});
test("pin controls remain reachable with a four-line justification", async () => {
  writeFileSync(join(data.screensRoot, "01-overview", "justification.json"), JSON.stringify({
    title: "Overview",
    why: "Synthetic review of typography and spacing. ".repeat(10).trim(),
    value: "Synthetic user value.",
    dashboard: "Synthetic dashboard fit.",
  }));
  await page.setViewportSize({ width: 3394, height: 1889 });
  await page.reload();
  await expect(page.locator("#why")).toContainText("Synthetic review");
  const lines = await page.locator("#why").evaluate((el) => Math.round(el.getBoundingClientRect().height / Number.parseFloat(getComputedStyle(el).lineHeight)));
  console.log("Long justification lines:", lines);
  expect(lines).toBe(4);
  for (const view of [{ width: 3394, height: 1889 }, { width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(view);
    await page.evaluate(() => { window.scrollTo(0, 0); });
    expect(await page.evaluate(() => scrollY)).toBe(0);
    const controls = [];
    for (const selector of [".canvas-caption > span", "#zoom", "#add-pin", "#approve", "#decline"]) {
      controls.push(await page.locator(selector).evaluate((el) => {
        const bounds = el.getBoundingClientRect();
        return {
          text: el.textContent,
          visible: bounds.top >= 0 && bounds.bottom <= innerHeight && bounds.left >= 0 && bounds.right <= innerWidth,
          hit: document.elementFromPoint(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2) === el,
        };
      }));
    }
    console.log("Pin control reachability:", view.width, JSON.stringify(controls));
    expect(controls.map((control) => control.visible && control.hit)).toEqual([true, true, true, true, true]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    if (view.width === 3394) {
      const { share } = await mockShare(page);
      console.log("Long justification mock share:", share);
      expect(share).toBeGreaterThanOrEqual(.75);
    }
  }
});
test("shell text stays readable and the editor does not cover its pin", async () => {
  const sizes = await page.locator(".shell").evaluate((root) => Array.from(root.querySelectorAll("h1,h2,h3,p,span,strong,summary,button,textarea,code,label"))
    .map((el) => Number.parseFloat(getComputedStyle(el).fontSize)));
  expect(Math.min(...sizes)).toBeGreaterThanOrEqual(14);
  for (const view of [{ width: 3394, height: 1889 }, { width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(view);
    await expect.poll(() => page.locator("#mock").evaluate((el) => el.clientWidth)).toBe(view.width - 2);
    await page.getByRole("button", { name: "Add a pin", exact: true }).click();
    const pin = await page.locator(".pin.selected").boundingBox();
    const card = await page.locator("#editor").boundingBox();
    const canvas = await page.locator("#screen-canvas").boundingBox();
    const bar = await page.locator("#verdict-bar").boundingBox();
    expect(pin!.y).toBeGreaterThanOrEqual(0);
    expect(pin!.y + pin!.height).toBeLessThanOrEqual(bar!.y);
    expect(card!.y).toBeGreaterThanOrEqual(0);
    expect(card!.y + card!.height).toBeLessThanOrEqual(bar!.y);
    expect(card!.x >= pin!.x + pin!.width || card!.x + card!.width <= pin!.x ||
      card!.y >= pin!.y + pin!.height || card!.y + card!.height <= pin!.y).toBe(true);
    expect(card!.x).toBeGreaterThanOrEqual(canvas!.x);
    expect(card!.x + card!.width).toBeLessThanOrEqual(canvas!.x + canvas!.width);
    expect(card!.y).toBeGreaterThanOrEqual(canvas!.y);
    expect(card!.y + card!.height).toBeLessThanOrEqual(canvas!.y + canvas!.height);
    await page.getByRole("button", { name: "Delete pin", exact: true }).click();
    await saved(page);
  }
});
test("an incomplete folder is disabled without interrupting navigation", async () => {
  mkdirSync(join(data.screensRoot, "01-pending"));
  await page.reload();
  await expect(page.locator('[data-screen="01-pending"]')).toBeDisabled();
  await expect(page.locator('[data-screen="01-pending"]')).toContainText("Not ready");
  await page.getByRole("button", { name: "Next screen" }).click();
  await expect(page.locator("#screen-title")).toHaveText("Activity");
  await page.getByRole("button", { name: "Previous screen" }).click();
  await expect(page.locator("#screen-title")).toHaveText("Overview");
});
test("pin editing and deletion persist without affecting the other screen", async () => {
  await point(page, .5, .35);
  await page.locator("#note").fill("First synthetic note.");
  await saved(page);
  await page.locator("#note").fill("Revised synthetic note.");
  await saved(page);
  await page.reload();
  await expect(page.locator("#note")).toHaveValue("Revised synthetic note.");
  await page.getByRole("button", { name: "Next screen" }).click();
  await expect(page.locator("#screen-title")).toHaveText("Activity");
  await expect(page.locator(".pin")).toHaveCount(0);
  await page.getByRole("button", { name: "Decline", exact: true }).click();
  await saved(page);
  await page.getByRole("button", { name: "Previous screen" }).click();
  await page.getByRole("button", { name: "Feedback pin 1", exact: true }).click();
  await page.getByRole("button", { name: "Delete pin", exact: true }).click();
  await saved(page);
  await page.reload();
  await expect(page.locator(".pin")).toHaveCount(0);
  await page.getByRole("button", { name: "Next screen" }).click();
  await expect(page.locator("#decline")).toHaveAttribute("aria-pressed", "true");
});
test("a mock that gets shorter shrinks the page to its content", async () => {
  const folder = join(data.screensRoot, "03-collapsing");
  mkdirSync(folder);
  writeFileSync(join(folder, "index.html"), `<!doctype html><body style="margin:0"><div id="content" style="height:3000px"></div><p style="position:absolute;top:1150px;height:50px;margin:0">Synthetic</p></body>`);
  writeFileSync(join(folder, "justification.json"), JSON.stringify({ title: "Collapsing", why: "Why", value: "Value", dashboard: "Fit" }));
  await page.goto(new URL("/?screen=03-collapsing", server.url).toString());
  const height = () => page.locator("#mock").evaluate((el) => el.clientHeight);
  await expect.poll(height).toBe(3000);
  await page.frameLocator("#mock").locator("#content").evaluate((el) => { el.style.height = "1000px"; });
  await expect.poll(height).toBe(1200);
});
test("the review opens and changes theme when the browser refuses storage", async () => {
  await page.addInitScript(() => {
    Object.defineProperty(window, "localStorage", { get() { throw new DOMException("Synthetic denial", "SecurityError"); } });
  });
  await page.goto(server.url.toString());
  await expect(page.locator("#screen-title")).toHaveText("Overview");
  await expect(page.locator("html")).toHaveAttribute("data-theme", "dark");
  await page.getByRole("button", { name: "Change color theme" }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
  await page.emulateMedia({ colorScheme: "light" });
  await page.emulateMedia({ colorScheme: "dark" });
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
});
test("the theme changes when storage is full", async () => {
  await page.addInitScript(() => {
    Storage.prototype.setItem = () => { throw new DOMException("Synthetic quota", "QuotaExceededError"); };
  });
  await page.goto(server.url.toString());
  await page.getByRole("button", { name: "Change color theme" }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
});
test("an edit the server refuses holds back only its own screen, and can be discarded", async () => {
  await page.goto(server.url.toString());
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await saved(page);
  rmSync(join(data.screensRoot, "01-overview"), { recursive: true });
  await page.getByRole("button", { name: "Add a pin", exact: true }).click();
  await page.locator("#note").fill("Synthetic note for a removed screen.");
  await expect(page.locator("#error")).toContainText("Overview: That screen is no longer available.");
  await page.getByRole("button", { name: "Next screen" }).click();
  await page.getByRole("button", { name: "Decline", exact: true }).click();
  const stored = () => JSON.parse(readFileSync(data.feedbackFile, "utf8")).screens;
  await expect.poll(() => stored()["02-activity"]?.verdict).toBe("declined");
  await expect(page.locator("#save-status")).toHaveText("Not saved");
  await page.getByRole("button", { name: "Previous screen" }).click();
  await page.locator(".note-item").click();
  await expect(page.locator("#note")).toHaveValue("Synthetic note for a removed screen.");
  await page.getByRole("button", { name: "Discard unsaved edits" }).click();
  await saved(page);
  await expect(page.locator("#error")).toBeHidden();
  await expect(page.getByRole("button", { name: "Discard unsaved edits" })).toBeHidden();
  await expect(page.locator(".pin")).toHaveCount(0);
  await expect(page.locator("#approve")).toHaveAttribute("aria-pressed", "true");
  expect(stored()["01-overview"]).toMatchObject({ verdict: "approved", pins: [] });
});
test("a refused edit is saved by a retry once its screen is back", async () => {
  await page.goto(server.url.toString());
  const folder = join(data.screensRoot, "01-overview");
  renameSync(folder, join(data.root, "away"));
  await page.getByRole("button", { name: "Add a pin", exact: true }).click();
  await page.locator("#note").fill("Synthetic note to keep.");
  await expect(page.locator("#save-status")).toHaveText("Not saved");
  renameSync(join(data.root, "away"), folder);
  await page.getByRole("button", { name: "Retry save" }).click();
  await saved(page);
  const pins = JSON.parse(readFileSync(data.feedbackFile, "utf8")).screens["01-overview"].pins;
  expect(pins).toHaveLength(1);
  expect(pins[0].text).toBe("Synthetic note to keep.");
});
test("with no ready screen neither navigation button is offered", async () => {
  rmSync(data.screensRoot, { recursive: true });
  await page.goto(server.url.toString());
  await expect(page.locator("#screen-title")).toHaveText("No ready screens");
  await expect(page.locator("#previous")).toBeDisabled();
  await expect(page.locator("#next")).toBeDisabled();
});
test("the pin editor stays above the verdict bar when the review itself scrolls", async () => {
  await page.setViewportSize({ width: 1440, height: 700 });
  await page.goto(server.url.toString());
  const canvas = page.locator("#screen-canvas");
  await canvas.evaluate((el) => { el.scrollIntoView({ block: "center" }); });
  const box = (await canvas.boundingBox())!;
  await page.mouse.click(box.x + 200, box.y + box.height - 40);
  await expect(page.locator("#editor")).toBeVisible();
  const clearance = async () => {
    const card = (await page.locator("#editor").boundingBox())!;
    return (await page.locator("#verdict-bar").boundingBox())!.y - (card.y + card.height);
  };
  expect(await clearance()).toBeGreaterThanOrEqual(0);
  await page.evaluate(() => { window.scrollTo(0, 0); });
  await expect.poll(async () => (await canvas.boundingBox())!.y).toBeGreaterThan(box.y);
  await expect.poll(clearance).toBeGreaterThanOrEqual(0);
});
