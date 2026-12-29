// The console says what splice said and no more, on Accounts, Providers, Server and Settings: a login's own hold, an
// order it could not read, a figure below a dollar, a count nobody gave, a word for the right setting. And a press that
// is cancelled, refused or incomplete changes nothing and says what is missing. Through the real pages against a stub
// daemon with made-up rows.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type BrowserContextOptions, type Page } from "@playwright/test";
import { launch, provider, served, stub, type Answer, type Stub } from "./deck-stub.ts";

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

const NOW = Date.now(), HOUR = 3_600_000, sec = (ms: number) => Math.floor(ms / 1000);
async function on(at: Stub, path: string, work: (page: Page) => Promise<void>, before?: (page: Page) => Promise<unknown>, more: BrowserContextOptions = {}) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, reducedMotion: "reduce", ...more });
  const page = await context.newPage();
  try {
    await before?.(page);
    await page.goto(`${at.url}/${path}`);
    await work(page);
  } finally {
    await context.close();
    at.stop();
  }
}
const bodies = (at: Stub, method: string, path: string) => at.calls.filter((c) => c.method === method && c.path === path).map((c) => c.body);
const read = (page: Page) => page.evaluate(() => { dispatchEvent(new Event("splice:signed-in")); });
const glass = (page: Page) => page.locator(".lens:not([hidden])").first();
const down = () => Response.json({ error: "busy" }, { status: 503 });

/* ---------- Accounts ---------- */
const login = (label: string, over: Record<string, unknown> = {}) => ({
  provider: "anthropic", heads: ["claude"], account_labels: { claude: label }, kind: "client", label, selector_key: label,
  display_name: label, email: `${label}@made-up.invalid`, ref: null, credential_present: true, can_rename: true, can_remove: true,
  edit_target: { kind: "pool", id: label }, plan: "max", available: true, selected: false, ...over,
});
const ORDER = "/api/auth/claude/order";
function accounts(rows: () => unknown[], order: string[], answers: Record<string, Answer> = {}) {
  return stub({
    ...served(
      provider("anthropic", "Claude", "anthropic", [], { auth_kind: "client" }, ["claude"]),
      provider("openai", "ChatGPT", "openai", [], { auth_kind: "chatgpt-oauth" }, ["acme"]),
    ),
    "/api/accounts": () => ({ accounts: rows() }),
    [ORDER]: { order, effective_order: order, next_target: null, following_target: null },
    ...answers,
  });
}
const lane = (page: Page, name: string) => page.locator(".lane", { has: page.locator(".mark .nm", { hasText: name }) });
const lanes = (page: Page) => page.locator(".lane .mark .nm");

test("a login the pool holds past its limit's reset says when the hold ends", async () => {
  const until = NOW + 50 * HOUR;
  const full = login("dock", { seven_day_used_percent: 100, seven_day_reset_epoch_seconds: sec(NOW + HOUR) });
  const at = accounts(() => [], [], {
    "/api/accounts": { accounts: [login("harbor", { selected: true }), full], head_pools: { claude: { account_pool: { accounts: [{ label: "dock", blocked_until_epoch_seconds: sec(until) }] } } } },
  });
  await on(at, "accounts.html", async (page) => {
    const day = await page.evaluate((ms) => new Date(ms).toLocaleDateString("en-US", { weekday: "short" }), until);
    await expect(lane(page, "dock")).toContainText(`back ${day}`);
  });
}, 30_000);

test("with several logins and no order read, no login is called serving", async () => {
  const at = accounts(() => [login("harbor"), login("dock")], [], { [ORDER]: down });
  await on(at, "accounts.html", async (page) => {
    await expect(page.locator("#serving")).toContainText("Splice did not say which account is serving.");
    await expect(page.locator("#lanes")).not.toContainText("serving now");
  });
}, 30_000);

test("a login at a limit with no reset time is not called ready in the right rail", async () => {
  const at = accounts(() => [login("north", { provider: "openai", heads: ["acme"], account_labels: { acme: "north" }, available: false })], []);
  await on(at, "accounts.html", async (page) => {
    await expect(page.locator(".rail-r .acct[data-id]")).toContainText("at a limit");
  });
}, 30_000);

