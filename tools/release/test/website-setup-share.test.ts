// The setup and share bands in a real browser, on the built site: an Install link always ends at the install command, and
// the share band's tabs are one named group of choices to a screen reader.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import type { Browser, Page } from "@playwright/test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { launchBrowser } from "../../lib/browser.ts";

const BUILD = join(import.meta.dir, "../downloads/website/build.ts");
const root = mkdtempSync(join(tmpdir(), "splice-site-setup-share-"));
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

async function open(path: string): Promise<Page> {
  const page = await (await browser.newContext({ viewport: { width: 1440, height: 900 }, reducedMotion: "reduce" })).newPage();
  await page.goto(new URL(path, server.url).toString());
  return page;
}

describe("an Install link", () => {
  test("shows the install command, also after another step was picked, and again when it is pressed twice", async () => {
    const page = await open("/");
    const command = page.locator("#setup .su-panel").first().getByText("curl -fsSL");
    const install = page.locator(".fr-actions").getByRole("link", { name: "Install Splice" });
    expect(await command.isVisible()).toBe(true);
    for (let press = 0; press < 2; press++) {
      await page.locator(`label[for="su-r2"]`).click();
      expect(await command.isVisible()).toBe(false);
      await install.click();
      await command.waitFor({ state: "visible", timeout: 5_000 });
      expect(new URL(page.url()).hash).toBe("#setup");
    }
    await page.context().close();
  }, 30_000);
});

describe("the share band's tabs", () => {
  test("are a named group that holds its three choices", async () => {
    const page = await open("/#share");
    const group = page.getByRole("radiogroup", { name: "More", exact: true });
    expect(await group.count()).toBe(1);
    const names = await Promise.all((await group.getByRole("radio").all()).map((radio) => radio.evaluate<string>("(el) => el.labels[0].textContent")));
    expect(names).toEqual(["Options", "Status", "Network"]);
    await group.getByRole("radio", { name: "Status" }).focus();
    await page.keyboard.press("ArrowRight");
    expect(await group.getByRole("radio", { name: "Network" }).isChecked()).toBe(true);
    await page.context().close();
  }, 30_000);
});
