// Activity (Night Deck), where the old Requests page's content now lives: the latest requests in the page's outcome words,
// each under the provider it ran on (Nov 30, 2026: a removed head's requests are no longer listed apart), the doors other pages open the list with asked of the daemon
// (?why=queued, Waited in line; ?order=price, Highest price), a request's glass with what it was worth on a plan, how long
// it waited in line and how many requests its command was running when it arrived, and its full request read only once
// opened; a model in the address narrows every figure (rewritten from usage-model-filter); "/" searches what was sent and returned. Through the real page against a stub daemon with made-up rows. (Rewritten from requests-row-words,
// requests-order, requests-door-exact, waited-in-line, requests-inflight, requests-plan-value, request-document and
// removed-command, which pinned the old Requests page; money, requests-bysession-track, requests-compare-group,
// requests-cut, requests-group-doors, requests-login-names and unsent-figures pinned its own drawing and went with it.)
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, servedFamilies, stub, type Answer, type Stub } from "./deck-stub.ts";

const NOW = Date.now(), MIN = 60_000;
const row = (turn: string, agoMin: number, over: Record<string, unknown> = {}) => ({
  turn, turn_id: turn, ts: NOW - agoMin * MIN, outcome: "ok", model: "made-up-1", session: "s1aaaaaa", total: 3_000, first_byte: 900,
  arrival_to_upstream_write_ms: 30, in_tokens: 10_000, cached_tokens: 8_000, out_tokens: 400, cost_usd: 0.02, retries: 0, ...over,
});
const ROWS: Record<string, unknown[]> = {
  acme: [
    row("t-plan", 2, { cost_usd: null, plan_value_usd: 1.25, cost_reason: "plan", account_label: "Harbor work", admit_held_ms: 900, inflight: 21 }),
    row("t-fast", 3, { speed: "fast", speed_asked: "fast" }),
    row("t-slower", 4, { speed: "standard", speed_asked: "ultrafast" }),
    row("t-429", 5, { outcome: "error:rate-limited", out_tokens: 0, first_byte: null }),
  ],
};
const outline = { kind: "turn", ts: NOW, client: { headers: { "x-made-up": "1" }, body_deferred: true }, answer: { status: 200, body_deferred: true } };

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: { inflight: 2 } }] },
    ...servedFamilies([{key: "acme", family: "anthropic", provider: "acme", models: [["made-up-1", "Made Up 1"]]}]),
    "/api/models": { heads: [{ head: "acme", models: [{ id: "made-up-1", label: "Made Up 1" }] }] },
    "/api/sessions": { sessions: [{ session_id: "s1aaaaaa-0000", name: "chart-writer", head: "acme", availability: "live", project: { name: "harbor" } }] },
    "/api/perf/turns": (url: URL) => {
      const head = url.searchParams.get("head") ?? "";
      const rows = (ROWS[head] ?? []) as { ts: number }[];
      return { heads: [{ key: head, label: head, count: rows.length, returned: rows.length, truncated: false, rows }] };
    },
    "/api/heads/acme/trace": { records: [outline] },
    "/api/heads/acme/trace/document": (url: URL) => (url.searchParams.get("section") === "answer"
      ? { type: "object", children: [{ key: "output", type: "string", value: "made-up answer", complete: true }], next: null }
      : { type: "object", children: [{ key: "prompt", type: "string", value: "made-up prompt", complete: true }], next: null }),
    "/api/heads/acme/capture": { enabled: true, retention_days: 7 },
    "/api/heads/acme/trace/search": (url: URL) => ({ hits: url.searchParams.get("q") === "tide table"
      ? [{ turn: "t-old", ts: NOW - 3 * 86_400_000, model: "made-up-1", outcome: "ok", where: "sent", text: "read the tide table first", total: 2_000 }] : [] }),
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

async function at(address = ""): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto(`${s.url}/activity.html${address}`);
  await expect(page.locator(".rw").first()).toBeVisible({ timeout: 10_000 });
  return page;
}
const asked = (path: string) => s.calls.filter((c) => c.path === path).map((c) => c.query);
const glass = (page: Page) => page.locator(".lens:not([hidden])");

test("the latest requests read in the page's words, each under its provider's name and never its head's", async () => {
  const page = await at();
  try {
    await expect(page.locator(".rw")).toHaveCount(4);
    await expect(page.locator(".rw.is-bad")).toContainText("Rate limited");
    await page.locator(".rw.is-bad").click();
    await expect(glass(page).locator(".lx-kv div", { hasText: "Provider" })).toContainText("Claude");
    await expect(page.locator("body")).not.toContainText("claude-acme");
  } finally {
    await page.close();
  }
}, 30_000);