test("an order splice refused does not come back when the lanes are filtered", async () => {
  let read503 = false;
  const at = accounts(() => [], ["harbor", "dock"], {
    "/api/accounts": () => (read503 ? down() : { accounts: [login("harbor", { selected: true }), login("dock")] }),
    [`PUT ${ORDER}`]: () => { read503 = true; return Response.json({ error: "order is locked" }, { status: 409 }); },
  });
  await on(at, "accounts.html", async (page) => {
    await lane(page, "dock").locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: "Move to the top" }).click();
    await expect(page.locator(".lane-sv", { hasText: "order is locked" })).toHaveCount(1);
    await page.locator('.pm-pill[data-prov="anthropic"]').click();
    await expect(lanes(page)).toHaveText(["harbor", "dock"]);
  });
}, 30_000);

test("a drag the browser cancels saves nothing, and a login that arrived during it shows afterwards", async () => {
  const rows = [login("harbor", { selected: true }), login("dock")], order = ["harbor", "dock"];
  const at = accounts(() => rows, order);
  await on(at, "accounts.html", async (page) => {
    const broke: string[] = [];
    page.on("pageerror", (e) => broke.push(e.message));
    const grip = (await lane(page, "harbor").locator('[data-act="grip"]').boundingBox())!;
    const x = grip.x + grip.width / 2, y = grip.y + grip.height / 2, height = (await lane(page, "harbor").boundingBox())!.height;
    await page.mouse.move(x, y);
    await page.mouse.down();
    await page.mouse.move(x, y + height);
    rows.push(login("pier")); order.push("pier");
    const landed = page.waitForResponse((r) => r.url().endsWith(ORDER));
    await read(page);
    await (await landed).finished();
    await page.mouse.move(x, y + height * 1.1);
    await expect(lanes(page)).toHaveText(["harbor", "dock"]);
    await page.locator("#lanes").dispatchEvent("pointercancel");
    await expect(lanes(page)).toHaveText(["harbor", "dock", "pier"]);
    await page.mouse.up();
    bunExpect([broke, bodies(at, "PUT", ORDER)]).toEqual([[], []]);
  });
}, 30_000);

test("the last hour of a day with 25 hours is on the chart its total counts", async () => {
  // 11:30 PM on the day the clocks went back in Chicago
  const late = Date.parse("2026-11-01T23:30:00-06:00");
  const at = accounts(() => [login("harbor", { selected: true })], [], {
    "/api/economics": { heads: [{ key: "anthropic", buckets: [{ hour: late - HOUR / 2, turns: 7, cost_usd: 1 }], not_read_hours: [] }] },
  });
  await on(at, "accounts.html", async (page) => {
    await expect(page.locator("#today .big")).toHaveText("7");
    await expect(page.locator("#today .bars i")).toHaveCount(25);
    await expect(page.locator("#today .bars i").last()).toHaveAttribute("style", /--v: 1/);
  }, (page) => page.clock.setFixedTime(new Date(late)), { timezoneId: "America/Chicago" });
}, 30_000);

test("where the page cannot copy, the login is left selected to copy by hand", async () => {
  const at = accounts(() => [login("harbor", { selected: true })], []);
  await on(at, "accounts.html", async (page) => {
    await lane(page, "harbor").locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: "Copy login" }).click();
    await expect(page.locator(".comp-context")).toContainText("Could not copy. The login is selected");
    await expect.poll(() => page.evaluate(() => String(getSelection()))).toBe("harbor@made-up.invalid");
  }, (page) => page.addInitScript(() => { Object.defineProperty(navigator, "clipboard", { value: undefined }); }));
}, 30_000);

/* ---------- Providers ---------- */
test("small costs add up, the median is over every request, cache is a share of input, and hidden is not signed out", async () => {
  const rows: Record<string, number[]> = { one: [100, 100, 100], two: [900] };
  const at = stub({
    ...served(
      provider("one", "First", null, [["a", "A"]]), provider("two", "Second", null, [["b", "B"]]),
      provider("three", "Third", null, [], { total_count: 2, served_count: 0, mode: "none" }),
    ),
    "/api/perf/turns": (url: URL) => {
      const times = rows[url.searchParams.get("head")!] ?? [];
      return url.searchParams.get("n") === "1"
        ? { heads: [{ usage: { totals: { requests: times.length, cost_usd: times.length ? 0.4 : 0 } } }] }
        : { heads: [{ truncated: false, rows: times.map((total) => ({ ts: Date.now() - HOUR, outcome: "ok", total, in_tokens: 100, cached_tokens: 80 })) }] };
    },
  });
  await on(at, "providers.html", async (page) => {
    const figure = (name: string) => page.locator(".pv-fig", { hasText: name }).locator("b");
    await expect(figure("At API prices")).toHaveText("$0.80");
    await expect(figure("Median response time")).toHaveText("0.1 s");
    await page.locator('[data-key="one"]').click();
    await expect(glass(page).locator('[data-item="day"] .lr-figs div', { hasText: "Cache hit rate" })).toContainText("80%");
    await page.keyboard.press("Escape");
    await page.locator('[data-key="three"]').click();
    await expect(glass(page)).toContainText("Every model is hidden in Gateway");
    await expect(glass(page)).not.toContainText("signed in");
  });
}, 30_000);

