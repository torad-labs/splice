// One unnamed login carries one name on every page (console-wide naming: a login nobody named reads
// "Account", told apart from the others by one ordinal from one order). The order is the daemon's accounts list, counted over
// every unnamed login in it, whatever page names them and however that page groups them; where only one login is unnamed it
// reads plain "Account"; a login a person named keeps its name. Through the real Accounts page (its Night Deck lanes and right rail; the Usage cases went with the Usage page) against one stub
// daemon, which holds two unnamed logins on one command and a third on another provider, so a page that numbers per provider
// or per list reads differently from one that numbers over the whole roster.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../gate/src/lib/repo.ts";
import { launchBrowser } from "../lib/browser.ts";
import { servedFamilies } from "./deck-stub.ts";

const consoleDir = join(layout().repoRoot, "app/src/main/resources/console");
const now = Date.now();
const sec = (ms: number) => Math.floor(ms / 1000);
const HOUR = 3_600_000;
const win = { five_hour_used_percent: 10, five_hour_reset_epoch_seconds: sec(now + 2 * HOUR), five_hour_window_seconds: 18_000,
  seven_day_used_percent: 20, seven_day_reset_epoch_seconds: sec(now + 50 * HOUR), seven_day_window_seconds: 604_800, observed_at_epoch_seconds: sec(now - 60_000) };
const login = <E extends { heads: string[] }>(ref: string, name: string, extra: E) => ({
  label: ref, display_name: name, ref, selector_key: ref, account_labels: {}, label_default: name === "Account", kind: "client",
  credential_present: true, identity_verified: true, can_rename: true, ...win, ...extra,
});
// the daemon's order: two unnamed on claude, a named one, then an unnamed on codex
const ROSTER = [
  login("aaaa1111", "Account", { heads: ["claude"], provider: "anthropic", account_labels: { claude: "aaaa1111" } }),
  login("bbbb2222", "Work", { heads: ["claude"], provider: "anthropic", account_labels: { claude: "bbbb2222" }, label_default: false }),
  login("cccc3333", "Account", { heads: ["claude"], provider: "anthropic", account_labels: { claude: "cccc3333" } }),
  login("dddd4444", "Account", { heads: ["codex"], provider: "openai", account_labels: { codex: "dddd4444" } }),
];
const answers: Record<string, unknown> = {
  "/api/status": { registry: [{ key: "claude", label: "claude-splice", family: "anthropic", authKind: "client" }, { key: "codex", label: "codex", family: "openai", authKind: "oauth" }] },
  "/api/accounts": { accounts: ROSTER, head_pools: {} },
  "/api/keys": { keys: [] },
  "/api/budgets": { budgets: [] },
  "/api/models": { heads: [] },
  "/api/heads": { heads: [{ key: "claude", label: "claude-splice" }, { key: "codex", label: "codex" }] },
  ...servedFamilies([{ key: "claude", family: "anthropic", authKind: "client" }, { key: "codex", family: "openai", authKind: "oauth" }]),
  "/api/sessions": { sessions: [] },
  "/api/economics": { heads: [] },
};
const server = Bun.serve({
  port: 0,
  fetch(req) {
    const path = new URL(req.url).pathname;
    if (path in answers) return Response.json(answers[path]);
    if (/^\/api\/auth\/[^/]+\/order$/.test(path)) return Response.json({ order: [], effective_order: ROSTER.filter((r) => r.heads[0] === path.split("/")[3]).map((r) => r.label), next_target: null, following_target: null });
    if (path === "/api/perf/turns") {
      const url = new URL(req.url), head = url.searchParams.get("head"), held = Number(url.searchParams.get("n"));
      const totals = { key: "totals", requests: 0, input_tokens: 0, cached_tokens: 0, output_tokens: 0, cost_usd: null, plan_requests: 0, plan_value_usd: null,
        unpriced_uncounted_requests: 0, unpriced_undeclared_requests: 0, unpriced_local_requests: 0, unanswered_requests: 0 };
      const usage = { totals, accounts: [], models: [], sessions: [], days: [] };
      return Response.json({ heads: head ? [{ key: head, label: head, count: 0, returned: 0, truncated: false, rows: [], ...(held > 1 ? {} : { usage }), asks: [] }] : [] });
    }
    if (path.startsWith("/api/")) return Response.json({});
    const file = join(consoleDir, path === "/" ? "accounts.html" : path.slice(1));
    return existsSync(file) && file.startsWith(consoleDir) ? new Response(Bun.file(file)) : Response.json({}, { status: 404 });
  },
});

let browser: Browser;
beforeAll(async () => {
  browser = await launchBrowser();
}, 60_000);
afterAll(async () => {
  await browser.close();
  server.stop(true);
});

/** the name Accounts gives each login, by its ref: on the multi-provider timeline, and in the right rail, which holds the
 *  other providers' logins */
async function accountsNames() {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1200 } });
  try {
    await page.goto(`http://127.0.0.1:${server.port}/accounts.html`);
    await expect(page.locator(".lane .mark .nm")).toHaveCount(4, { timeout: 15_000 });
    await expect(page.locator(".rail-r .acct")).toHaveCount(1, { timeout: 15_000 });
    return await page.evaluate(() => {
      const named = (login: string, name: string) => Object.fromEntries([...document.querySelectorAll<HTMLElement>(login)]
        .map((el) => [el.dataset.id!.split("/").at(-1)!, el.querySelector<HTMLElement>(name)!.innerText.trim()]));
      return { timeline: named(".lane", ".mark .nm"), rail: named(".rail-r .acct", ":scope > span:first-child") };
    });
  } finally {
    await page.close();
  }
}

test("Accounts reads each unnamed login by one ordinal from the whole roster, a named one by its name", async () => {
  expect(await accountsNames()).toEqual({
    timeline: { aaaa1111: "Account 1", bbbb2222: "Work", cccc3333: "Account 2", dddd4444: "Account 3" },
    rail: { dddd4444: "Account 3" },
  });
}, 40_000);

test("where only one login is unnamed it reads plain Account, never an ordinal", async () => {
  const lone = ROSTER.map((r) => (r.ref === "cccc3333" || r.ref === "dddd4444" ? { ...r, display_name: "Home", label_default: false } : r));
  const saved = answers["/api/accounts"];
  answers["/api/accounts"] = { accounts: lone, head_pools: {} };
  try {
    expect(await accountsNames()).toEqual({
      timeline: { aaaa1111: "Account", bbbb2222: "Work", cccc3333: "Home", dddd4444: "Home" },
      rail: { dddd4444: "Home" },
    });
  } finally {
    answers["/api/accounts"] = saved;
  }
}, 40_000);