test("a request's glass says what it was worth on a plan, how long it waited in line and what its command was running", async () => {
  const page = await at("#request=t-plan");
  try {
    await expect(glass(page)).toContainText("API value · on your plan");
    await expect(glass(page)).toContainText("$1.25");
    await expect(glass(page).locator(".lx-kv div", { hasText: "Waited in line" })).toContainText("900 ms");
    await expect(glass(page).locator(".lx-kv div", { hasText: "Running when it arrived" })).toContainText("21");
    await expect(glass(page)).toContainText("Harbor work");
  } finally {
    await page.close();
  }
}, 30_000);

test("a request's glass says the speed it was served at, and the one asked for when that differs", async () => {
  for (const [turn, speed] of [["t-fast", "Fast"], ["t-slower", "Standard, asked for Ultrafast"], ["t-plan", null]] as const) {
    const page = await at(`#request=${turn}`);
    try {
      await expect(glass(page)).toContainText("Provider");
      const line = glass(page).locator(".lx-kv > div").filter({ has: page.getByText("Speed", { exact: true }) });
      if (speed) await expect(line.locator("b")).toHaveText(speed);
      else await expect(line).toHaveCount(0);
    } finally {
      await page.close();
    }
  }
}, 40_000);

test("the full request is read only once opened, and each body only once pressed", async () => {
  const page = await at("#request=t-plan");
  try {
    bunExpect(asked("/api/heads/acme/trace")).toHaveLength(0);
    await glass(page).getByRole("button", { name: "Full request" }).click();
    await expect(page.locator(".lens.xwide:not([hidden])")).toBeVisible();
    await expect.poll(() => asked("/api/heads/acme/trace").map((q) => q.get("view"))).toEqual(["outline"]);
    bunExpect(asked("/api/heads/acme/trace/document")).toHaveLength(0);
    await glass(page).getByRole("radio", { name: "Returned" }).click();
    await glass(page).getByText("Response", { exact: true }).click();
    await expect(glass(page)).toContainText("made-up answer");
    bunExpect(asked("/api/heads/acme/trace/document").map((q) => q.get("section"))).toEqual(["answer"]);
  } finally {
    await page.close();
  }
}, 30_000);

test("a door asks the daemon for what it names, and Highest price asks for each command's dearest", async () => {
  s.calls.length = 0;
  let page = await at("?why=queued");
  try {
    await expect(page.locator(".ac-filter", { hasText: "Waited in line" })).toBeVisible();
    await expect.poll(() => asked("/api/perf/turns").some((q) => q.get("usage") === "0" && q.get("queued_ms") === "0")).toBe(true);
  } finally {
    await page.close();
  }
  s.calls.length = 0;
  page = await at();
  try {
    await page.getByRole("radio", { name: "Highest price" }).click();
    await expect.poll(() => asked("/api/perf/turns").some((q) => q.get("order") === "price")).toBe(true);
    bunExpect(new URL(page.url()).searchParams.get("order")).toBe("price");
  } finally {
    await page.close();
  }
}, 40_000);

test("/ searches what was sent and returned, and lists a request the newest rows do not hold", async () => {
  const page = await at();
  try {
    await page.keyboard.press("/");
    await page.locator(".find input").fill("tide table");
    await page.locator(".find-list button", { hasText: "Sent or returned" }).click();
    await expect(page.locator(".rw")).toHaveCount(1);
    await expect(page.locator(".rw")).toContainText("read the tide table first");
    bunExpect(new URL(page.url()).searchParams.get("q")).toBe("tide table");
  } finally {
    await page.close();
  }
}, 30_000);

test("a model in the address narrows every figure and list: the daemon is asked for that model's requests alone", async () => {
  s.calls.length = 0;
  const page = await at("?model=made-up-1");
  try {
    await expect(page.locator(".ac-filter")).toContainText("Made Up 1");
    // the figures are read with one row, the list with its sixty
    for (const rows of ["1", "60"]) {
      const models = () => [...new Set(asked("/api/perf/turns").filter((q) => q.get("n") === rows).map((q) => q.get("model")))];
      await expect.poll(models).toEqual(["made-up-1"]);
    }
  } finally {
    await page.close();
  }
}, 30_000);

/** Activity on a stub of its own: one provider, Claude, with [over] in place of the answers it names. */
function own(over: Record<string, Answer>): Stub {
  return stub({ ...s.answers, "/api/perf/turns": turnsOf([row("t-one", 2)]), ...over });
}
const turnsOf = (rows: { ts: number; project?: unknown }[], down: () => boolean = () => false) => (url: URL) => {
  if (url.searchParams.get("n") === "60" && down()) return Response.json({ error: "busy" }, { status: 503 });
  return { heads: [{ key: "acme", rows, truncated: false, usage: { totals: { requests: rows.length }, accounts: [], models: [], sessions: [{ key: "s1aaaaaa", requests: rows.length }] } }] };
};
async function opened(on: Stub, address = ""): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto(`${on.url}/activity.html${address}`);
  return page;
}