test("the day's figures name the provider whose day could not be read", async () => {
  const at = stub({
    ...served(provider("one", "First", null, [["a", "A"]]), provider("two", "Second", null, [["b", "B"]])),
    "/api/perf/turns": (url: URL) => (url.searchParams.get("head") === "two" ? down() : { heads: [{ truncated: false, rows: [{ ts: Date.now() - HOUR, outcome: "ok", total: 100 }] }] }),
  });
  await on(at, "providers.html", async (page) => {
    await expect(page.locator(".pv-fig", { hasText: "Median response time" })).toContainText("24 h, without Second");
  });
}, 30_000);

test("adding a provider by a device code shows the code, and the one that replaces it", async () => {
  let code = "AAAA-1111";
  const session = () => ({ id: "add-1", sign_in_by: "login", sign_in: { state: "waiting", user_code: code, verification_uri: `${at.url}/api/provider-page` } });
  const at: Stub = stub({
    ...served(provider("one", "First", null, [["a", "A"]])),
    "/api/add/profiles": { profiles: [{ name: "kimi", requires_key: false, head_key: "kimi", asks: [] }] },
    "POST /api/add": session, "POST /api/add/add-1/login": session, "GET /api/add/add-1": session,
  });
  await on(at, "providers.html?open=add", async (page) => {
    await glass(page).getByRole("button", { name: "Kimi" }).click();
    await glass(page).getByRole("button", { name: "Sign in" }).click();
    await expect(glass(page).locator(".sign-code")).toHaveText("AAAA-1111");
    code = "BBBB-2222";
    await expect(glass(page).locator(".sign-code")).toHaveText("BBBB-2222");
    await glass(page).getByRole("button", { name: "Cancel" }).click();
    await expect(glass(page).locator(".sv")).toContainText("Cancelled");
    await expect(glass(page).getByRole("button", { name: "Sign in" })).toBeVisible();
  });
}, 30_000);

test("an answer sent as blocks is read, and a price on a plan is never the best cost", async () => {
  const at = stub({
    ...served(provider("one", "First", null, [["a", "A"]]), provider("two", "Second", null, [["b", "B"]])),
    "POST /api/playground": (_u: URL, body: unknown) => ({ response: { status: 200, body: (body as { head: string }).head === "one"
      ? { choices: [{ message: { content: [{ type: "text", text: "Three " }, { type: "text", text: "tides." }] } }] }
      : { raw: 'data: {"type":"response.output_text.delta","delta":"Two."}\n\ndata: {"type":"response.completed","response":{"usage":{"input_tokens":3,"output_tokens":2}}}\n\n' } } }),
    "/api/perf/price": { cost_usd: null, plan_value_usd: 0.02 },
  });
  await on(at, "providers.html?open=compare", async (page) => {
    await glass(page).getByLabel("Prompt").fill("How many tides?");
    await glass(page).getByLabel("Prompt").press("Enter");
    const answers = glass(page).locator('[data-item="answers"]');
    await expect(answers).toContainText("2 of 2 answered");
    await expect(answers).toContainText("Three tides.");
    await expect(answers.locator("b", { hasText: "$0.020 · plan" })).not.toHaveClass(/best/);
  }, (page) => page.addInitScript(() => localStorage.setItem("splice.compare.models", '["one|a","two|b"]')));
}, 30_000);

