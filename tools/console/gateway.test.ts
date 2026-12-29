// Gateway console page: overview strip, per-subscription model serving modes (All / Latest only / Custom),
// live model toggles, search/preview, starting models, gateway defaults, and quick deep links.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Request } from "@playwright/test";
import { launch, stub, type Stub } from "./deck-stub.ts";

interface ModelRow {
  id: string;
  label: string;
  selector: string;
  gateway_id: string;
  served: boolean;
  is_latest: boolean;
  context_window: number;
}
interface ProviderRow {
  key: string;
  label: string;
  family: string;
  auth_kind: string;
  account_status: string;
  account_detail: string;
  desktop_only: boolean;
  mode: "all" | "latest" | "none";
  total_count: number;
  served_count: number;
  latest_ids: string[];
  models: ModelRow[];
}

function makeFixture() {
  const providers: ProviderRow[] = [
    {
      key: "claude",
      label: "Claude",
      family: "anthropic",
      auth_kind: "client",
      account_status: "ready",
      account_detail: "Ready",
      desktop_only: false,
      mode: "latest",
      total_count: 3,
      served_count: 2,
      latest_ids: ["claude-opus-5-5", "claude-sonnet-5-5"],
      models: [
        { id: "claude-opus-5-5", label: "Claude Opus 5.5", selector: "claude--claude-opus-5-5", gateway_id: "claude-opus-5-5", served: true, is_latest: true, context_window: 200000 },
        { id: "claude-opus-4-6", label: "Claude Opus 4.6", selector: "claude--claude-opus-4-6", gateway_id: "claude-opus-4-6", served: false, is_latest: false, context_window: 200000 },
        { id: "claude-sonnet-5-5", label: "Claude Sonnet 5.5", selector: "claude--claude-sonnet-5-5", gateway_id: "claude-sonnet-5-5", served: true, is_latest: true, context_window: 200000 },
      ],
    },
    {
      key: "codex",
      label: "ChatGPT",
      family: "openai",
      auth_kind: "chatgpt-oauth",
      account_status: "ready",
      account_detail: "Ready",
      desktop_only: false,
      mode: "latest",
      total_count: 2,
      served_count: 1,
      latest_ids: ["gpt-6.2"],
      models: [
        { id: "gpt-6.2", label: "GPT-6.2", selector: "claude-codex--gpt-6.2", gateway_id: "claude-codex--gpt-6.2", served: true, is_latest: true, context_window: 400000 },
        { id: "gpt-6.1", label: "GPT-6.1", selector: "claude-codex--gpt-6.1", gateway_id: "claude-codex--gpt-6.1", served: false, is_latest: false, context_window: 400000 },
      ],
    },
  ];
  const state = {
    door_url: "http://127.0.0.1:3096/door",
    control_port: 3096,
    total_discovered_models: 5,
    total_served_models: 5,
    terminal: {
      lane: "door",
      starting_model: "claude-opus-5-5",
      starting_model_selector: "claude--claude-opus-5-5",
      starting_model_label: "Claude Opus 5.5",
      starting_from: "the pinned model of claude",
      door_available: true,
    },
    desktop: {
      enabled: true,
      mode: "app",
      mode_said: "on",
      starting_model: "claude-opus-5-5",
      starting_model_selector: "claude--claude-opus-5-5",
      starting_model_label: "Claude Opus 5.5",
      seatd_installed: true,
      seatd_version: "0.1.0",
      seatd_detail: null as string | null,
      managed_policy_status: "current",
      managed_policy_detail: "Code-tab wrapper is current",
      restart_pending: false,
    },
    defaults: {
      effort: null as string | null,
      effort_options: ["none", "minimal", "low", "medium", "high", "xhigh", "max"],
      effort_restart_required: true,
      reasoning_summary: "detailed",
      reasoning_summary_options: ["detailed", "concise", "auto", "none"],
      show_reasoning: "text",
      show_reasoning_options: ["text", "thinking", "off"],
      replay_reasoning: true,
      mirror_reasoning: false,
      mirror_reasoning_locked: true,
    },
    providers,
    door_models_preview: [] as { id: string; display_name: string; description: string }[],
  };
  const recompute = () => {
    let total = 0;
    let served = 0;
    const preview: { id: string; display_name: string; description: string }[] = [];
    for (const p of state.providers) {
      p.total_count = p.models.length;
      p.served_count = p.models.filter((m) => m.served).length;
      total += p.total_count;
      served += p.served_count;
      for (const m of p.models) {
        if (m.served) preview.push({ id: m.gateway_id, display_name: m.label, description: p.label });
      }
    }
    state.total_discovered_models = total;
    state.total_served_models = served;
    state.door_models_preview = preview;
  };
  recompute();
  return { state, recompute };
}

