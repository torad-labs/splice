// Server page (docs/specs/server-mode.md, F16): verifies both the interactive setup & launch flow (when off,
// stopped, or blocked by share conflict) and the full live operator dashboard (control strip, onboarding snippets,
// key minting & foreign-shape hash import, people/teams, budgets, upstreams & external state, usage grouping,
// backup trigger, audit log, and live stop/start).
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch, stub, type Stub } from "./deck-stub.ts";

let browser: Browser;

beforeAll(async () => {
  browser = await launch();
}, 30_000);

afterAll(async () => {
  await browser?.close();
});

test("server.html shows interactive setup when off, previews TOML, configures & starts live, and transitions to dashboard", async () => {
  let running = false;
  let enabled = false;
  let configuredListen = "127.0.0.1:3443";
  let configuredCommands = ["claude-team"];
  const keys = [
    { prefix: "spk_abcd1234", person: "ada@team.example", name: "laptop", source: "operator", created_at: "2026-11-29T10:00:00Z" },
  ];
  const s: Stub = stub({
    "GET /api/server/status": () => ({
      enabled,
      running,
      reason: running ? null : "Team server mode is not configured yet.",
      listen: enabled ? configuredListen : null,
      tls: false,
      commands: enabled ? configuredCommands : [],
      admins: ["ops@team.example"],
      drain_seconds: 60,
      drain_max_seconds: 900,
      key_prefix: "spk_",
      backup_configured: true,
      share_conflict: false,
      eligible_commands: [
        { name: "claude-team", provider: "teambox", dialect: "openai-chat", kind: "head", auth_kind: "api-key" },
        { name: "local-vllm", provider: "local-vllm", dialect: "openai-chat", kind: "provider", auth_kind: "none" },
      ],
      ineligible_commands: [
        { name: "codex", provider: "codex", dialect: "openai-responses", kind: "head", auth_kind: "chatgpt-oauth", reason: "Uses a personal plan login (Codex (ChatGPT)), which is licensed for one person." },
      ],
      state: running ? { state: "up", message: "ready", last_checked: "2026-11-29T12:00:00Z" } : null,
      dynamic_upstreams: [],
      config_path: "/etc/splice/splice.toml",
    }),
    "POST /api/server/configure": (_u: URL, body: unknown) => {
      const b = (body || {}) as { listen?: string; commands?: string[]; start?: boolean };
      enabled = true;
      configuredListen = b.listen || "0.0.0.0:3443";
      configuredCommands = b.commands || [];
      running = b.start !== false;
      return { configured: true, started: running, running, restart_required: false, listen: configuredListen };
    },
    "POST /api/server/stop": () => {
      running = false;
      return { stopped: true, running: false };
    },
    "POST /api/server/start": () => {
      running = true;
      return { started: true, running: true, restart_required: false, listen: configuredListen };
    },
    "GET /api/server/keys": () => ({ keys }),
    "POST /api/server/keys": (_u: URL, body: unknown) => {
      const b = (body || {}) as { person?: string; name?: string };
      keys.push({ prefix: "spk_new99999", person: b.person || "new@team.example", name: b.name || "", source: "operator", created_at: "2026-11-29T11:00:00Z" });
      return { prefix: "spk_new99999", key: "spk_new99999_secretvalueforonce" };
    },
    "POST /api/server/keys/import": (_u: URL, body: unknown) => {
      const b = body as { person: string; prefix: string; device: string; team: string };
      keys.push({ prefix: b.prefix, person: b.person, name: "", source: "import", device: b.device, created_at: "2026-11-29T11:05:00Z" } as typeof keys[number]);
      return { prefix: b.prefix, person: b.person, device: b.device, team: b.team };
    },
    "POST /api/server/backup": () => ({ to: "file:///backups", key: "splice-state/2026/11/29/12.json", files: 5 }),
    "GET /api/server/budgets": { budgets: [{ scope: "team", name: "core", daily_usd: 50, monthly_usd: 500, spent_today_usd: 55, spent_month_usd: 80, action: "block", state: "over" }] },
    "GET /api/server/upstreams": {
      upstreams: [{ provider: "teambox", name: "gpu-a", url: "http://10.0.0.21:8080/v1", healthy: true, inflight: 2 }],
      state: { state: "up", message: "ready", last_checked: "2026-11-29T12:00:00Z" },
    },
    "GET /api/server/usage": (u: URL) => ({
      by: u.searchParams.get("by") || "person",
      groups: [{ key: u.searchParams.get("by") === "command" ? "cmd:claude-team" : "ada@team.example", requests: 14, prompt_tokens: 12000, completion_tokens: 3400, cost_usd: 4.25 }],
    }),
    "GET /api/server/audit": { entries: [{ ts: "2026-11-29T12:00:00Z", actor: "ops@team.example", action: "key.create", target: "spk_abcd1234" }] },
  });

  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${s.url}/server.html`);
    await expect(page.locator("#srvBody")).toContainText("Serve a team from one Splice gateway", { timeout: 10_000 });
    await expect(page.locator("#srvBody")).toContainText("claude-team");
    await expect(page.locator("#srvBody")).toContainText("Personal plan");
    await expect(page.locator(".srv-pre")).toContainText('listen = "0.0.0.0:3443"');

    await page.getByRole("button", { name: /127\.0\.0\.1:3443/ }).click();
    await expect(page.locator(".srv-pre")).toContainText('listen = "127.0.0.1:3443"');

    // Configure & Start Server -> transitions to live dashboard
    await page.getByRole("button", { name: "Configure & Start Server" }).click();
    await expect(page.locator("#srvBody")).toContainText("http://127.0.0.1:3443", { timeout: 10_000 });
    await expect(page.locator("#srvBody")).toContainText("ada@team.example");
    await expect(page.locator("#srvBody")).toContainText("gpu-a");
    await expect(page.locator("#srvBody")).toContainText("External state: up");
    await expect(page.locator("#srvBody")).toContainText("Over");

    // Team onboarding snippet toggle
    await page.getByRole("button", { name: "Team onboarding" }).click();
    await expect(page.locator(".srv-onboard")).toContainText("splice login http://127.0.0.1:3443");
    await expect(page.locator(".srv-onboard")).toContainText("OPENAI_BASE_URL=http://127.0.0.1:3443/claude-team/v1");

    await page.getByLabel("Person email").fill("bob@team.example");
    await page.getByRole("button", { name: "Mint key" }).click();
    await expect(page.locator(".srv-banner")).toContainText("spk_new99999_secretvalueforonce", { timeout: 10_000 });

    // Import foreign-shape key
    await page.getByRole("button", { name: "Import key" }).click();
    await page.getByLabel("Import person email").fill("eve@team.example");
    await page.getByLabel("Import key prefix").fill("ri_Ab12Cd");
    await page.getByLabel("Import SHA-256 hash").fill("a".repeat(64));
    await page.getByLabel("Import team").fill("platform");
    await page.getByLabel("Import device").fill("work-laptop");
    await page.getByRole("button", { name: "Import hash" }).click();
    await expect(page.locator("#srvBody")).toContainText("ri_Ab12Cd", { timeout: 10_000 });
    await expect(page.locator("#srvBody")).toContainText("device work-laptop");
    bunExpect(s.calls.filter((c) => c.method === "POST" && c.path === "/api/server/keys/import").map((c) => c.body)).toEqual([
      { person: "eve@team.example", prefix: "ri_Ab12Cd", hash: "a".repeat(64), team: "platform", device: "work-laptop" },
    ]);

    // Usage by command toggle
    await page.getByRole("button", { name: "command", exact: true }).click();
    await expect(page.locator("#srvBody")).toContainText("cmd:claude-team", { timeout: 10_000 });
    bunExpect(s.calls.some((c) => c.method === "GET" && c.path === "/api/server/usage" && c.query.get("by") === "command")).toBe(true);

    await page.getByRole("button", { name: "Backup now" }).click();
    await expect(page.locator("#srvBody")).toContainText("Backed up 5 files", { timeout: 10_000 });

    // Stop server -> transitions to stopped state with Start Server button
    await page.getByRole("button", { name: "Stop server" }).click();
    await expect(page.locator("#srvBody")).toContainText("Team server is configured and stopped", { timeout: 10_000 });
    await page.getByRole("button", { name: "Start Server" }).first().click();
    await expect(page.locator("#srvBody")).toContainText("http://127.0.0.1:3443", { timeout: 10_000 });
  } finally {
    await page.close();
    s.stop();
  }
}, 45_000);

test("server.html shows share conflict warning and disables starting when [share] is enabled", async () => {
  const s: Stub = stub({
    "GET /api/server/status": {
      enabled: false,
      running: false,
      reason: "[server] cannot run beside an enabled [share].",
      listen: null,
      tls: false,
      commands: [],
      admins: [],
      drain_seconds: 0,
      drain_max_seconds: 900,
      share_conflict: true,
      eligible_commands: [],
      ineligible_commands: [],
      dynamic_upstreams: [],
    },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${s.url}/server.html`);
    await expect(page.locator("#srvBody")).toContainText("splice share off", { timeout: 10_000 });
    await expect(page.locator("#srvBody")).toContainText("Open Providers");
    await expect(page.getByRole("button", { name: "Configure & Start Server" })).toBeDisabled();
  } finally {
    await page.close();
    s.stop();
  }
}, 30_000);

