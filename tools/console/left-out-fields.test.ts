// What a provider's turns ran without because splice does not know it (/api/gateway's left_out_fields): its glass on
// Providers names each field and how many turns, and Settings holds the toggle that refuses such turns instead. Through
// the real pages against a stub daemon with made-up providers and fields.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch, provider, served, stub, type Stub } from "./deck-stub.ts";

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    ...served(
      provider("acme-co", "Acme", null, [["acme-one", "Acme One"]], {
        left_out_fields: [{ field: "sampling_seed", turns: 1_204 }, { field: "reasoning.context", turns: 1 }],
      }),
      provider("beta-co", "Beta", null, [["beta-one", "Beta One"]], { left_out_fields: [] }),
    ),
    "GET /api/config": { effective: { leaveOutUnknownFields: true }, layers: { defaults: { leaveOutUnknownFields: true } }, knobs: { leaveOutUnknownFields: { scope: "default", value: true } } },
    "PATCH /api/config": (_url: URL, body: Record<string, unknown>) => ({ applied: body, rejected: {} }),
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

const open = async (path: string) => {
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  await page.goto(`${s.url}/${path}`);
  return page;
};

test("a provider whose turns ran without a field names it, how many turns, and the setting that refuses them", async () => {
  const page = await open("providers.html");
  try {
    await page.locator('[data-key="acme-co"]').click();
    const row = page.locator('.lens:not([hidden]) [data-item="left-out"]');
    await expect(row).toContainText("sampling_seed", { timeout: 15_000 });
    await expect(row).toContainText("1,204 turns");
    await expect(row).toContainText("reasoning.context");
    await expect(row.locator(".kvs b").nth(1)).toHaveText("1 turn");
    await expect(row).toContainText("leaveOutUnknownFields");
    await row.getByRole("link", { name: "Open Settings" }).click();
    await expect(page.locator('.lens:not([hidden]) [data-item="leaveOutUnknownFields"]')).toBeVisible({ timeout: 15_000 });
  } finally { await page.close(); }
}, 60_000);

test("a provider whose turns ran whole has no such row", async () => {
  const page = await open("providers.html");
  try {
    await page.locator('[data-key="beta-co"]').click();
    const glass = page.locator(".lens:not([hidden])");
    await expect(glass.locator('[data-item="gateway"]')).toBeVisible({ timeout: 15_000 });
    await expect(glass.locator('[data-item="left-out"]')).toHaveCount(0);
  } finally { await page.close(); }
}, 60_000);

test("Settings turns the setting off, which refuses such turns", async () => {
  const page = await open("settings.html");
  try {
    await page.locator('[data-part="cc"]').click();
    const row = page.locator('.lens:not([hidden]) [data-item="leaveOutUnknownFields"]');
    await expect(row.getByRole("radio", { name: "On" })).toHaveAttribute("aria-checked", "true", { timeout: 15_000 });
    await row.getByRole("radio", { name: "Off" }).click();
    await expect(row.getByRole("radio", { name: "Off" })).toHaveAttribute("aria-checked", "true");
    await expect.poll(() => s.calls.filter(c => c.method === "PATCH").map(c => c.body)).toHaveLength(1);
    bunExpect(s.calls.find(c => c.method === "PATCH")!.body).toEqual({ leaveOutUnknownFields: false });
  } finally { await page.close(); }
}, 60_000);