let s: Stub;
let browser: Browser;
let fixture = makeFixture();
// how long the stub holds a model save
let saveMs = 0;
// while set, a read takes the state as it is asked for and answers once this does
let holdReads: Promise<void> | null = null;

beforeAll(async () => {
  s = stub({
    "GET /api/gateway": async () => {
      const answer = structuredClone(fixture.state);
      await holdReads;
      return answer;
    },
    // slow enough that the filter below is typed in before the answer redraws the page
    "POST /api/gateway/refresh": async () => { await Bun.sleep(400); return { ...fixture.state, refreshed: true }; },
    "PATCH /api/gateway/models": async (_url: URL, body: unknown) => {
      await Bun.sleep(saveMs);
      const b = (body || {}) as Record<string, unknown>;
      if (b.preset === "all") {
        for (const p of fixture.state.providers) {
          p.mode = "all";
          for (const m of p.models) m.served = true;
        }
      } else if (b.preset === "latest") {
        for (const p of fixture.state.providers) {
          p.mode = "latest";
          for (const m of p.models) m.served = m.is_latest;
        }
      } else if (typeof b.provider === "string") {
        const p = fixture.state.providers.find((x) => x.key === b.provider);
        if (p) {
          const mode = b.mode as "all" | "latest" | "none";
          p.mode = mode;
          const inc = new Set(Array.isArray(b.enabled_ids) ? (b.enabled_ids as string[]) : []);
          const exc = new Set(Array.isArray(b.disabled_ids) ? (b.disabled_ids as string[]) : []);
          if (mode === "all") for (const m of p.models) m.served = !exc.has(m.id);
          else if (mode === "none") for (const m of p.models) m.served = false;
          else if (mode === "latest") for (const m of p.models) m.served = (m.is_latest || inc.has(m.id)) && !exc.has(m.id);
        }
      }
      fixture.recompute();
      return { ...fixture.state, applied: true };
    },
    "PATCH /api/gateway/defaults": (_url: URL, body: unknown) => {
      const b = (body || {}) as Record<string, unknown>;
      const restart: string[] = [];
      if ("terminal_starting_model" in b) {
        fixture.state.terminal.starting_model_selector = (b.terminal_starting_model as string | null) || "claude--claude-opus-5-5";
      }
      if ("desktop_starting_model" in b) {
        fixture.state.desktop.starting_model_selector = (b.desktop_starting_model as string | null) || "claude--claude-opus-5-5";
      }
      if ("effort" in b) {
        fixture.state.defaults.effort = (b.effort as string | null) ?? null;
        restart.push("effort");
      }
      if (typeof b.show_reasoning === "string") fixture.state.defaults.show_reasoning = b.show_reasoning;
      if (typeof b.reasoning_summary === "string") fixture.state.defaults.reasoning_summary = b.reasoning_summary;
      if (typeof b.replay_reasoning === "boolean") fixture.state.defaults.replay_reasoning = b.replay_reasoning;
      return { ...fixture.state, applied: true, restart_required: restart };
    },
  });
  browser = await launch();
}, 30_000);

afterAll(async () => {
  await browser?.close();
  s?.stop();
});

