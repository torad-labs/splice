// Accounts (0.7.0 upgrades): prominent top-right Add account button with provider picker inside the Add glass,
// configurable mix-and-match multi-provider timeline (with Smart Default and localStorage persistence, per-provider
// ordering, and zero-Claude support), and first-run starter + filter-empty onboarding views.
import { afterAll, beforeAll, beforeEach, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, servedFamilies, stub, type Stub } from "./deck-stub.ts";

const HOUR = 3_600_000, NOW = Date.now(), sec = (ms: number) => Math.floor(ms / 1000);
const login = (head: string, provider: string, kind: string, label: string, name: string, over: Record<string, unknown> = {}) => ({
  provider, heads: [head], account_labels: { [head]: label }, kind, label, selector_key: label, display_name: name,
  email: `${label}@made-up.invalid`, ref: null, credential_present: true, identity_verified: true, can_rename: true, can_remove: true,
  edit_target: { kind: "pool", id: label }, plan: "pro", available: true, selected: false,
  five_hour_used_percent: 25, five_hour_reset_epoch_seconds: sec(NOW + 2 * HOUR),
  seven_day_used_percent: 40, seven_day_reset_epoch_seconds: sec(NOW + 48 * HOUR),
  observed_at_epoch_seconds: sec(NOW), ...over,
});

const ALL_ROWS = [
  login("claude", "anthropic", "client", "harbor", "Harbor Claude", { selected: true }),
  login("acme", "openai", "chatgpt-oauth", "north", "North GPT", { selected: true }),
  login("acme", "openai", "chatgpt-oauth", "south", "South GPT"),
  login("globex", "xai", "grok-oauth", "solo", "Solo Grok"),
];

const ALL_HEADS = [
  { key: "claude", label: "claude-splice" },
  { key: "acme", label: "claude-acme" },
  { key: "globex", label: "claude-globex" },
  { key: "kimi", label: "claude-kimi" },
  { key: "keyed", label: "claude-keyed" },
];
const ALL_REGISTRY = [
  { key: "claude", label: "claude-splice", family: "anthropic", authKind: "client" },
  { key: "acme", label: "claude-acme", family: "openai", authKind: "chatgpt-oauth" },
  { key: "globex", label: "claude-globex", family: "xai", authKind: "grok-oauth" },
  { key: "kimi", label: "claude-kimi", family: "moonshot", authKind: "kimi-oauth" },
  { key: "keyed", label: "claude-keyed", family: "deepseek", authKind: "api-key" },
];

let currentRows: unknown[] = ALL_ROWS;
let currentHeads = ALL_HEADS;
let currentRegistry = ALL_REGISTRY;

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": () => ({ heads: currentHeads }),
    "/api/gateway": () => servedFamilies(currentRegistry)["/api/gateway"],
    "/api/topology": () => servedFamilies(currentRegistry)["/api/topology"],
    "/api/models": { heads: [] },
    "/api/accounts": () => ({ accounts: currentRows }),
    "/api/auth/acme/order": { order: ["north", "south"], effective_order: ["north", "south"], next_target: "south", following_target: null },
    "PUT /api/auth/acme/order": { ok: true },
    "/api/economics": { heads: [] },
    "/api/sessions": { sessions: [] },
    "/api/keys": { keys: [{ name: "KEYED_API_KEY", head: "keyed", source: "keyring" }] },
    "POST /api/auth/openai/login": { id: "s-acme", state: "waiting", browser_url: "https://signin.example.invalid/acme" },
    "/api/auth/openai/login/s-acme": { id: "s-acme", state: "waiting", browser_url: "https://signin.example.invalid/acme" },
    "POST /api/auth/moonshot/login": { id: "s-kimi", state: "waiting", browser_url: "https://signin.example.invalid/kimi" },
    "/api/auth/moonshot/login/s-kimi": { id: "s-kimi", state: "waiting", browser_url: "https://signin.example.invalid/kimi" },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});
beforeEach(() => {
  currentRows = ALL_ROWS;
  currentHeads = ALL_HEADS;
  currentRegistry = ALL_REGISTRY;
  s.calls.length = 0;
});

const glass = (page: Page) => page.locator(".lens:not([hidden])");
const sent = (method: string, path: string) => s.calls.filter((c) => c.method === method && c.path === path);