test("server.html says why splice.toml could not be read, beside where it is", async () => {
  const s: Stub = stub({
    "GET /api/server/status": {
      enabled: false, running: false, reason: null, listen: null, tls: false, commands: [], admins: [], drain_seconds: 60, drain_max_seconds: 900,
      share_conflict: false, eligible_commands: [], ineligible_commands: [], dynamic_upstreams: [],
      config_path: "/etc/splice/splice.toml", config_error: "line 12: expected a value",
    },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${s.url}/server.html`);
    await expect(page.locator("#srvBody")).toContainText("Config: /etc/splice/splice.toml", { timeout: 10_000 });
    await expect(page.locator("#srvBody")).toContainText("splice.toml could not be read, so splice runs on what it read before: line 12: expected a value");
  } finally {
    await page.close();
    s.stop();
  }
}, 30_000);

test("server.html says when a revoke or an offboarding is refused, and never draws a failed read as nothing or as $0.00", async () => {
  const refused = (error: string) => () => Response.json({ error }, { status: 500 });
  const s: Stub = stub({
    "GET /api/server/status": { enabled: true, running: true, listen: "127.0.0.1:3443", commands: ["claude-team"] },
    "GET /api/server/keys": { keys: [{ prefix: "spk_abcd1234", person: "ada@team.example", name: "laptop", source: "operator" }] },
    "DELETE /api/server/keys/spk_abcd1234": refused("the key file is read-only"),
    "DELETE /api/server/people/ada%40team.example/keys": refused("the key file is locked"),
    "GET /api/server/budgets": { budgets: [] },
    "GET /api/server/upstreams": { upstreams: [] },
    "GET /api/server/usage": refused("the ledger is damaged"),
    "GET /api/server/audit": { entries: [] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${s.url}/server.html`);
    const body = page.locator("#srvBody");
    await expect(body).toContainText("Usage could not be read: the ledger is damaged", { timeout: 10_000 });
    await expect(body).not.toContainText("No usage recorded");
    await expect(page.locator(".srv-stat", { hasText: "7d spend" }).locator("b")).toHaveText("—");
    await page.getByRole("button", { name: "Revoke" }).click();
    await expect(page.locator(".srv-note.is-err", { hasText: "spk_abcd1234 was not revoked: the key file is read-only" })).toBeVisible();
    // Offboarding ends every key a person has, so the first press asks and the second does it.
    await page.getByRole("button", { name: "Offboard" }).click();
    await page.getByRole("button", { name: "Offboard" }).click();
    await expect(page.locator(".srv-note.is-err", { hasText: "ada@team.example was not offboarded: the key file is locked" })).toBeVisible();

    s.answers["GET /api/server/keys"] = refused("the key file cannot be opened");
    await page.reload();
    await expect(body).toContainText("Keys could not be read: the key file cannot be opened", { timeout: 10_000 });
    await expect(body).not.toContainText("No keys minted yet");
    await expect(body).not.toContainText("No members yet");
    await expect(page.locator(".srv-stat", { hasText: "Live keys" }).locator("b")).toHaveText("—");

    s.answers["GET /api/server/status"] = refused("the server state cannot be read");
    await page.reload();
    await expect(body).toHaveText("Server state could not be read: the server state cannot be read", { timeout: 10_000 });
    // it answered, with a refusal: only silence is "Not answering"
    await expect(page.locator("#srvStatus")).toContainText("Not read");
    await page.route("**/api/server/status", (r) => r.abort());
    await page.reload();
    await expect(page.locator("#srvStatus")).toContainText("Not answering", { timeout: 10_000 });
  } finally {
    await page.close();
    s.stop();
  }
}, 30_000);