test("gateway.html defaults to Latest only, switches modes, toggles custom models, previews /door/v1/models, and updates defaults", async () => {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/gateway.html`);
    await expect(page.locator("h1")).toHaveText("Gateway", { timeout: 10_000 });
    await expect(page.locator(".gw-summary")).toContainText("http://127.0.0.1:3096/door");
    await expect(page.locator(".gw-summary")).toContainText("3 / 5");
    await expect(page.locator(".gw-summary")).toContainText("seatd 0.1.0");
    await expect(page.locator(".gw-summary")).toContainText("Wrapper current");
    await expect(page.locator(".gw-pill", { hasText: "Wrapper current" })).toHaveAttribute("title", /Code-tab wrapper/);

    // Preview /door/v1/models shows only the 3 default latest models
    await page.getByRole("button", { name: "Preview /door/v1/models" }).click();
    await expect(page.locator(".gw-preview")).toContainText("3 models");
    await expect(page.locator(".gw-preview")).not.toContainText("claude-opus-4-6");

    // Switch Claude provider to All -> advertises claude-opus-4-6
    const claudeCard = page.locator('[data-provider="claude"]');
    await claudeCard.getByRole("radio", { name: "All" }).click();
    await expect(claudeCard).toContainText("3 / 3 served");
    await expect(page.locator(".gw-summary")).toContainText("4 / 5");
    await expect(page.locator(".gw-preview")).toContainText("claude-opus-4-6");

    // Toggle individual model on ChatGPT -> stays in Latest only with override (never freezes out new releases)
    const codexCard = page.locator('[data-provider="codex"]');
    await codexCard.getByRole("switch", { name: "Serve GPT-6.1" }).click();
    await expect(codexCard.getByRole("radio", { name: "Latest only" })).toHaveAttribute("aria-checked", "true");
    await expect(codexCard).toContainText("2 / 2 served");

    // Refresh models button calls POST /api/gateway/refresh
    await page.getByRole("button", { name: "Refresh models" }).click();
    const refreshCall = s.calls.findLast((c) => c.method === "POST" && c.path === "/api/gateway/refresh");
    bunExpect(refreshCall).toBeTruthy();

    // Search filters without losing focus
    const search = page.getByLabel("Filter models or providers");
    await search.fill("GPT-6.2");
    await expect(page.getByRole("button", { name: "Refresh models" })).toBeEnabled();
    await expect(search).toBeFocused();
    await expect(page.locator("#gwProviders")).toContainText("GPT-6.2");
    await expect(page.locator("#gwProviders")).not.toContainText("Claude Opus 5.5");
    await search.fill("");

    // Serve all models -> 5 / 5; Reset all to Latest -> back to 3 / 5
    await page.getByRole("button", { name: "Serve all models" }).click();
    await expect(page.locator(".gw-summary")).toContainText("5 / 5");
    await page.getByRole("button", { name: "Reset all to Latest" }).click();
    await expect(page.locator(".gw-summary")).toContainText("3 / 5");

    // Update live gateway default (Reasoning display -> thinking)
    await page.getByRole("radiogroup", { name: "Reasoning display" }).getByRole("radio", { name: "thinking" }).click();
    const defaultCall = s.calls.findLast((c) => c.method === "PATCH" && c.path === "/api/gateway/defaults");
    bunExpect(defaultCall?.body).toEqual({ show_reasoning: "thinking" });

    // Quick deep links present
    await expect(page.locator('a.gw-link[href="settings.html#desktop"]')).toBeVisible();
    await expect(page.locator('a.gw-link[href="settings.html#modes"]')).toBeVisible();
    await expect(page.locator('a.gw-link[href="accounts.html"]')).toBeVisible();
    await expect(page.locator('a.gw-link[href="server.html"]')).toBeVisible();
  } finally {
    await page.close();
  }
}, 40_000);

test("a second model switch waits for the first save, and an older read never draws over what was saved", async () => {
  fixture = makeFixture();
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const read = Promise.withResolvers<void>();
  const isRead = (r: Request) => r.method() === "GET" && new URL(r.url()).pathname === "/api/gateway";
  try {
    // Chromium's cache holds the second of two equal reads back until the first is answered; a routed page has no cache
    await page.route("**/api/gateway", (route) => route.continue());
    await page.goto(`${s.url}/gateway.html`);
    const claude = page.locator('[data-provider="claude"]');
    const hideOpus = claude.getByRole("switch", { name: "Hide Claude Opus 5.5" });
    await expect(hideOpus).toBeVisible();
    saveMs = 600;
    // reads that leave before the first save and answer after both
    holdReads = read.promise;
    const out = new Set<Request>();
    page.on("request", (r) => { if (isRead(r)) out.add(r); });
    page.on("requestfinished", (r) => out.delete(r));
    const before = s.calls.filter((c) => c.method === "GET" && c.path === "/api/gateway").length;
    await page.evaluate(() => dispatchEvent(new Event("splice:signed-in")));
    // the page's own read, and the one its providers are named from (deck-common.js)
    await expect.poll(() => s.calls.filter((c) => c.method === "GET" && c.path === "/api/gateway").length - before).toBeGreaterThanOrEqual(2);
    await hideOpus.click();
    const hideSonnet = claude.getByRole("switch", { name: "Hide Claude Sonnet 5.5" });
    await expect(hideSonnet).toBeDisabled();
    await hideSonnet.click();
    await expect(claude).toContainText("0 / 3 served");
    await expect(claude.getByRole("switch", { name: "Serve Claude Opus 5.5" })).toBeVisible();
    bunExpect(fixture.state.providers[0]!.models.filter((m) => m.served)).toEqual([]);
    bunExpect(out.size).toBeGreaterThanOrEqual(2);
    read.resolve();
    await expect.poll(() => out.size).toBe(0);
    await page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))));
    bunExpect(await claude.textContent()).toContain("0 / 3 served");
  } finally {
    read.resolve();
    holdReads = null;
    saveMs = 0;
    fixture = makeFixture();
    await page.close();
  }
}, 30_000);

test("gateway.html shows standalone PATH seatd and wrapper states accurately and hides wrapper pill when Desktop is Off", async () => {
  const prevDesktop = { ...fixture.state.desktop };
  Object.assign(fixture.state.desktop, {
    enabled: true,
    seatd_installed: true,
    seatd_version: null,
    seatd_source: "system",
    seatd_path: "/home/example/.local/bin/seatd",
    managed_policy_status: "other_wrapper",
    managed_policy_detail: "Code-tab wrapper settings at /etc/claude-code/managed-settings.json set processWrapper to \"/home/example/.local/bin/claude-door-launcher\"; run `splice desktop wrapper --install` to update",
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/gateway.html`);
    await expect(page.locator("h1")).toHaveText("Gateway", { timeout: 10_000 });
    await expect(page.locator(".gw-summary")).toContainText("seatd on PATH");
    await expect(page.locator(".gw-summary")).not.toContainText("without seatd");
    await expect(page.locator(".gw-summary")).toContainText("Other wrapper");
    await expect(page.locator(".gw-summary")).not.toContainText("Policy missing");
    await expect(page.locator(".gw-summary")).not.toContainText("Wrapper not installed");
    const wrapperPill = page.locator(".gw-pill", { hasText: "Other wrapper" });
    await expect(wrapperPill).toHaveAttribute("title", /Code-tab wrapper/);
    await expect(wrapperPill).toHaveAttribute("title", /splice desktop wrapper --install/);

    // Missing wrapper while Desktop is On shows "Wrapper not installed" (never "Policy missing").
    Object.assign(fixture.state.desktop, {
      seatd_installed: false,
      seatd_detail: "Run splice setup --update to add seatd.",
      enabled: true,
      managed_policy_status: "missing",
      managed_policy_detail: "Code-tab wrapper is not installed; run `splice desktop wrapper --install` to install it",
    });
    await page.reload();
    await expect(page.locator(".gw-summary")).toContainText("Wrapper not installed");
    await expect(page.locator(".gw-summary")).toContainText("without seatd");
    await expect(page.locator(".gw-stat-sub")).toContainText(["Run splice setup --update to add seatd."]);
    await expect(page.locator(".gw-summary")).not.toContainText("Policy missing");
    await expect(page.locator(".gw-pill", { hasText: "Wrapper not installed" })).toHaveAttribute("title", /Code-tab wrapper/);

    // Desktop Off hides the wrapper pill completely so users are not warned about an unused wrapper.
    Object.assign(fixture.state.desktop, {
      enabled: false,
      mode: "off",
      managed_policy_status: "missing",
      managed_policy_detail: "Code-tab wrapper is not installed; run `splice desktop wrapper --install` to install it",
    });
    await page.reload();
    await expect(page.locator(".gw-summary")).toContainText("Off");
    await expect(page.locator(".gw-summary")).not.toContainText("Wrapper not installed");
    await expect(page.locator(".gw-summary")).not.toContainText("Run splice setup --update to add seatd.");
    await expect(page.locator(".gw-summary")).not.toContainText("Policy missing");
  } finally {
    Object.assign(fixture.state.desktop, prevDesktop);
    await page.close();
  }
}, 30_000);

