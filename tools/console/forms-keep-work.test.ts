// The console's forms lose nothing and take nothing away by surprise: a team server key minted once and shown until it
// is dismissed, a cap or a budget that a word cannot clear, an offboarding that names the keys it ends, a form that
// keeps its words while the page reads, a provider's add that ends with its glass, a shorter usage history that deletes
// for the value picked last, and MCP sharing written on splice.toml as it is now. Through the real pages against a stub
// daemon with made-up rows.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, stub, type Answer, type Stub } from "./deck-stub.ts";

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

async function on(at: Stub, path: string, work: (page: Page) => Promise<void>) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, reducedMotion: "reduce" });
  const page = await context.newPage();
  try {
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

/* ---------- the team server ---------- */
type Key = { prefix: string; person: string; source: string; revoked_at?: string };
function team(keys: Key[], answers: Record<string, Answer> = {}) {
  return stub({
    "GET /api/server/status": { enabled: true, running: true, listen: "127.0.0.1:3443", commands: ["claude-team"] },
    "GET /api/server/keys": () => ({ keys }),
    "GET /api/server/budgets": { budgets: [] },
    "GET /api/server/upstreams": { upstreams: [] },
    "GET /api/server/usage": { groups: [] },
    "GET /api/server/audit": { entries: [] },
    ...answers,
  });
}
const key = (prefix: string, person = "ada@team.example"): Key => ({ prefix, person, source: "operator" });

test("pressing Enter twice mints one key, and every minted key stays shown until it is dismissed", async () => {
  const first = Promise.withResolvers<void>();
  let made = 0;
  const at = team([], {
    "POST /api/server/keys": async () => {
      const n = ++made;
      if (n === 1) await first.promise;
      return Response.json({ key: `spk_secret_${n}` }, { status: 201 });
    },
  });
  await on(at, "server.html", async (page) => {
    const person = page.getByLabel("Person email"), shown = page.locator(".srv-banner");
    await person.fill("ada@team.example");
    await person.press("Enter");
    await person.press("Enter");
    first.resolve();
    await expect(shown).toHaveText([/ada@team\.example.*spk_secret_1/]);
    bunExpect(bodies(at, "POST", "/api/server/keys")).toEqual([{ person: "ada@team.example" }]);
    await person.fill("bob@team.example");
    await person.press("Enter");
    await expect(shown).toHaveText([/ada@team\.example.*spk_secret_1/, /bob@team\.example.*spk_secret_2/]);
    await shown.first().getByRole("button", { name: "Dismiss" }).click();
    await expect(shown).toHaveText([/bob@team\.example.*spk_secret_2/]);
  });
}, 30_000);

test("a cap that is not a whole number is asked for again, with nothing sent and nothing typed lost", async () => {
  const at = team([]);
  const path = "/api/server/people/ada%40team.example";
  await on(at, "server.html", async (page) => {
    await page.getByLabel("Member email").fill("ada@team.example");
    await page.getByLabel("In-flight cap").fill("0");
    await page.getByLabel("RPM cap").fill("abc");
    await page.getByRole("button", { name: "Set person" }).click();
    await expect(page.locator("#srvBody")).toContainText("RPM must be a whole number, 0 (no cap) or more");
    await expect(page.getByLabel("RPM cap")).toBeFocused();
    await expect(page.getByLabel("Member email")).toHaveValue("ada@team.example");
    await page.getByLabel("RPM cap").fill("30");
    await page.getByLabel("TPM cap").fill("0");
    await page.getByRole("button", { name: "Set person" }).click();
    await expect(page.locator("#srvBody")).toContainText("TPM must be a whole number, 1 or more");
    bunExpect(bodies(at, "PUT", path)).toEqual([]);
    await page.getByLabel("TPM cap").fill("");
    await page.getByRole("button", { name: "Set person" }).click();
    await expect(page.locator("#srvBody")).toContainText("Updated ada@team.example");
    bunExpect(bodies(at, "PUT", path)).toEqual([{ inflight: 0, rpm: 30 }]);
  });
}, 30_000);

test("a budget typed with its dollar sign is that amount, and words never clear a limit", async () => {
  const at = team([]);
  await on(at, "server.html", async (page) => {
    await page.getByLabel("Budget target").fill("ada@team.example");
    await page.getByLabel("Daily USD").fill("five");
    await page.getByRole("button", { name: "Set budget" }).click();
    await expect(page.locator("#srvBody")).toContainText("Daily must be an amount in USD above 0");
    await expect(page.getByLabel("Budget target")).toHaveValue("ada@team.example");
    bunExpect(bodies(at, "PUT", "/api/server/budgets")).toEqual([]);
    await page.getByLabel("Daily USD").fill("$5");
    await page.getByRole("button", { name: "Set budget" }).click();
    await expect(page.locator("#srvBody")).toContainText("Saved budget for ada@team.example");
    bunExpect(bodies(at, "PUT", "/api/server/budgets")).toEqual([{ scope: "person", name: "ada@team.example", action: "block", daily_usd: 5 }]);
  });
}, 30_000);

test("offboarding names the keys it revokes, and revokes them only on the yes", async () => {
  const keys = [key("spk_laptop"), key("spk_desk"), { ...key("spk_old"), revoked_at: "2026-12-01T10:00:00Z" }];
  const path = "/api/server/people/ada%40team.example/keys";
  const at = team(keys, {
    [`DELETE ${path}`]: () => { for (const k of keys) k.revoked_at ??= "2026-12-20T10:00:00Z"; return { revoked: 2 }; },
  });
  await on(at, "server.html", async (page) => {
    const row = page.locator(".srv-panel", { hasText: "People & Teams" }).locator(".srv-row");
    const offboard = row.getByRole("button", { name: "Offboard" });
    await offboard.click();
    await expect(row).toContainText("Revokes 2 active keys: spk_laptop, spk_desk.");
    await expect(row).not.toContainText("spk_old");
    await row.getByRole("button", { name: "Cancel" }).click();
    await expect(row).toContainText("2 active keys");
    await expect(row).not.toContainText("Revokes");
    bunExpect(bodies(at, "DELETE", path)).toEqual([]);
    await offboard.click();
    await expect(row).toContainText("Revokes 2 active keys");
    await offboard.click();
    await expect(page.locator("#srvBody")).toContainText("Offboarded ada@team.example");
    await expect(row).toContainText("0 active keys");
  });
}, 30_000);

test("words typed while the server page reads stay in their field, which stays focused", async () => {
  const late = Promise.withResolvers<void>(), asked = Promise.withResolvers<void>();
  const at = team([key("spk_laptop")]);
  await on(at, "server.html", async (page) => {
    await expect(page.locator("#srvBody")).toContainText("No admin actions recorded yet");
    at.answers["GET /api/server/audit"] = async () => {
      asked.resolve();
      await late.promise;
      return { entries: [{ ts: "2026-12-20T10:00:00Z", actor: "ops@team.example", action: "key.revoke", target: "spk_other" }] };
    };
    await read(page);
    await asked.promise;
    await page.getByLabel("Person email").fill("bob@team");
    late.resolve();
    await expect(page.locator("#srvBody")).toContainText("key.revoke · spk_other");
    await expect(page.getByLabel("Person email")).toBeFocused();
    await page.keyboard.type(".example");
    await expect(page.getByLabel("Person email")).toHaveValue("bob@team.example");
  });
}, 30_000);

/* ---------- adding a provider ---------- */
const KEYED = { name: "deepseek", requires_key: true, head_key: "deepseek", asks: [] };
const LOGIN = { name: "codex", requires_key: false, head_key: "codex", asks: [] };

test("an add left while splice is still starting it is ended there, and its key is never saved", async () => {
  const started = Promise.withResolvers<void>(), arrived = Promise.withResolvers<void>();
  const at = stub({
    ...served(provider("acme-co", "Acme", null, [["acme-one", "Acme One"]])),
    "/api/add/profiles": { profiles: [KEYED] },
    "POST /api/add": async () => { arrived.resolve(); await started.promise; return { id: "add-1", sign_in_by: "key", key_env: "DEEPSEEK_API_KEY" }; },
  });
  await on(at, "providers.html?open=add", async (page) => {
    await glass(page).getByRole("button", { name: "DeepSeek" }).click();
    await glass(page).getByPlaceholder("API key").fill("made-up-key");
    await glass(page).getByRole("button", { name: "Verify and add" }).click();
    await arrived.promise;
    await glass(page).getByRole("button", { name: "Back" }).click();
    started.resolve();
    await expect.poll(() => at.calls.filter((c) => c.method !== "GET" && /^\/api\/(add|keys)/.test(c.path)).map((c) => `${c.method} ${c.path}`)).toEqual(["POST /api/add", "DELETE /api/add/add-1"]);
  });
}, 30_000);

test("closing the add during its sign-in ends it, and the page goes on reading", async () => {
  const waiting = { id: "add-2", sign_in: { state: "waiting", browser_url: null } };
  const one = provider("acme-co", "Acme", null, [["acme-one", "Acme One"]]), two = provider("beta-co", "Beta", null, [["beta-one", "Beta One"]]);
  const at = stub({
    ...served(one),
    "/api/add/profiles": { profiles: [LOGIN] },
    "POST /api/add": { id: "add-2", sign_in_by: "login" },
    "POST /api/add/add-2/login": waiting,
    "GET /api/add/add-2": waiting,
  });
  await on(at, "providers.html?open=add", async (page) => {
    await glass(page).getByRole("button", { name: "ChatGPT" }).click();
    await glass(page).getByRole("button", { name: "Sign in" }).click();
    await expect.poll(() => bodies(at, "GET", "/api/add/add-2")).not.toEqual([]);
    await glass(page).getByRole("button", { name: "Close" }).click();
    await expect.poll(() => bodies(at, "DELETE", "/api/add/add-2")).toEqual([null]);
    Object.assign(at.answers, served(one, two));
    await read(page);
    await expect(page.locator("#pvEyebrow")).toContainText("2 providers");
  });
}, 30_000);

/* ---------- settings ---------- */
test("a shorter usage history asks for the value picked last, and deletes for that one alone", async () => {
  const seven = Promise.withResolvers<void>(), fourteen = Promise.withResolvers<void>();
  const at = stub({
    "/api/history": async (url: URL) => {
      const days = url.searchParams.get("days");
      if (days) await (days === "7" ? seven : fourteen).promise;
      return days
        ? { cut: { bytes: 5_000_000, turns: Number(days) * 100, cutoff_epoch_ms: Number(days) } }
        : { window: { days: 35, forever: false }, held: { bytes: 9_000_000, turns: 5_000, oldest_epoch_ms: 1 } };
    },
    "PUT /api/history": {},
  });
  await on(at, "settings.html#data", async (page) => {
    const row = glass(page).locator('[data-item="history"]');
    const landed = page.waitForResponse((r) => r.url().endsWith("days=7"));
    await row.locator('button.notch-stop[title="7 days"]').click();
    await row.locator('button.notch-stop[title="14 days"]').click();
    seven.resolve();
    await (await landed).finished();
    fourteen.resolve();
    await expect(row.locator(".lr-ask")).toContainText(["1,400 requests"]);
    await expect(row.locator(".lr-ask")).toHaveCount(1);
    await row.getByRole("button", { name: "Delete" }).click();
    await expect.poll(() => bodies(at, "PUT", "/api/history")).toEqual([{ days: 14, delete_before_epoch_ms: 14 }]);
  });
}, 30_000);

test("MCP sharing is written on splice.toml as it is now, and nothing is written when it cannot be read", async () => {
  let disk: () => unknown = () => ({ topology: { daemon: { control_port: 4100 }, heads: {} } });
  const at = stub({
    "GET /api/topology": () => disk(),
    "PUT /api/topology": { ok: true, findings: [], restart_required: false },
  });
  await on(at, "settings.html#mcp", async (page) => {
    const row = glass(page).locator('[data-item="mcpShare"]');
    await expect(row.getByRole("radio", { name: "Shared" })).toHaveAttribute("aria-checked", "true");
    disk = () => Response.json({ error: "splice.toml does not parse" }, { status: 500 });
    await row.getByRole("radio", { name: "Per session" }).click();
    await expect(row).toContainText("splice.toml does not parse");
    bunExpect(bodies(at, "PUT", "/api/topology")).toEqual([]);
    // the port was changed in the file after this page read it
    disk = () => ({ topology: { daemon: { control_port: 4200 }, heads: {} } });
    await row.getByRole("radio", { name: "Per session" }).click();
    await expect.poll(() => bodies(at, "PUT", "/api/topology")).toEqual([{ topology: { daemon: { control_port: 4200, mcp_share: false }, heads: {} } }]);
  });
}, 30_000);
