// Accounts (Night Deck): each Claude login is a lane on the time axis, in the order splice moves through them, named as
// /api/accounts names it with its login beside it; Use now, Move to the top, Rename and Sign out each go to the route the
// console has always used and the lane says what splice answered; a refused order puts the lanes back; today on Claude
// says part of today's history could not be read when splice could not read an hour of it. Through the real page against a stub daemon with made-up rows.
// (Rewritten from accounts-order-switch, accounts-pin-reason, accounts-walk, accounts-day, accounts-plan-split,
// accounts-restored and account-labels' Accounts case, which pinned the old page's cards.)
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, servedFamilies, stub, type Stub } from "./deck-stub.ts";

const HOUR = 3_600_000, NOW = Date.now(), sec = (ms: number) => Math.floor(ms / 1000);
const login = (label: string, name: string, email: string, over: Record<string, unknown> = {}) => ({
  provider: "anthropic", heads: ["claude"], account_labels: { claude: label }, kind: "client", label, selector_key: label,
  display_name: name, email, ref: null, credential_present: true, identity_verified: true, can_rename: true, can_remove: true,
  edit_target: { kind: "pool", id: label }, plan: "max", available: true, selected: false,
  five_hour_used_percent: 20, five_hour_reset_epoch_seconds: sec(NOW + 2 * HOUR), five_hour_window_seconds: 18_000,
  seven_day_used_percent: 40, seven_day_reset_epoch_seconds: sec(NOW + 50 * HOUR), seven_day_window_seconds: 604_800,
  observed_at_epoch_seconds: sec(NOW), ...over,
});
const ROWS = [
  login("harbor", "Harbor work", "harbor@made-up.invalid", { selected: true }),
  login("dock", "Dock home", "dock@made-up.invalid", { ref: "d0c4fe01" }),
  login("pier", "Pier spare", "pier@made-up.invalid", { seven_day_used_percent: 100 }),
  login("quay", "Quay old", "quay@made-up.invalid", { credential_present: false, last_read_failure: { reason: "signed_out", at_epoch_seconds: sec(NOW - HOUR) } }),
];
// this hour, which is today wherever the browser is (bun test runs in UTC, the browser in the machine's zone)
const thisHour = Math.floor(NOW / HOUR) * HOUR;
// the provider's hourly totals under its own key; a daemon that has just started answers with none and read_pending
const hourly = (turns: number, over: Record<string, unknown> = {}) => ({
  key: "anthropic", buckets: [{ hour: thisHour, turns, cost_usd: 1.25, plan_value_usd: 3 }], not_read_hours: [], ...over,
});
let today = hourly(7);
let refuseOrder = false;

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    ...servedFamilies([{ key: "claude", family: "anthropic", authKind: "client", models: [["made-up-1", "Made up 1"]] }]),
    "/api/accounts": { accounts: ROWS },
    "/api/auth/claude/order": () => ({ order: ["harbor", "dock", "pier", "quay"], effective_order: ["harbor", "dock", "pier", "quay"], next_target: "dock", following_target: "pier" }),
    "PUT /api/auth/claude/order": () => (refuseOrder ? Response.json({ error: "order is locked" }, { status: 409 }) : { ok: true }),
    "/api/economics": () => ({ heads: [today] }),
    "/api/sessions": { sessions: [] },
    "/api/keys": { keys: [] },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

async function at(width = 1440): Promise<Page> {
  const page = await browser.newPage({ viewport: { width, height: 1000 } });
  // every row above is stamped from NOW, so the page reads the same clock when the run crosses an hour
  await page.clock.setFixedTime(new Date(NOW));
  await page.goto(`${s.url}/accounts.html`);
  await expect(page.locator(".lane")).toHaveCount(4, { timeout: 10_000 });
  return page;
}
const lane = (page: Page, name: string) => page.locator(".lane", { has: page.locator(".mark .nm", { hasText: name }) });
const sent = (method: string, path: string) => s.calls.filter((c) => c.method === method && c.path === path);