test("the last 5 hours draw every request they count, over the strip's whole width", async () => {
  const on = own({ "/api/perf/turns": (url: URL) => turnsOf([row("t-new", 1), row("t-old", 0, { ts: Date.now() - 298 * MIN })])(url) });
  const page = await opened(on, "?win=5h");
  try {
    await expect(page.locator('[data-fig="requests"] .pt-fig')).toHaveText("2");
    const drawn = await page.locator(".ac-col").evaluateAll((cols) => cols.reduce((n, c) => n + Number(/: (\d+) request/.exec(c.getAttribute("aria-label")!)![1]), 0));
    bunExpect(drawn).toBe(2);
    const strip = (await page.locator("#cols").boundingBox())!, last = (await page.locator(".ac-col").last().boundingBox())!;
    bunExpect(Math.abs(strip.x + strip.width - last.x - last.width)).toBeLessThan(2);
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a window the address misspells reads the last 7 days", async () => {
  const page = await at("?win=constructor");
  try {
    await expect(page.locator("#acRange")).toContainText("Last 7 days");
  } finally {
    await page.close();
  }
}, 30_000);

test("requests that could not be read are named with a way to read them again, never drawn as none", async () => {
  let down = true;
  const on = own({ "/api/perf/turns": turnsOf([row("t-one", 2)], () => down) });
  const page = await opened(on);
  try {
    await expect(page.locator("#rows")).toContainText("Could not read Claude");
    await expect(page.locator("#rows")).not.toContainText("None");
    down = false;
    await page.getByRole("button", { name: "Read again" }).click();
    await expect(page.locator(".rw")).toHaveCount(1);
    await expect(page.locator("#rows")).not.toContainText("Could not read");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a search keeps the highest price first, and says when a provider could not be searched", async () => {
  const hit = (turn: string, days: number, cost: number) => ({ turn, ts: NOW - days * 86_400_000, model: "made-up-1", outcome: "ok", text: `${turn} tide`, cost_usd: cost });
  let down = false;
  const on = own({ "/api/heads/acme/trace/search": () => (down ? Response.json({ error: "busy" }, { status: 503 }) : { hits: [hit("cheap", 1, 1), hit("dear", 3, 9)] }) });
  let page = await opened(on, "?order=price&q=tide");
  try {
    await expect(page.locator(".rw")).toHaveCount(2);
    await expect(page.locator(".rw").first()).toContainText("$9.00");
    await expect(page.locator("#count")).toHaveText("2 found");
    await page.close();
    down = true;
    page = await opened(on, "?q=tide");
    await expect(page.locator("#rows")).toContainText("Could not read Claude");
  } finally {
    await page.close();
    on.stop();
  }
}, 40_000);

test("choosing a project after a model reads every model's requests again", async () => {
  const one = row("t-one", 2), two = row("t-two", 3, { model: "made-up-2" });
  const on = own({ "/api/perf/turns": (url: URL) => turnsOf(url.searchParams.get("model") ? [one] : [one, two])(url) });
  const page = await opened(on, "?model=made-up-1");
  try {
    await expect(page.locator(".rw")).toHaveCount(1);
    await page.keyboard.press("/");
    await page.locator(".find input").fill("harbor");
    await page.locator(".find-list button", { hasText: "Project" }).click();
    await expect(page.locator(".ac-filter")).toContainText("harbor");
    await expect(page.locator(".rw")).toHaveCount(2);
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a record that could not be read offers Retry, and only the side that was cut says so", async () => {
  let down = true;
  const cut = { kind: "turn", ts: NOW, client: { headers: {}, body: '{"prompt":"made-up prompt"}' }, answer: { status: 200, body: '{"output":"made-up answer"}', truncated: true } };
  const on = own({ "/api/heads/acme/trace": () => (down ? Response.json({ error: "busy" }, { status: 503 }) : { records: [cut] }) });
  const page = await opened(on, "#request=t-one");
  try {
    await glass(page).getByRole("button", { name: "Full request" }).click();
    await expect(glass(page)).toContainText("Could not read the record");
    await expect(glass(page)).not.toContainText("No records");
    down = false;
    await glass(page).getByRole("button", { name: "Retry" }).click();
    await expect(glass(page).getByText("Body", { exact: true })).toBeVisible();
    await expect(glass(page)).not.toContainText("Cut at 16M characters");
    await glass(page).getByRole("radio", { name: "Returned" }).click();
    await expect(glass(page)).toContainText("Cut at 16M characters");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);