test("Add account lives prominently in the top-right header and offers a provider picker inside its glass", async () => {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/accounts.html`);
    const addBtn = page.locator('header.head [data-act="add"]');
    await expect(addBtn).toBeVisible({ timeout: 10_000 });
    await expect(addBtn).toHaveText("Add account");
    await expect(addBtn).toHaveClass(/primary/);
    // old bottom footer button is gone
    await expect(page.locator(".lanes-foot")).toHaveCount(0);

    await addBtn.click();
    await expect(glass(page).locator("h3")).toHaveText("Add account");
    // shows login-capable providers (Claude, ChatGPT, Grok, Kimi), never API-key DeepSeek
    await expect(glass(page).locator(".add-pill")).toHaveCount(4);
    await expect(glass(page).locator(".add-pick")).not.toContainText("DeepSeek");
    await expect(glass(page).locator('.add-foot a[href="providers.html"]')).toBeVisible();

    // pick ChatGPT right inside the Add glass and start sign-in
    await glass(page).locator('.add-pill[data-key="openai"]').click();
    await expect(glass(page)).toContainText("A ChatGPT login");
    await glass(page).locator('[data-act="signin"]').click();
    await expect.poll(() => sent("POST", "/api/auth/openai/login").map((c) => c.body)).toEqual([{ intent: "add" }]);
    await expect(glass(page).locator("a", { hasText: "Open the sign-in page" })).toBeVisible();
  } finally {
    await page.close();
  }
}, 30_000);

test("multi-provider timeline defaults to all connected providers, mixes and matches via pills, persists, and orders per provider", async () => {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const page = await context.newPage();
  try {
    await page.goto(`${s.url}/accounts.html`);
    // Smart Default: all 4 accounts across Claude, ChatGPT, Grok are visible on the timeline
    await expect(page.locator(".lane")).toHaveCount(4, { timeout: 10_000 });
    await expect(page.locator("#kick")).toHaveText("All providers · 4 accounts");
    // provider badges appear when >1 provider is visible
    await expect(page.locator(".lane .prov-tag")).toHaveCount(4);

    // single-account provider (Grok) hides its drag grip; multi-account provider (ChatGPT) keeps it
    const grokLane = page.locator(".lane", { has: page.locator(".mark .nm", { hasText: "Solo Grok" }) });
    const southLane = page.locator(".lane", { has: page.locator(".mark .nm", { hasText: "South GPT" }) });
    await expect(grokLane.locator('[data-act="grip"]')).toHaveCount(0);
    await expect(southLane.locator('[data-act="grip"]')).toHaveCount(1);

    // 3-dots menu and drag handle sit inline right beside the account mark (not pinned to the far right edge)
    const inlineGeom = await southLane.evaluate((el) => {
      const mark = el.querySelector(".mark")!;
      const figs = mark.querySelector(".figs") || mark.querySelector(".who")!;
      const menu = mark.querySelector('[data-act="menu"]')!;
      const grip = mark.querySelector('[data-act="grip"]')!;
      const laneBox = el.getBoundingClientRect();
      const figsBox = figs.getBoundingClientRect();
      const menuBox = menu.getBoundingClientRect();
      const gripBox = grip.getBoundingClientRect();
      return {
        insideMark: mark.contains(menu) && mark.contains(grip),
        menuGapFromAccount: Math.round(menuBox.left - figsBox.right),
        gripGapFromMenu: Math.round(gripBox.left - menuBox.right),
        rightMarginToLaneEdge: Math.round(laneBox.right - gripBox.right),
        menuOpacity: Number(getComputedStyle(menu).opacity),
        gripOpacity: Number(getComputedStyle(grip).opacity),
      };
    });
    bunExpect(inlineGeom.insideMark).toBe(true);
    bunExpect(inlineGeom.menuGapFromAccount).toBeGreaterThanOrEqual(0);
    bunExpect(inlineGeom.menuGapFromAccount).toBeLessThan(48);
    bunExpect(inlineGeom.gripGapFromMenu).toBeGreaterThanOrEqual(0);
    bunExpect(inlineGeom.gripGapFromMenu).toBeLessThan(24);
    bunExpect(inlineGeom.rightMarginToLaneEdge).toBeGreaterThan(100);
    bunExpect(inlineGeom.menuOpacity).toBeGreaterThan(0);
    bunExpect(inlineGeom.gripOpacity).toBeGreaterThan(0);

    // per-provider order: Move to the top on South GPT writes to /api/auth/acme/order
    await southLane.locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: /Move to the top/ }).click();
    await expect.poll(() => sent("PUT", "/api/auth/acme/order").map((c) => c.body)).toEqual([{ order: ["south", "north"] }]);

    // mixer bar: click ChatGPT to focus on ChatGPT alone
    await page.locator('#mixer [data-prov="openai"]').click();
    await expect(page.locator(".lane")).toHaveCount(2);
    await expect(page.locator("#kick")).toHaveText("ChatGPT · 2 accounts");
    await expect(page.locator("#today .eyebrow")).toHaveText("Requests today on ChatGPT");
    await expect(page.locator(".lane .prov-tag")).toHaveCount(0);

    // mix and match: click Grok to show ChatGPT + Grok together
    await page.locator('#mixer [data-prov="xai"]').click();
    await expect(page.locator(".lane")).toHaveCount(3);
    await expect(page.locator("#kick")).toHaveText("ChatGPT + Grok · 3 accounts");

    // selection persists across reload in localStorage
    const saved = await page.evaluate(() => localStorage.getItem("splice.accounts.timeline"));
    bunExpect(JSON.parse(saved || "[]")).toEqual(["openai", "xai"]);
    await page.reload();
    await expect(page.locator(".lane")).toHaveCount(3, { timeout: 10_000 });
    await expect(page.locator("#kick")).toHaveText("ChatGPT + Grok · 3 accounts");

    // clicking a 0-account provider (Kimi) shows filter-empty with Add Kimi account & Show all providers
    await page.locator('#mixer [data-prov="all"]').click();
    await expect(page.locator(".lane")).toHaveCount(4);
    await page.locator('#mixer [data-prov="moonshot"]').click();
    await expect(page.locator(".filter-empty")).toBeVisible();
    await expect(page.locator(".filter-empty")).toContainText("No Kimi accounts yet");
    await page.locator('.filter-empty [data-empty-add="moonshot"]').click();
    await expect(glass(page)).toContainText("A Kimi login");
    await glass(page).locator('[data-act="close"]').click();
    await page.locator('.filter-empty [data-act="show-all"]').click();
    await expect(page.locator(".lane")).toHaveCount(4);
  } finally {
    await context.close();
  }
}, 30_000);

test("a user with zero Claude accounts sees their non-Claude accounts directly on the timeline", async () => {
  currentRows = [
    login("acme", "openai", "chatgpt-oauth", "north", "North GPT", { selected: true }),
    login("acme", "openai", "chatgpt-oauth", "south", "South GPT"),
  ];
  currentHeads = [{ key: "acme", label: "claude-acme" }];
  currentRegistry = [{ key: "acme", label: "claude-acme", family: "openai", authKind: "chatgpt-oauth" }];
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/accounts.html`);
    await expect(page.locator(".lane")).toHaveCount(2, { timeout: 10_000 });
    await expect(page.locator("#kick")).toHaveText("ChatGPT · 2 accounts");
    await expect(page.locator("#serving")).toContainText("North GPT");
    await expect(page.locator("#serving")).not.toContainText("No Claude account");
  } finally {
    await page.close();
  }
}, 30_000);