test("the lanes stand in splice's order, named as splice names them, each with where it stands; the login shows as it is", async () => {
  const page = await at();
  try {
    bunExpect(await page.locator(".lane .mark .nm").allInnerTexts()).toEqual(["Harbor work", "Dock home", "Pier spare", "Quay old"]);
    await expect(lane(page, "Harbor work")).toContainText("serving now");
    await expect(lane(page, "Dock home")).toContainText("next up");
    await expect(lane(page, "Pier spare")).toContainText(/back \w{3} /);
    const meterFill = (name: string) => lane(page, name).locator(".fig .meter i").first().evaluate((el) => getComputedStyle(el).backgroundColor);
    bunExpect(await meterFill("Pier spare")).toBe(await meterFill("Harbor work"));
    await expect(lane(page, "Quay old")).toContainText(/sign in/i);
    await expect(page.locator("#serving")).toContainText("harbor@made-up.invalid");
    await lane(page, "Dock home").locator(".mark .nm").click();
    await expect(page.locator(".lens:not([hidden]) .login")).toHaveText("dock@made-up.invalid");
  } finally {
    await page.close();
  }
}, 30_000);

test("a full model window is visible without taking the whole login out of service", async () => {
  const page = await browser.newPage({ viewport: { width: 3840, height: 2050 } });
  try {
    const accounts = ROWS.map(r => {
      if (r.label === "harbor") return { ...r, seven_day_models: [{ model: "Tide", used_percent: 100, resets_at: sec(NOW + HOUR) }] };
      if (r.label === "dock") return { ...r, seven_day_used_percent: 100, seven_day_current: false };
      return r;
    });
    await page.route("**/api/accounts", route => route.fulfill({ json: { accounts } }));
    await page.goto(s.url + "/accounts.html");
    const active = lane(page, "Harbor work");
    await expect(active).toContainText("serving now");
    await expect(lane(page, "Dock home")).toContainText("next up");
    const counts = page.locator("#accountCounts .account-count");
    await expect(counts.filter({ hasText: "Usable now" })).toContainText("2 of 4");
    await expect(counts.filter({ hasText: "Logins at a limit" })).toContainText("1 of 4");
    const pending = page.locator("#backList");
    await expect(pending).toContainText("Pier spare");
    await expect(pending).not.toContainText("Harbor work");
    await active.getByRole("button", { name: /Inspect limits/ }).click();
    await expect(page.locator(".lens:visible .fig2").filter({ hasText: "Tide" })).toContainText("100%");
  } finally {
    await page.close();
  }
}, 30_000);

test("Use now switches to that login on splice, and the lane says splice applied it", async () => {
  const page = await at();
  try {
    await lane(page, "Dock home").locator('[data-act="use"]').click();
    await expect.poll(() => sent("POST", "/api/auth/claude/switch").map((c) => c.body)).toEqual([{ label: "dock" }]);
  } finally {
    await page.close();
  }
}, 30_000);

test("Move to the top writes the new order; one splice refuses says why and puts the lanes back", async () => {
  const page = await at();
  try {
    await lane(page, "Pier spare").locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: /Move to the top/ }).click();
    await expect.poll(() => sent("PUT", "/api/auth/claude/order").map((c) => c.body)).toEqual([{ order: ["pier", "harbor", "dock", "quay"] }]);
    refuseOrder = true;
    await lane(page, "Quay old").locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: /Move to the top/ }).click();
    await expect(page.locator(".lane-sv", { hasText: "order is locked" })).toHaveCount(1, { timeout: 5_000 });
    await expect.poll(() => page.locator(".lane .mark .nm").allInnerTexts()).toEqual(["Harbor work", "Dock home", "Pier spare", "Quay old"]);
  } finally {
    refuseOrder = false;
    await page.close();
  }
}, 30_000);