/* ---------- the team server ---------- */
const server = (answers: Record<string, Answer> = {}) => stub({
  "GET /api/server/status": { enabled: true, running: true, listen: "0.0.0.0:3443", commands: ["claude-team"] },
  "GET /api/server/keys": { keys: [] }, "GET /api/server/budgets": { budgets: [] }, "GET /api/server/upstreams": { upstreams: [] },
  "GET /api/server/usage": { groups: [] }, "GET /api/server/audit": { entries: [] }, ...answers,
});

test("every server form says which field it still needs, and sends nothing", async () => {
  const at = server();
  await on(at, "server.html", async (page) => {
    const body = page.locator("#srvBody"), press = (name: string) => page.getByRole("button", { name, exact: true }).click();
    await page.getByLabel("Person email").fill("  ");
    await press("Mint key");
    await expect(body).toContainText("Enter who the key is for");
    await page.getByLabel("Member team").fill("core");
    await press("Set person");
    await expect(body).toContainText("Enter the person to set");
    await expect(page.getByLabel("Member team")).toHaveValue("core");
    await press("Set team");
    await expect(body).toContainText("Enter the team name");
    await press("Set budget");
    await expect(body).toContainText("Enter the person or team the budget is for");
    await page.getByLabel("Budget target").fill("core");
    await press("Set budget");
    await expect(body).toContainText("Enter a daily or a monthly amount");
    await press("Import key");
    await page.getByLabel("Import person email").fill("ada@team.example");
    await page.getByLabel("Import key prefix").fill("ri_Ab12Cd");
    await press("Import hash");
    await expect(body).toContainText("Enter the SHA-256 hash");
    await expect(page.getByLabel("Import key prefix")).toHaveValue("ri_Ab12Cd");
    bunExpect(at.calls.filter((c) => c.method !== "GET" && c.path.startsWith("/api/server/"))).toEqual([]);
  });
}, 30_000);

test("the snippets for a team never point a teammate at their own machine", async () => {
  await on(server(), "server.html", async (page) => {
    await page.getByRole("button", { name: "Team onboarding" }).click();
    await expect(page.locator(".srv-onboard")).toContainText("splice login http://YOUR-SERVER:3443");
    await expect(page.locator(".srv-onboard")).toContainText("Replace YOUR-SERVER with the name or address your team reaches this machine by.");
    await expect(page.locator(".srv-onboard")).not.toContainText("localhost");
  });
}, 30_000);

test("usage shows the grouping picked last, whichever answer comes last", async () => {
  const late = Promise.withResolvers<void>();
  const at = server({
    "GET /api/server/usage": async (url: URL) => {
      const by = url.searchParams.get("by");
      if (by === "model") await late.promise;
      return { groups: [{ key: `one ${by}`, requests: 1 }] };
    },
  });
  await on(at, "server.html", async (page) => {
    const usage = page.locator(".srv-panel", { hasText: "Usage · 7 d" });
    await expect(usage).toContainText("one person");
    await usage.getByRole("button", { name: "model" }).click();
    await expect(usage).toContainText("Loading usage by model…");
    await usage.getByRole("button", { name: "team" }).click();
    await expect(usage).toContainText("one team");
    const landed = page.waitForResponse((r) => r.url().includes("by=model"));
    late.resolve();
    await (await landed).finished();
    await expect(usage).not.toContainText("one model");
    await expect(usage).toContainText("one team");
  });
}, 30_000);

/* ---------- Settings ---------- */
const knob = (value: unknown, disposition = "live") => ({ value, scope: "default", disposition, editable: true });
function settings(answers: Record<string, Answer> = {}) {
  return stub({
    ...served(provider("acme", "Acme", null, [["a", "A"]], {}, ["day", "night"])),
    "/api/heads": { heads: [{ key: "day", label: "claude-day", gate: { inflight: 0 } }, { key: "night", label: "claude-night", gate: { inflight: 0 } }] },
    "/api/config": { effective: {}, layers: { perHead: {} }, knobs: { maxInflight: knob(12), verbosity: knob("high", "restart"), telemetryPrometheusEnabled: knob(false) } },
    "/api/daemon/restart": { status: "idle" },
    ...answers,
  });
}
const peaks = (url: URL) => {
  const head = url.searchParams.get("head")!;
  return { heads: [{ key: head, at_once: { peak: 5, at: NOW } }] };
};

