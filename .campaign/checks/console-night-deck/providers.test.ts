// nd-providers: providers.html is the approved Providers page on the kit, on live reads. Each provider the gateway knows
// is a part on the field; pressing it grows its glass with what the gateway serves of it and the way to the Gateway page,
// which says which models are served; Add provider and Compare models are parts of the same field; no rails and no
// composer.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { browser, daemon, expectFrame, lens, open, WIDE, world, type Daemon } from "./lib/deck.ts";

let b: Browser;
let d: Daemon;
beforeAll(async () => { b = await browser(); d = daemon(world()); }, 30_000);
afterAll(async () => { await b?.close(); d?.stop(); });

test("Providers has the shell the prototype has: no rails, no composer", async () => {
  await expectFrame(b, d, "providers.html", { current: "Providers", railL: false, railR: false, composer: false });
}, 90_000);

test("each provider is a part; its glass says what the gateway serves of it; Add provider and Compare models open", async () => {
  for (const size of [undefined, WIDE]) {
    const o = await open(b, d, "providers.html", size);
    try {
      const acme = o.page.locator('[data-key="acme"]');
      await expect(acme).toHaveCount(1, { timeout: 10_000 });
      await expect(acme).toContainText("ChatGPT");
      await expect(o.page.locator('[data-key="anthropic"]')).toHaveCount(1);
      await acme.click();
      const l = await lens(o.page);
      const gateway = l.locator('[data-item="gateway"]');
      await expect(gateway).toContainText("1 of 1 served");
      await expect(gateway).toContainText("Acme Large 2");
      await expect(gateway.getByRole("link", { name: "Open Gateway" })).toHaveAttribute("href", "gateway.html");
      await o.page.keyboard.press("Escape");
      await expect(o.page.locator(".lens:not([hidden])")).toHaveCount(0, { timeout: 5_000 });
      await o.page.locator('[data-part="compare"]').click();
      await expect((await lens(o.page)).locator(".cmp")).toBeVisible();
      await o.page.keyboard.press("Escape");
      await expect(o.page.locator(".lens:not([hidden])")).toHaveCount(0, { timeout: 5_000 });
      await o.page.locator('[data-part="add"]').click();
      await expect((await lens(o.page))).toContainText(/API key|Sign in/);
      expect(o.errors).toEqual([]);
    } finally {
      await o.close();
    }
  }
}, 60_000);