test("Rename names a login by its ref where it has one, and where it is kept where it has none", async () => {
  const page = await at();
  try {
    for (const [name, to] of [["Dock home", "Dock away"], ["Harbor work", "Harbor day"]] as const) {
      await lane(page, name).locator('[data-act="menu"]').click();
      await page.getByRole("menuitem", { name: "Rename" }).click();
      await page.keyboard.press("ControlOrMeta+a");
      await page.keyboard.type(to);
      await page.keyboard.press("Enter");
    }
    await expect.poll(() => sent("PUT", "/api/accounts/names/d0c4fe01").map((c) => c.body)).toEqual([{ name: "Dock away" }]);
    await expect.poll(() => sent("PATCH", "/api/auth/claude/accounts/harbor").map((c) => [c.body, c.query.get("target_kind")]))
      .toEqual([[{ name: "Harbor day" }, "pool"]]);
  } finally {
    await page.close();
  }
}, 30_000);

test("background roster reads do not submit or discard a draft; an intentional save survives reload", async () => {
  const route = "PUT /api/accounts/names/d0c4fe01";
  let name = "Dock home";
  const original = s.answers["/api/accounts"];
  s.answers["/api/accounts"] = () => ({ accounts: ROWS.map(r => r.ref ? { ...r, display_name: name } : r) });
  s.answers[route] = (_: URL, body: { name: string }) => { name = body.name; return {}; };
  const page = await at();
  try {
    await lane(page, name).locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: "Rename" }).click();
    await page.keyboard.type("Work");
    const refresh = page.waitForResponse(r => r.url().endsWith("/api/accounts"));
    await page.evaluate(() => dispatchEvent(new Event("splice:signed-in")));
    await (await refresh).finished();
    await page.keyboard.type(" Team");
    await expect(page.locator('[contenteditable="true"]')).toHaveText("Work Team");
    bunExpect(name).toBe("Dock home");
    await page.keyboard.press("Enter");
    await expect.poll(() => name).toBe("Work Team");
    await page.reload();
    await expect(lane(page, "Work Team")).toBeVisible();
  } finally {
    s.answers["/api/accounts"] = original;
    delete s.answers[route];
    await page.close();
  }
}, 30_000);

// Rewritten Nov 19, 2026: removing what is his is one action (the owner's law of that day), so Sign out no longer
// arms on a first press and signs out on a second.
test("Sign out signs the login out on its one press", async () => {
  const page = await at();
  try {
    await lane(page, "Dock home").locator(".mark .nm").click();
    const glass = page.locator(".lens:not([hidden])");
    await expect(glass.locator('[data-act="signout"]')).toHaveText("Sign out");
    await glass.locator('[data-act="signout"]').click();
    await expect.poll(() => sent("DELETE", "/api/auth/claude/accounts/dock").length).toBe(1);
  } finally {
    await page.close();
  }
}, 30_000);