test("an empty gateway explains local setup and remote commands without claiming readiness", async () => {
  fixture = makeFixture();
  fixture.state.providers = [];
  const noModel = { starting_model: null, starting_model_selector: null, starting_model_label: null };
  Object.assign(fixture.state.terminal, noModel, { starting_from: null, door_available: false });
  Object.assign(fixture.state.desktop, noModel, {
    enabled: false, mode: null, mode_said: "off", seatd_installed: false, seatd_version: null,
    managed_policy_status: null, managed_policy_detail: null,
  });
  fixture.recompute();
  const shots = process.env.GATEWAY_SHOTS;
  const sizes = shots ? [1440, 3600] : [1440];
  for (const width of sizes) {
    for (const theme of ["day", "night"]) {
      const page = await browser.newPage({ viewport: { width, height: 1100 } });
      try {
        await page.addInitScript((value) => localStorage.setItem("splice-console-theme", value), theme);
        await page.goto(`${s.url}/gateway.html`);
        const empty = page.locator("#gwProviders");
        await expect(page.locator("#gwStatus")).toContainText("No models served");
        await expect(page.locator(".gw-summary")).toContainText("No models discovered");
        await expect(empty).toContainText("splice setup");
        await expect(empty).toContainText("splice remote");
        await expect(empty).not.toContainText("No models match");
        if (shots) await page.screenshot({ path: `${shots}/gateway-${theme}-${width}.png`, fullPage: true });
      } finally {
        await page.close();
      }
    }
  }
}, 30_000);