test("first-run with zero accounts renders the starter onboarding view with live provider sign-in and tool steps", async () => {
  currentRows = [];
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/accounts.html`);
    const starter = page.locator("#starter");
    await expect(starter).toBeVisible({ timeout: 10_000 });
    await expect(page.locator("#scale")).toBeHidden();
    await expect(page.locator("#lanes")).toBeHidden();
    await expect(starter).toContainText("Welcome to Splice");
    await expect(starter).toContainText("Sign in to a provider");
    await expect(starter).toContainText("Connect your coding tools");
    await expect(starter).toContainText("splice desktop on");
    await expect(starter.locator('a[href="providers.html"]').first()).toBeVisible();
    await expect(starter.locator('a[href="settings.html"]')).toBeVisible();
    await expect(page.locator("#serving")).not.toContainText("No Claude account");

    // clicking a provider starter card opens its real Add/Sign-in glass directly
    await starter.locator('[data-start-add="openai"]').click();
    await expect(glass(page)).toContainText("A ChatGPT login");
    await glass(page).locator('[data-act="signin"]').click();
    await expect.poll(() => sent("POST", "/api/auth/openai/login").map((c) => c.body)).toEqual([{ intent: "add" }]);
  } finally {
    await page.close();
  }
}, 30_000);

test("an unknown integration declares its own login and independent edit capabilities", async () => {
  const svc = stub({
    ...served(
      provider("river", "River", null, [], { auth_kind: "rental-keychain", account_login: "add" }),
      provider("lake", "Lake", null, [], { auth_kind: "opaque", account_login: null }),
    ),
    "/api/accounts": { accounts: [
      login("lake", "lake", "opaque", "fixed", "Read only", { can_rename: false, can_remove: false, edit_target: null }),
      login("river", "river", "rental-keychain", "alias", "Shared file", { can_remove: false }),
    ] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(svc.url + "/accounts.html");
    await expect(page.locator(".lane")).toHaveCount(2);
    await expect(page.locator('[data-add="river"]')).toBeVisible();
    await expect(page.locator('[data-add="lake"]')).toHaveCount(0);
    for (const [name, rename] of [["Read only", false], ["Shared file", true]] as const) {
      const row = page.locator(".lane", { hasText: name });
      await row.locator('[data-act="menu"]').click();
      await expect(page.getByRole("menuitem", { name: "Rename" })).toHaveCount(rename ? 1 : 0);
      await expect(page.getByRole("menuitem", { name: "Sign out" })).toHaveCount(0);
      await page.getByRole("menuitem", { name: "Inspect" }).click();
      await expect(glass(page).locator('[data-act="rename"]')).toHaveCount(rename ? 1 : 0);
      await expect(glass(page).locator('[data-act="signout"]')).toHaveCount(0);
      await glass(page).locator('[data-act="close"]').click();
    }
  } finally {
    await page.close();
    svc.stop();
  }
}, 30_000);

test("only selectable accounts participate in the saved order, even beside an empty native place", async () => {
  const first = login("acme", "openai", "opaque", "north", "First");
  const second = login("acme", "openai", "opaque", "south", "Second");
  const place = login("acme", "openai", "client", "empty", "Empty", { selector_key: "native:empty", credential_present: false, login_place: { route: "places", id: "empty" } });
  currentRows = [first, second, place];
  const get = "/api/auth/acme/order", put = "PUT " + get;
  const original = [s.answers[get], s.answers[put]];
  let saved = ["north", "south"];
  s.answers[get] = () => ({ order: saved, effective_order: [...saved, "other-slot"] });
  s.answers[put] = (_: URL, body: { order: string[] }) => {
    if (body.order.some(key => !saved.includes(key))) return Response.json({ error: "unknown slot" }, { status: 400 });
    saved = body.order;
    return { order: saved };
  };
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(s.url + "/accounts.html");
    await page.locator(".lane", { hasText: "Second" }).locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: "Move to the top" }).click();
    await expect.poll(() => saved).toEqual(["south", "north"]);
    await page.reload();
    await expect(page.locator(".lane .nm")).toHaveText(["Second", "First", "Empty"]);
    const empty = page.locator(".lane", { hasText: "Empty" });
    await expect(empty.locator('[data-act="grip"]')).toHaveCount(0);
    s.answers["POST /api/places/empty/login"] = { id: "place-login", state: "waiting", user_code: "PLACE-LOGIN" };
    await empty.locator('[data-act="signin"]').click();
    await expect(glass(page)).toContainText("PLACE-LOGIN");
  } finally {
    delete s.answers["POST /api/places/empty/login"];
    [s.answers[get], s.answers[put]] = original;
    await page.close();
  }
}, 30_000);

test("Day Deck theme renders multi-provider timeline, Add glass, and starter view cleanly with zero horizontal overflow", async () => {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, colorScheme: "light" });
  await context.addInitScript(() => localStorage.setItem("splice-console-theme", "day"));
  const page = await context.newPage();
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  try {
    await page.goto(`${s.url}/accounts.html`);
    await expect(page.locator(".lane")).toHaveCount(4, { timeout: 10_000 });
    bunExpect(await page.evaluate(() => document.documentElement.dataset.theme)).toBe("day");
    bunExpect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.locator('header.head [data-act="add"]').click();
    await expect(glass(page).locator(".add-pill")).toHaveCount(4);
    await glass(page).locator('[data-act="close"]').click();

    currentRows = [];
    await page.reload();
    await expect(page.locator("#starter")).toBeVisible({ timeout: 10_000 });
    bunExpect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    bunExpect(errors).toEqual([]);
  } finally {
    await context.close();
  }
}, 30_000);