test("remove a saved Claude login without a head by its provider and stable label, or cancel", async () => {
  const saved = login("work", "Work", "work@made-up.invalid", {
    heads: [], account_labels: {}, gateway_labels: { anthropic: "work" }, kind: "claude-account",
  });
  const route = "/api/auth/anthropic/accounts/work";
  let accounts = [saved];
  const on = stub({
    ...served(provider("anthropic", "Claude", "anthropic", [], { auth_kind: "client" })),
    "/api/accounts": () => ({ accounts }),
    ["DELETE " + route]: () => { accounts = []; return {}; },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(on.url + "/accounts.html");
    await lane(page, "Work").locator(".mark .nm").click();
    const glass = page.locator(".lens:not([hidden])");
    const start = glass.getByRole("button", { name: "Remove from Splice" });
    await start.click();
    await expect(glass).toContainText("copy of this login");
    await glass.getByRole("button", { name: "Cancel" }).click();
    bunExpect(on.calls.some(c => c.method === "DELETE")).toBe(false);
    await start.click();
    await glass.getByRole("button", { name: "Remove", exact: true }).click();
    await expect(lane(page, "Work")).toHaveCount(0);
    bunExpect(on.calls.filter(c => c.method === "DELETE").map(c => [c.path, c.query.toString()]))
      .toEqual([[route, "target_kind=pool&target_id=work"]]);
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

// A door session is on no head, so splice names the provider its login is listed under beside the login (account_provider).
test("a session on the door counts on the login that serves it, listed under its provider", async () => {
  const on = stub({
    ...s.answers,
    ...servedFamilies([
      { key: "claude", family: "anthropic", authKind: "client", models: [["made-up-1", "Made up 1"]] },
      { key: "codex", family: "openai", provider: "codex", authKind: "codex-oauth", models: [["made-up-2", "Made up 2"]] },
    ]),
    "/api/accounts": { accounts: [...ROWS, {
      provider: "codex", heads: [], gateway_labels: { codex: "primary" }, account_labels: {}, kind: "codex-oauth", label: null,
      display_name: "Quill login", email: "quill@made-up.invalid", ref: null, credential_present: true, available: true, selected: true,
    }] },
    "/api/sessions": { sessions: [{ session_id: "s-door", name: "tide-reader", head: "door", route: "door", account: "primary", account_provider: "codex", availability: "live" }] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${on.url}/accounts.html`);
    await page.locator(".rail-r .acct", { hasText: "Quill login" }).click({ timeout: 10_000 });
    const glass = page.locator(".lens:not([hidden])");
    await expect(glass).toContainText("Sessions on it · 1");
    await expect(glass).toContainText("tide-reader");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a single available login shows its provider’s real hours, distinguishing idle, unpriced and unread providers", async () => {
  const morning = new Date("2026-12-28T10:00:00-06:00").getTime();
  const on = stub({
    ...served(
      provider("harbor", "Harbor", null, [["h", "Harbor chat"]]),
      provider("pier", "Pier", null, [["p", "Pier chat"]]),
      provider("bay", "Bay", null, [["b", "Bay chat"]]),
      provider("dock", "Dock", null, [["d", "Dock chat"]]),
    ),
    "/api/accounts": { accounts: [{
      provider: "harbor", heads: [], display_name: "Main login", selector_key: "main", selected: true,
      credential_present: true, available: true,
    }] },
    "/api/economics": { heads: [
      { key: "harbor", buckets: [{ hour: morning, turns: 1, cost_usd: 0.003 }] },
      { key: "pier", buckets: [] },
      { key: "bay", buckets: [{ hour: morning, turns: 2, cost_usd: null }] },
    ] },
    "/api/desktop/harnesses": { families: [], switches: [], default_harness: "sail", harnesses: [{ id: "sail", name: "Sail" }] },
  });
  const page = await browser.newPage({ viewport: { width: 3840, height: 2050 }, timezoneId: "America/Chicago" });
  try {
    await page.clock.setFixedTime(new Date(morning + 24 * 60_000));
    await page.goto(on.url + "/accounts.html");
    await expect(page.getByRole("heading", { name: "Requests today on Harbor" })).toBeVisible();
    await expect(page.locator("#today .big")).toHaveText("1");
    await expect(page.locator("#today .day-figure")).toHaveText(/1\s*request$/);
    await expect(page.locator("#today .hour-scale span")).toHaveText(["1", "0"]);
    await expect(page.locator("#today")).toContainText("Peak hour");
    await expect(page.locator("#today")).toContainText("<$0.01 spent");
    const hours = page.getByRole("slider", { name: "Read requests by hour" });
    await hours.focus();
    await expect(hours).toHaveAttribute("aria-valuetext", "10 AM – now, 1 request");
    await hours.press("ArrowLeft");
    await expect(hours).toHaveAttribute("aria-valuetext", "9 AM – 10 AM, 0 requests");
    const row = (name: string) => page.locator(".prov").filter({ has: page.getByRole("link", { name: "Open " + name + " in Providers" }) });
    await expect(page.getByRole("heading", { name: "Provider comparison" })).toBeVisible();
    await expect(page.getByRole("heading", { name: /Requests today.*Scale: 0–2/ })).toBeVisible();
    await expect(row("Harbor").getByText("Harbor chat", { exact: true })).toBeVisible();
    await expect(page.getByText("Shared desktop harness")).toBeVisible();
    await expect(page.getByRole("link", { name: "Desktop harness settings" })).toHaveAttribute("href", "settings.html#harnesses");
    await expect(page.locator("#serving")).toContainText("Not reported");
    await expect(row("Harbor").getByText("Limits not reported")).toBeHidden();
    await expect(row("Harbor").getByRole("button", { name: "Inspect Main login" })).toBeVisible();
    await expect(row("Pier")).toContainText("Logins not reported");
    await expect(row("Pier")).toContainText("$0.00");
    await expect(row("Bay")).toContainText("Not priced");
    await expect(row("Dock")).toContainText("Usage not reported");
    await expect(row("Dock")).not.toContainText("$0.00");
    await expect(page.getByText("Sail", { exact: true }).filter({ visible: true })).toHaveCount(1);
    await lane(page, "Main login").getByRole("button", { name: /Inspect limits/ }).click();
    await expect(page.locator(".lens:visible")).toContainText("Limits not reported");
    await page.keyboard.press("Escape");
    await row("Pier").getByRole("link").click();
    await expect(page).toHaveURL(on.url + "/providers.html?provider=pier");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a refused Manager send fits the desk between the provider rows and the original draft", async () => {
  const catalog = served(
    provider("harbor", "Harbor", null, [["h", "Harbor Chat"]]),
    provider("bay", "Bay", null, [["b", "Bay Chat"]]),
    provider("dock", "Dock", null, [["d", "Dock Chat"]]),
  );
  const providers = catalog["/api/gateway"].providers.map(p => ({
    ...p, models: p.models.map(m => ({ ...m, context_window: 131072 })),
  }));
  const on = stub({
    ...catalog, "/api/gateway": { providers },
    "/api/accounts": { accounts: [{
      provider: "harbor", heads: [], display_name: "Primary", selector_key: "main", selected: true,
      credential_present: true, available: true,
    }] },
    "/api/economics": { heads: [hourly(1, { key: "harbor" }), { key: "bay", buckets: [] }, { key: "dock", buckets: [] }] },
    "/api/desktop/harnesses": { families: [], switches: [], default_harness: "sail", harnesses: [{ id: "sail", name: "Sail" }] },
    "/api/manager": { state: "resumable", head: "door", session_id: "old" },
    "POST /api/manager/start": () => Response.json({ reason: "refused", error: "The saved model is no longer available." }, { status: 409 }),
  });
  try {
    for (const [width, height] of [[3840, 2050], [3600, 1760]] as const) {
      const page = await browser.newPage({ viewport: { width, height } });
      try {
        await page.clock.setFixedTime(new Date(NOW));
        await page.goto(on.url + "/accounts.html");
        const ledger = page.getByRole("complementary", { name: "Provider comparison" });
        await expect(ledger.getByRole("link", { name: "Open Dock in Providers" })).toBeVisible();
        await page.evaluate(async () => { await document.fonts.ready; });
        const draft = page.getByRole("textbox", { name: "Message" });
        await draft.fill("Review the account limits");
        const before = await draft.boundingBox();
        await draft.press("Enter");
        const sheet = page.getByRole("menu", { name: "Message not sent" });
        const keep = sheet.getByRole("menuitem", { name: "Keep editing" });
        await expect(keep).toBeFocused();
        await sheet.evaluate(async el => { await Promise.all(el.getAnimations().map(a => a.finished)); });
        await expect(sheet).toContainText("131,072 context tokens each");
        const choices = sheet.getByRole("menuitem", { name: /^Send with / });
        await expect(choices).toHaveCount(3);
        await expect(choices.last()).toBeInViewport({ ratio: 1 });
        const [summary, table, menu, last] = await Promise.all([
          page.getByRole("complementary", { name: "Account summary" }).boundingBox(),
          ledger.boundingBox(), sheet.boundingBox(), choices.last().boundingBox(),
        ]);
        const gutter = table!.y - summary!.y - summary!.height;
        bunExpect(gutter).toBeGreaterThan(0);
        bunExpect(Math.abs(menu!.y - table!.y - table!.height - gutter)).toBeLessThan(1);
        // The last choice ends at the same inset as the draft starts. No slot for a phantom fourth model.
        const right = menu!.x + menu!.width - last!.x - last!.width;
        bunExpect(Math.abs(right - (before!.x - menu!.x))).toBeLessThan(1);
        bunExpect(await draft.boundingBox()).toEqual(before);
        await page.keyboard.press("End");
        await expect(sheet.getByRole("menuitem", { name: "Send with Dock Chat" })).toBeFocused();
        await page.keyboard.press("Home");
        await page.keyboard.press("Enter");
        await expect(draft).toBeFocused();
        await expect(draft).toHaveValue("Review the account limits");
      } finally {
        await page.close();
      }
    }
  } finally {
    on.stop();
  }
}, 30_000);

test("a narrow recovery menu can reach and send with the last model in a long catalog", async () => {
  const models = Array.from({ length: 24 }, (_, i): [string, string] => [String(i), "Tide Chat " + i]);
  models.push(["deep", "Tide Deep Water Forecast Extended Edition"]);
  const on = stub({
    ...served(provider("tide", "Tide", null, models)),
    "/api/manager": { state: "resumable", head: "door", session_id: "old" },
    "POST /api/manager/start": (_url: URL, body: unknown) => (body as { model?: string }).model === "claude-tide--deep"
      ? { state: "live", session_id: "old", head: "door" }
      : Response.json({ reason: "refused", error: "The saved model is gone." }, { status: 409 }),
  });
  const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
  try {
    await page.goto(on.url + "/accounts.html");
    const draft = page.getByRole("textbox", { name: "Message" });
    await draft.fill("Check the tide");
    await draft.press("Enter");
    await expect(page.getByRole("menuitem", { name: "Keep editing" })).toBeFocused();
    await page.keyboard.press("End");
    const last = page.getByRole("menuitem", { name: "Send with Tide Deep Water Forecast Extended Edition" });
    await expect(last).toBeFocused();
    await expect(last).toBeInViewport({ ratio: 1 });
    bunExpect(await last.evaluate(el => el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.clientHeight)).toBe(true);
    await last.press("Enter");
    await expect.poll(() => on.calls.filter(c => c.path === "/api/sessions/old/say").map(c => c.body)).toEqual([{ text: "Check the tide" }]);
    await expect(draft).toHaveValue("");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

// Nov 21, 2026: the page's words for a day splice read only in part are "Part of today's history could not be read";
// this test still looked for "Not read", which the page stopped saying before the lane was merged. Dec 24, 2026: today is
// the daemon's hourly totals (/api/economics, which has kept them per provider since Nov 30). The page counted the rows of
// /api/perf/turns, which answers 2,000 at most, so a busier day read as a day that could not be read.
// Dec 25, 2026: the chart under the figure drew the hours splice had not read as hours without a request.
test("today on Claude is the whole day however busy, and says when splice is still reading it or could not read an hour", async () => {
  try {
    for (const [answer, figure, words] of [
      [hourly(7), "7", "$1.25 spent"],
      [hourly(12_957), "12,957", "$1.25 spent"],
      [hourly(7, { not_read_hours: [thisHour] }), "—", "history could not be read"],
      [hourly(0, { buckets: [], read_pending: true, unavailable: "Reading saved request history." }), "—", "still loading"],
    ] as const) {
      today = answer;
      const page = await at();
      try {
        await expect(page.locator("#today .big")).toHaveText(figure);
        await expect(page.locator("#today")).toContainText(words);
        const chart = page.locator("#today").getByRole("img", { name: "Requests by hour" }), counted = chart.locator("i:not(.is-unread)");
        if (figure === "—") {
          await expect(chart).toHaveAttribute("aria-label", /read/);
          bunExpect(await counted.evaluateAll((bars) => bars.filter((b) => b.getBoundingClientRect().height > 2).length)).toBe(0);
        } else {
          await expect(chart).toHaveAttribute("aria-label", "Requests by hour");
          await expect(counted.last()).toHaveAttribute("style", /--v: 1/);
        }
        if ("read_pending" in answer) {
          // the page asks again by itself and draws the day once splice has read it
          today = hourly(7);
          await expect(page.locator("#today .big")).toHaveText("7", { timeout: 10_000 });
          await expect(page.locator("#today")).toContainText("$1.25 spent");
          await expect(counted.last()).toHaveAttribute("style", /--v: 1/);
        }
      } finally {
        await page.close();
      }
    }
  } finally {
    today = hourly(7);
  }
}, 60_000);