test("a provider the search opened closes on Collapse, and the next search opens it again", async () => {
  fixture = makeFixture();
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${s.url}/gateway.html`);
    const card = page.locator('[data-provider="codex"]'), search = page.getByLabel("Filter models or providers");
    await search.fill("GPT");
    await expect(card.locator(".gw-model")).toHaveCount(2);
    await card.getByRole("button", { name: "Collapse" }).click();
    await expect(card.locator(".gw-model")).toHaveCount(0);
    await search.fill("GPT-6.2");
    await expect(card.locator(".gw-model")).toHaveCount(1);
  } finally {
    await page.close();
  }
}, 30_000);

test("a saved model list Claude Desktop did not get is named with why, and can be written again", async () => {
  fixture = makeFixture();
  const on = stub({
    ...s.answers,
    "PATCH /api/gateway/models": () => ({ ...fixture.state, applied: true, not_published: ["/made/up/library: read-only file system"] }),
    "POST /api/desktop/publish": { ok: true },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${on.url}/gateway.html`);
    await page.getByRole("button", { name: "Serve all models" }).click();
    const note = page.locator(".gw-note");
    await expect(note).toContainText("Claude Desktop was not updated: /made/up/library: read-only file system");
    await note.getByRole("button", { name: "Update Claude Desktop again" }).click();
    await expect(note).toHaveText("Claude Desktop has the saved model list");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("an answer without providers keeps the page's figures and says it could not be read", async () => {
  fixture = makeFixture();
  let broken = false;
  const on = stub({ ...s.answers, "GET /api/gateway": () => (broken ? Response.json(null) : fixture.state) });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${on.url}/gateway.html`);
    await expect(page.locator("#gwStatus")).toContainText("Serving");
    broken = true;
    await expect(page.locator("#gwStatus")).toContainText("Not answering", { timeout: 15_000 });
    await expect(page.locator(".gw-summary")).toContainText("3 / 5");
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);
