// A provider the gateway could not start is on Providers with its reason (Nov 30, 2026: /api/gateway's
// unbuilt_providers named it and why, and the console showed nothing, so a configured provider was simply missing from
// the lineup). Its part says it could not start, its glass says why, and no test is offered to it. Through the real page
// against a stub daemon with made-up providers.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch, provider, served, stub, type Stub } from "./deck-stub.ts";

const REASON = "its base_url is not a URL";
let s: Stub;
let browser: Browser;
beforeAll(async () => {
  const gw = served(provider("acme-co", "Acme", null, [["acme-one", "Acme One"]]));
  s = stub({
    ...gw,
    "/api/gateway": { ...(gw["/api/gateway"] as object), unbuilt_providers: [{ key: "beta-co", reason: REASON }] },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

test("a provider the gateway could not start is listed, says so, and its glass says why", async () => {
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${s.url}/providers.html`);
    const part = page.locator('[data-key="beta-co"]');
    await expect(part).toContainText("Could not start", { timeout: 15_000 });
    await expect(page.locator('[data-key="acme-co"]')).toContainText("Ready");
    await part.click();
    await expect(page.locator(".lens:not([hidden])")).toContainText(REASON);
  } finally {
    await page.close();
  }
}, 60_000);

test("a configuration problem names the disabled provider and offers removal of unused settings only", async () => {
  const gw = s.answers["/api/gateway"];
  const service = stub({
    ...s.answers,
    "/api/gateway": {
      ...(gw as object),
      switched_off: [
        { part: "providers.beta-co", line: 4, reason: REASON, setting: false, inert: false },
        { part: "daemon.typo", line: 11, reason: "unknown setting", setting: true, inert: true },
      ],
    },
    "POST /api/topology/remove-lines": { ok: true, backup_path: "/sample/backups/settings.toml" },
  });
  const page = await browser.newPage();
  try {
    await page.goto(service.url + "/providers.html");
    const notice = page.getByRole("region", { name: "Configuration problems" });
    await expect(notice).toContainText("providers.beta-co off (line 4)");
    await expect(page.locator('[data-key="beta-co"]')).toContainText("Off");
    await notice.getByRole("button", { name: "Remove unused line" }).click();
    await expect(notice).toContainText("Backup: /sample/backups/settings.toml");
    await expect(notice).toContainText(REASON);
    await expect(notice.getByRole("button", { name: "Remove unused line" })).toHaveCount(0);
    await expect(notice.getByRole("link", { name: "Restart options" })).toHaveAttribute("href", "settings.html#splice");
  } finally {
    await page.close();
    service.stop();
  }
}, 30_000);

test("account and session sidebars leave configuration actions clickable", async () => {
  const gateway = s.answers["/api/gateway"] as object;
  const service = stub({
    ...s.answers,
    "/api/gateway": { ...gateway, switched_off: [{ part: "daemon.typo", reason: "unknown", inert: true }] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    for (const name of ["accounts", "sessions"]) {
      await page.goto(service.url + "/" + name + ".html");
      const notice = page.getByRole("region", { name: "Configuration problems" });
      await notice.getByRole("button", { name: "Remove unused line" }).click({ trial: true });
      await notice.getByRole("link", { name: "Restart options" }).click({ trial: true });
    }
  } finally {
    await page.close();
    service.stop();
  }
}, 30_000);