test("two commands of one provider keep a peak and a limit each", async () => {
  await on(settings({ "/api/perf/turns": peaks }), "settings.html", async (page) => {
    await expect(page.locator('.gl[data-gate="day"]')).toHaveText(/Acme · claude-day\s*5 of 12/);
    await expect(page.locator('.gl[data-gate="night"]')).toHaveText(/Acme · claude-night\s*5 of 12/);
    await expect(page.locator('[data-part="gates"] .pt-fig')).toContainText(/^5/);
  });
}, 30_000);

test("a peak splice did not give is a dash, not zero", async () => {
  const at = settings({ "/api/perf/turns": (url: URL) => (url.searchParams.get("head") === "night" ? down() : peaks(url)) });
  await on(at, "settings.html", async (page) => {
    await expect(page.locator('.gl[data-gate="day"]')).toContainText("5 of 12");
    await expect(page.locator('.gl[data-gate="night"]')).toContainText("— of 12");
    await page.locator('.gl[data-gate="night"]').click();
    await expect(glass(page)).toContainText("Peak today: not read");
  });
}, 30_000);

test("Restart now asks first when splice does not say what is running", async () => {
  const at = settings();
  await on(at, "settings.html#splice", async (page) => {
    const row = glass(page).locator('[data-item="restart"]');
    await expect(row).toContainText("0 running");
    at.answers["/api/heads"] = down;
    await row.getByRole("button", { name: "Restart now" }).click();
    await expect(row.locator(".lr-ask")).toContainText("Splice did not say what is running. Restarting may interrupt requests.");
    bunExpect(bodies(at, "POST", "/api/daemon/restart")).toEqual([]);
    await row.locator(".lr-ask").getByRole("button", { name: "Restart now" }).click();
    await expect.poll(() => bodies(at, "POST", "/api/daemon/restart")).toEqual([{}]);
  });
}, 30_000);

test("a change that waits for a restart is worded as its own setting words it", async () => {
  await on(settings(), "settings.html#splice", async (page) => {
    await expect(glass(page).locator('[data-item="restart"] .ch')).toHaveText(/ChatGPT response size\s*Long/);
  }, (page) => page.addInitScript(() => sessionStorage.setItem("splice-settings-at-restart", '[{"key":"verbosity","cmd":null,"to":"high"}]')));
}, 30_000);

test("search finds the monitoring settings and opens Advanced on them", async () => {
  await on(settings(), "settings.html", async (page) => {
    await expect(page.locator('.gl[data-gate="day"]')).toBeVisible();
    await page.keyboard.press("/");
    await page.getByLabel("Search settings").fill("prometheus");
    await page.locator(".find-list button", { hasText: "Prometheus metrics" }).click();
    await expect(page.locator('.lens:not(.find):not([hidden]) [data-item="telemetryPrometheusEnabled"]')).toBeVisible();
  });
}, 30_000);

test("a rule being typed outlives other changes to the rules, and Reset takes back a value kept in Desktop", async () => {
  let effective: unknown = { allow: ["$defaults", "Allow unit tests"] };
  const policy = () => ({ groups: [{ id: "code", title: "Code", keys: [
    { key: "autoModeRules", label: "Auto mode rules", description: "", type: "auto_mode_rules", default: null, effective, override: null, overridden: false },
  ] }], restart_required: false });
  const at = settings({
    "GET /api/desktop/policy": policy,
    "PATCH /api/desktop/policy": () => { effective = null; return policy(); },
  });
  await on(at, "settings.html#desktop", async (page) => {
    const rules = glass(page).locator('[data-item="dp:autoModeRules"]');
    await rules.getByRole("button", { name: "Configure rules" }).click();
    await rules.getByLabel("Add Hard deny rule").fill("Never read keys");
    await rules.getByRole("button", { name: "Remove" }).click();
    await expect(rules.getByLabel("Add Hard deny rule")).toHaveValue("Never read keys");
    await rules.getByRole("button", { name: "Discard changes" }).click();
    await expect(rules).toContainText("Allow unit tests");
    bunExpect(bodies(at, "PATCH", "/api/desktop/policy")).toEqual([]);
    await rules.getByRole("button", { name: "Reset to default" }).click();
    await expect(rules).not.toContainText("Allow unit tests");
    bunExpect(bodies(at, "PATCH", "/api/desktop/policy")).toEqual([{ autoModeRules: null }]);
    await expect(rules.getByLabel("Add Hard deny rule")).toHaveValue("Never read keys");
  });
}, 30_000);
