// Settings (Night Deck machine), through the real page against a stub daemon with made-up values: the week's counts are
// the daemon's own counts (above what one read could carry) and today's peak is the daemon's; a command can be given its
// own value and taken back to the default, each saved for that command alone; a value splice refuses reads Not saved and
// goes back, and one it reads at start says At restart and raises the Restart float; adding a project folder writes the
// whole list; a shorter usage history asks first, says what it deletes, and deletes only on the yes; upgrading and going
// back ask first and send what they name; Restart now asks splice to restart at once and says when it is back; a server
// splice cannot share says why. (Rewritten from settings-week-exact, settings-peak, settings-per-command,
// settings-projects, settings-version and settings-mcp-restore, which pinned the old Settings page; settings-data,
// settings-zero, settings-plan-logins and mcp-servers pinned its own tables and cards and went with it: a login's plan
// windows now live on Accounts.)
import { afterAll, beforeAll, beforeEach, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, servedFamilies, stub, type Stub } from "./deck-stub.ts";

const live = await Bun.file(new URL("../../app/src/test/resources/settings-live.json", import.meta.url)).json() as Record<string, unknown>;
const effortWords = ["none", "minimal", "low", "medium", "high", "xhigh", "max"];
const NOW = Date.now(), DAY = 86_400_000;
const effective: Record<string, unknown> = {
  effort: "high", summary: "detailed", showReasoning: "text", replayReasoning: true, maxInflight: 12, maxQueued: 512,
  streamIdleMs: 90_000, firstByteTimeoutMs: 90_000, upstreamTimeoutMs: 1_800_000, projectsFolders: "/work/a",
};
const RESTART = new Set(["maxQueued"]);
let refuse: Record<string, string> = {};

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: { inflight: 1 } }, { key: "beta", label: "claude-beta", gate: { inflight: 0 } }] },
    ...servedFamilies([{key: "acme", family: "openai", provider: "acme"}, {key: "beta", family: "openai", provider: "beta"}]),
    "/api/config": (_u: URL, body: unknown, req: Request) => {
      if (req.method === "PATCH") {
        const b = body as Record<string, unknown>, rejected = Object.fromEntries(Object.keys(b).filter((k) => k in refuse).map((k) => [k, refuse[k]]));
        return { applied: b, rejected, restart_required: Object.keys(b).filter((k) => RESTART.has(k)), persisted: "state/config.json" };
      }
      return { effective, layers: { perHead: {} }, knobs: Object.fromEntries(Object.entries(effective).map(([k, v]) => [k, { value: v, words: k === "effort" ? effortWords : undefined, scope: "default", disposition: RESTART.has(k) ? "restart" : "live", editable: true }])) };
    },
    "/api/perf/turns": (url: URL) => {
      const head = url.searchParams.get("head") ?? "";
      if (url.searchParams.get("peak") === "1") return { heads: [{ key: head, at_once: { peak: head === "acme" ? 7 : 0, at: NOW } }] };
      const asks = url.searchParams.getAll("ask");
      return { heads: [{ key: head, count: 1, returned: 1, rows: [], asks: asks.map(() => (head === "acme" ? { count: 2_345, longest_silence_ms: 125_000 } : { count: 0 })) }] };
    },
    "/api/projects": { projects: [{ name: "x", root: "/work/a/x" }, { name: "y", root: "/made/b/y" }] },
    "/api/history": (url: URL) => (url.searchParams.get("days")
      ? { cut: { bytes: 5_000_000, turns: 1_234, cutoff_epoch_ms: NOW - 7 * DAY } }
      : { window: { days: 35, forever: false, nothing: false }, held: { bytes: 9_000_000, turns: 5_000, oldest_epoch_ms: NOW - 60 * DAY } }),
    "/api/upgrade": { installed: "1.2.3", latest: "1.2.4", rollback_target: "1.2.2" },
    "/api/daemon/restart": (_u: URL, _b: unknown, req: Request) => (req.method === "POST" ? { ok: true } : { status: "idle" }),
    "/api/mcp/memory": { sessions: 2, bytes_now: 400_000_000, bytes_if_shared: 100_000_000, servers: [{ name: "made-up-notes", class: "unshared", why: "variable" }] },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});
beforeEach(() => {
  refuse = {};
  s.calls.length = 0;
  delete s.answers["GET /api/config"];
  delete s.answers["GET /api/history"];
  delete s.answers["GET /api/heads"];
  delete s.answers["GET /api/daemon/restart"];
  delete s.answers["GET /api/topology"];
  delete s.answers["GET /api/upgrade"];
  delete s.answers["GET /api/upgrade/run"];
  delete s.answers["PATCH /api/config"];
});

async function at(): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, reducedMotion: "reduce" });
  await page.goto(`${s.url}/settings.html`);
  await expect(page.locator('[data-part="splice"]')).toContainText("1.2.3", { timeout: 10_000 });
  return page;
}
const glass = (page: Page) => page.locator(".lens:not([hidden])").first();
const sent = (method: string, path: string) => s.calls.filter((c) => c.method === method && c.path === path);

test("Settings offers the daemon's effort choices in order and can restore Minimal", async () => {
  s.answers["GET /api/config"] = { effective, knobs: { effort: { value: "minimal", words: ["minimal", "high", "none"] } } };
  const page = await at();
  try {
    await page.locator('[data-part="cc"]').click();
    const choices = glass(page).locator('[data-item="effort"]').getByRole("radio");
    await expect(choices).toHaveText(["Minimal", "High", "None"]);
    await choices.nth(1).click();
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: High");
    await choices.first().click();
    await expect.poll(() => sent("PATCH", "/api/config").map(c => c.body)).toEqual([{ effort: "high" }, { effort: "minimal" }]);
  } finally { await page.close(); }
});

test("Projects shows how many splice found, and no count when splice did not say", async () => {
  const found = s.answers["/api/projects"];
  try {
    for (const [answer, words] of [[found, ["2", "Project folders: 1"]], [() => Response.json({ error: "busy" }, { status: 500 }), ["—", "Not read"]]] as const) {
      s.answers["/api/projects"] = answer;
      const page = await at();
      try {
        await expect(page.locator('[data-part="projects"] .pt-fig')).toHaveText(words[0]);
        await expect(page.locator('[data-part="projects"]')).toContainText(words[1]);
      } finally { await page.close(); }
    }
  } finally { s.answers["/api/projects"] = found; }
}, 30_000);

test("When a budget runs out names each budget that is not in force, and an open panel follows the file", async () => {
  s.answers["GET /api/config"] = { effective: { ...effective, budgetDefaultAction: "warn" }, knobs: { budgetDefaultAction: { scope: "default" } } };
  const typo = "acme: The action must be warn or block, not 'blok'. This command has no cap until the row is fixed.";
  s.answers["GET /api/budgets"] = { unreadable: null, budgets: [], wrong_rows: [{ command: "acme", reason: typo }] };
  const page = await at();
  const edited = async (budgets: unknown) => {
    s.answers["GET /api/budgets"] = budgets;
    await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
  };
  try {
    await page.locator('[data-part="limits"]').click();
    const row = glass(page).locator('[data-item="budgetDefaultAction"]');
    await expect(row).toContainText(`budgets.json, ${typo}`);

    await edited({ unreadable: "/home/you/.splice/state/budgets.json could not be read", budgets: [], wrong_rows: [] });
    await expect(row).toContainText("no budget applies until the file is fixed");
    await expect(row).not.toContainText(typo);

    await edited({ unreadable: null, budgets: [], wrong_rows: [] });
    await expect(row).not.toContainText("no budget applies");
  } finally {
    await page.close();
    delete s.answers["GET /api/budgets"];
  }
}, 30_000);

test("every live daemon setting has an enabled control in a Settings panel", async () => {
  s.answers["GET /api/config"] = { effective: { ...effective, ...live, quotaPoll: "auto" }, knobs: { effort: { words: effortWords } } };
  const page = await at();
  const rows: Record<string, string> = {
    quotaPollIntervalMs: "planPoll", historyRetentionDays: "history", keepTranscriptCopies: "copies",
    transcriptCopyDays: "copies", activityRetentionDays: "labels", messageEdges: "edges",
    keepCodeModeWork: "codemode", keepCompactionSummaries: "compaction",
  };
  const seen = new Set<string>();
  try {
    for (const part of ["cc", "reasoning", "gates", "watch", "limits", "mcp", "storage", "projects", "internals"]) {
      await page.locator(`[data-part="${part}"]`).click();
      await expect(glass(page)).toBeVisible();
      const controls = glass(page).locator("[data-item]:has(button:enabled:visible, input:enabled:visible)");
      for (const id of await controls.evaluateAll(nodes => nodes.map(n => n.getAttribute("data-item")!))) seen.add(id);
      if (part === "reasoning") {
        for (const [key, name] of [["summary", "Detail"], ["showReasoning", "Show in"]] as const) {
          const choices = glass(page).locator(`[data-item="reasoning"] .eyebrow:text-is("${name}") + [role="radiogroup"]`);
          await expect(choices.locator('[role="radio"]:enabled:visible')).not.toHaveCount(0);
          seen.add(key);
        }
      }
      await page.keyboard.press("Escape");
    }
    bunExpect(Object.keys(live).filter(key => !seen.has(rows[key] ?? key))).toEqual([]);
  } finally { await page.close(); }
});

test("Settings uses the daemon's defaults only for unset values, keeping explicit null, false and zero", async () => {
  s.answers["GET /api/config"] = {
    effective: { ...effective, effort: "medium", progressLine: false, verbosity: null, maxInflight: 0, historyRetentionDays: null },
    layers: {
      defaults: { ...effective, effort: "medium", progressLine: true, verbosity: "low", maxInflight: 24, usageWarnPct: 95, historyRetentionDays: null },
      perHead: { beta: { maxInflight: 8 } },
    },
    knobs: {
      effort: { scope: "default", value: "medium", words: effortWords }, usageWarnPct: { scope: "default" },
      progressLine: { source: "env", scope: "env", value: false, env_names: ["CLAUDEX_PROGRESS_LINE", "SPLICE_PROGRESS_LINE"], env_name: "SPLICE_PROGRESS_LINE" },
      verbosity: { scope: "file", value: null }, maxInflight: { scope: "toml", value: 0 },
      historyRetentionDays: { scope: "default", value: null },
      telemetryOtlpEndpoint: { scope: "env", value: "[redacted]" }, telemetryOtlpHeaders: { scope: "env", value: "[redacted]" },
    },
  };
  s.answers["GET /api/history"] = { window: { forever: true, days: null } };
  const page = await at();
  try {
    await expect(page.locator('[data-part="limits"] .pt-fig')).toHaveText("95%");
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: Medium");
    await expect(page.locator('.gl[data-gate="acme"]')).toContainText("of no limit");
    await page.locator('[data-part="cc"]').click();
    const progress = glass(page).locator('[data-item="progressLine"]');
    await expect(progress).toContainText("Your shell · SPLICE_PROGRESS_LINE");
    await expect(progress.getByRole("radio", { name: "Off" })).toHaveAttribute("aria-checked", "true");
    await page.keyboard.press("Escape");
    await page.locator('[data-part="internals"]').click();
    await expect(glass(page).locator('[data-item="verbosity"]').getByRole("radio", { name: "Default" })).toHaveAttribute("aria-checked", "true");
    await expect(glass(page).locator('[data-item="otlp"] input')).toHaveValue("[redacted]");
    await expect(glass(page).locator('[data-item="otlp.headers"]')).toContainText("Set");
    await page.keyboard.press("Escape");
    await page.locator('[data-part="storage"]').click();
    await expect(glass(page).locator('[data-item="history"] [role="slider"]')).toHaveAttribute("aria-valuetext", "Forever");
  } finally {
    await page.close();
  }
});

test("unread overrides and history are not the factory settings", async () => {
  s.answers["GET /api/config"] = {
    effective: { ...effective, historyRetentionDays: null },
    layers: { defaults: { usageWarnPct: 95, historyRetentionDays: null } },
    knobs: { usageWarnPct: { scope: "env" }, historyRetentionDays: { scope: "default", value: null } },
  };
  s.answers["GET /api/history"] = {};
  const page = await at();
  try {
    await expect(page.locator('[data-part="limits"] .pt-fig')).toHaveText("—");
    await page.locator('[data-part="storage"]').click();
    await expect(glass(page)).toBeVisible();
    await expect(glass(page).locator('[data-item="history"]')).toHaveCount(0);
  } finally {
    await page.close();
  }
});

test("a missing configuration clears old settings without inventing values or losing usage history", async () => {
  const page = await at();
  try {
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: High");
    s.answers["GET /api/config"] = {};
    s.answers["GET /api/history"] = { window: { forever: false, days: 0 } };
    await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
    await expect(page.locator("#mcRunning")).toHaveText("Settings did not load");
    await expect(page.locator(".status .lamp")).toHaveCSS("background-color", "rgba(0, 0, 0, 0)");
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: —");
    await expect(page.locator('.gl[data-gate="acme"]')).not.toContainText(" of ");
    await expect(page.locator('[data-part="watch"] .pt-fig')).toContainText("—");
    await expect(page.locator('[data-part="internals"] .pt-fig')).toContainText("—");
    await expect(page.locator('[data-part="projects"]')).not.toContainText("Detected from git repos");
    await page.locator('[data-part="cc"]').click();
    await expect(glass(page)).toContainText("Settings did not load");
    await expect(glass(page).getByRole("radio")).toHaveCount(0);
    await page.keyboard.press("Escape");
    await page.locator('[data-part="storage"]').click();
    await expect(glass(page).locator('[data-item="history"] [role="slider"]')).toHaveAttribute("aria-valuetext", "Today");
    s.answers["GET /api/config"] = () => new Response(null, { status: 503 });
    await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
    await expect(page.locator("#mcRunning")).toHaveText("Not answering");
    await expect(page.locator(".status .lamp")).toHaveCSS("background-color", "rgba(0, 0, 0, 0)");
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: —");
  } finally {
    await page.close();
  }
});

test("the week's counts are the daemon's own, and today's peak is the daemon's, the idle commands under one line", async () => {
  const page = await at();
  try {
    await expect(page.locator('[data-part="watch"]')).toContainText("2,345");
    await expect(page.locator('[data-part="watch"]')).toContainText("2 min 5 s");
    await expect(page.locator('.gl[data-gate="acme"]')).toContainText("7");
    await expect(page.locator('.gl[data-gate="acme"]')).toContainText("of 12");
    await expect(page.locator('.gl[data-gate="*"]')).toContainText("1 more");
  } finally {
    await page.close();
  }
}, 30_000);

function commandConfig(target: "provider" | "head" | null) {
  s.answers["GET /api/topology"] = { topology: {
    heads: { acme: { provider: "pool" }, beta: { provider: "pool" } }, providers: { pool: {} },
  } };
  s.answers["GET /api/config"] = (url: URL) => {
    const head = url.searchParams.get("head");
    const source = head === "acme" ? "head" : head === "beta" ? "provider" : "default";
    return {
      effective: { ...effective, maxInflight: head ? 8 : 12 },
      layers: { defaults: effective, perHead: { "providers.pool": { maxInflight: 8 }, acme: { maxInflight: 8 }, beta: { maxInflight: 8 } } },
      knobs: {
        maxInflight: { value: head ? 8 : 12, scope: head ? "head" : "default", source, command_target: target },
        effort: { value: "high", words: effortWords, source: "default", command_target: target },
      },
    };
  };
  s.answers["PATCH /api/config"] = (_url: URL, body: Record<string, unknown>) => ({
    applied: body, rejected: {}, provider: { key: "pool", commands: ["acme", "beta"], knobs: target === "provider" ? Object.keys(body) : [] },
  });
}

async function idleLimit(page: Page, value: number) {
  await page.keyboard.press("Escape");
  await page.locator('.gl[data-gate="*"]').click();
  await expect(glass(page)).toContainText(`limit ${value}`);
  await page.keyboard.press("Escape");
}

// Hold the actual replies independently. A new version on the page marks the completed refresh.
for (const { last, shared, failed } of [
  { last: "save", shared: false }, { last: "refresh", shared: false },
  { last: "save", shared: true }, { last: "refresh", shared: true },
  { last: "save", shared: false, failed: true },
]) {
  const title = failed ? "a late save does not bring back controls after a failed read"
    : `a confirmed ${shared ? "provider limit" : "default effort"} survives when the ${last} finishes last`;
  test(title, async () => {
    if (shared) commandConfig("provider");
    const page = await at();
    const read = Promise.withResolvers<void>(), write = Promise.withResolvers<void>();
    try {
      const tile = page.locator(shared ? '.gl[data-gate="acme"]' : '[data-part="cc"]');
      await tile.click();
      const row = glass(page).locator(shared ? '[data-item="maxInflight"]' : '[data-item="effort"]');
      s.answers["GET /api/upgrade"] = { installed: "1.2.5" };
      if (failed) s.answers["GET /api/config"] = () => new Response(null, { status: 503 });
      await page.route("**/api/config*", async route => {
        const response = await route.fetch();
        await (route.request().method() === "PATCH" ? write : read).promise;
        await route.fulfill({ response });
      });
      const started = page.waitForRequest("**/api/config");
      await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
      await started;
      if (shared) await row.locator('button[title="16"]').click();
      else {
        await row.getByRole("button", { name: "High" }).click();
        await page.getByRole("menuitem", { name: "Low", exact: true }).click();
      }
      await expect(row.locator(".sv")).toHaveText("Saving");
      const expected = shared ? "of 16" : "Default effort: Low";
      if (last === "refresh") {
        write.resolve();
        await expect(tile).toContainText(expected);
      }
      read.resolve();
      await expect(page.locator('[data-part="splice"]')).toContainText("1.2.5");
      write.resolve();
      if (failed) {
        await expect(glass(page)).toContainText("Settings did not load");
        await expect(tile).toContainText("Default effort: —");
        await expect(glass(page).getByRole("radio")).toHaveCount(0);
      } else {
        await expect(tile).toContainText(expected);
        if (shared) await idleLimit(page, 16);
        else await expect(row.getByRole("button", { name: "Low" })).toBeVisible();
      }
    } finally {
      read.resolve();
      write.resolve();
      await page.close();
    }
  }, 30_000);
}

for (const { description, limit, beta, expected } of [
  { description: "unavailable source", limit: 4, beta: null, expected: 4 },
  { description: "equal local override", limit: 8, beta: { overrides: { maxInflight: "8" } }, expected: 8 },
  { description: "inherited limit", limit: 8, beta: {}, expected: 16 },
]) {
  test(`a provider edit and reset respect a sibling's ${description} when command reads fail`, async () => {
    commandConfig("provider");
    s.answers["GET /api/topology"] = beta === null ? () => new Response(null, { status: 503 }) : { topology: {
      heads: { acme: { provider: "pool" }, beta: { provider: "pool", ...beta } },
      providers: { pool: { overrides: { maxInflight: "8" } } },
    } };
    s.answers["GET /api/config"] = (url: URL) => url.searchParams.has("head") ? new Response(null, { status: 503 }) : {
      effective,
      layers: { perHead: { "providers.pool": { maxInflight: 8 }, acme: { maxInflight: 8 }, beta: { maxInflight: limit } } },
      knobs: { maxInflight: { value: 12, source: "default", command_target: "provider" } },
    };
    const page = await at();
    try {
      const gate = page.locator('.gl[data-gate="acme"]');
      await gate.click();
      const row = glass(page).locator('[data-item="maxInflight"]');
      await row.locator('button[title="16"]').click();
      await expect(gate).toContainText("of 16");
      await idleLimit(page, expected);
      await gate.click();
      await row.getByRole("button", { name: "Back to default" }).click();
      await expect(gate).toContainText("of 12");
      await idleLimit(page, expected === 16 ? 12 : limit);
    } finally {
      await page.close();
    }
  }, 30_000);
}

test("a provider reply without a command list still updates the selected command and known inheritors", async () => {
  commandConfig("provider");
  s.answers["PATCH /api/config"] = (_url: URL, body: unknown) => ({
    applied: body, provider: { key: "pool", knobs: ["maxInflight"] },
  });
  const page = await at();
  try {
    const gate = page.locator('.gl[data-gate="acme"]');
    await gate.click();
    await glass(page).locator('[data-item="maxInflight"] button[title="16"]').click();
    await expect(gate).toContainText("of 16");
    await idleLimit(page, 16);
  } finally {
    await page.close();
  }
}, 30_000);

test("a local limit and an inherited limit can match; editing the provider updates and resets both", async () => {
  commandConfig("provider");
  const page = await at();
  try {
    await page.locator('.gl[data-gate="acme"]').click();
    const limit = glass(page).locator('[data-item="maxInflight"]');
    await expect(limit).toContainText("This command");
    await expect(limit).toContainText("Edits provider pool");
    await limit.locator('button[title="16"]').click();
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="*"]').click();
    await expect(glass(page)).toContainText("limit 16");
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="acme"]').click();
    await expect(limit).toContainText("Provider");
    await limit.getByRole("button", { name: "Back to default" }).click();
    await expect(page.locator('.gl[data-gate="acme"]')).toContainText("of 12");
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="*"]').click();
    await expect(glass(page)).toContainText("limit 12");
  } finally {
    await page.close();
  }
});

test("a command-only edit leaves its sibling alone and a null command target offers no edit", async () => {
  commandConfig("head");
  const page = await at();
  try {
    await page.locator('[data-part="cc"]').click();
    await expect(glass(page).getByRole("button", { name: "Add command" })).toBeVisible();
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="acme"]').click();
    const limit = glass(page).locator('[data-item="maxInflight"]');
    await expect(limit).toContainText("Edits this command only");
    await limit.locator('button[title="16"]').click();
    await expect(page.locator('.gl[data-gate="acme"]')).toContainText("of 16");
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="*"]').click();
    await expect(glass(page)).toContainText("limit 8");
    commandConfig(null);
    await page.reload();
    await page.locator('[data-part="cc"]').click();
    await expect(glass(page)).toBeVisible();
    await expect(glass(page).getByRole("button", { name: /Add (command|provider)/ })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="acme"]').click();
    await expect(glass(page)).toContainText("Set in splice.toml");
    await expect(limit.getByRole("slider")).toHaveCount(0);
  } finally {
    await page.close();
  }
});

test("adding a provider names the shared destination and offers one reset for the pool", async () => {
  commandConfig("provider");
  const page = await at();
  try {
    await page.locator('[data-part="cc"]').click();
    await glass(page).getByRole("button", { name: "Add provider" }).click();
    await page.getByRole("menuitem", { name: /pool.*Shared by its commands/ }).click();
    await expect(glass(page).getByRole("button", { name: "Back to default" })).toHaveCount(1);
    await expect(glass(page)).toContainText("pool");
    await expect(glass(page)).toContainText("Shared by its commands");
    await expect(glass(page)).not.toContainText("providers.pool");
  } finally {
    await page.close();
  }
});

test("a provider gets its own value, saved for it alone, and Back to default takes it back", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="cc"]').click();
    await glass(page).getByRole("button", { name: "Add provider" }).click();
    await page.getByRole("menuitem", { name: /ChatGPT · beta/ }).click();
    await expect.poll(() => sent("PATCH", "/api/config").map((c) => `${c.query.get("head")} ${JSON.stringify(c.body)}`)).toContain('beta {"effort":"high"}');
    await glass(page).getByRole("button", { name: "Back to default" }).click();
    await expect.poll(() => sent("PATCH", "/api/config").map((c) => `${c.query.get("head")} ${JSON.stringify(c.body)}`)).toContain('beta {"effort":null}');
  } finally {
    await page.close();
  }
}, 30_000);

test("a value splice refuses reads Not saved with its reason and goes back; one read at start says At restart", async () => {
  refuse = { replayReasoning: "made-up reason" };
  const page = await at();
  try {
    await page.locator('[data-part="reasoning"]').click();
    const row = glass(page).locator(".lr", { hasText: "Reuse previous reasoning" }).first();
    await row.locator(".seg-o", { hasText: "Off" }).click();
    await expect(row.locator(".sv")).toContainText("Not saved");
    await expect(row).toContainText("made-up reason");
    await expect(row.getByRole("radio", { name: "On" })).toHaveAttribute("aria-checked", "true");
    await page.keyboard.press("Escape");
    await page.locator('.gl[data-gate="acme"]').click();
    const q = glass(page).locator(".lr", { hasText: "Queue size" }).first();
    await q.locator('button.notch-stop[title="1024"]').click();
    await expect(q.locator(".sv")).toContainText("At restart");
    await expect(page.locator("#needBtn")).toContainText("Restart · 1");
  } finally {
    await page.evaluate(() => sessionStorage.clear());
    await page.close();
  }
}, 30_000);

test("adding a project folder writes the whole list of folders", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="projects"]').click();
    await glass(page).getByRole("button", { name: "Add folder" }).first().click();
    await page.getByRole("menuitem", { name: /\/made\/b/ }).click();
    await expect.poll(() => sent("PATCH", "/api/config").map((c) => JSON.stringify(c.body))).toContain('{"projectsFolders":"/work/a:/made/b"}');
  } finally {
    await page.close();
  }
}, 30_000);

test("a pending command from an older tab still identifies the provider and allows restart", async () => {
  const page = await at();
  const errors: string[] = [];
  page.on("pageerror", e => errors.push(e.message));
  try {
    await page.evaluate(() => sessionStorage.setItem("splice-settings-at-restart", JSON.stringify([
      { key: "maxQueued", cmd: "beta", to: 256 }, { key: "maxQueued", cmd: "acme", provider: "pool", to: 128 },
    ])));
    await page.reload();
    await expect(page.locator('[data-part="splice"]')).toContainText("1.2.3");
    await page.locator('[data-part="splice"]').click();
    const restart = glass(page).locator('[data-item="restart"]');
    await expect(restart).toContainText("Queue size · ChatGPT · beta");
    await expect(restart).toContainText("Queue size · Provider pool");
    await expect(restart.getByRole("button", { name: "Restart when idle" })).toBeEnabled();
    await restart.getByRole("button", { name: "Restart now" }).click();
    await restart.locator(".lr-ask").getByRole("button", { name: "Restart now" }).click();
    await expect(restart.locator(".sv")).toContainText("Back", { timeout: 10_000 });
    await expect(restart).not.toContainText("Queue size");
    bunExpect(errors).toEqual([]);
  } finally {
    await page.close();
  }
}, 30_000);

for (const last of ["save", "refresh"]) for (const read of ["failed", "stale"]) {
  test(`a confirmed history window survives a ${read} read when the ${last} finishes last`, async () => {
    const page = await at();
    const get = Promise.withResolvers<void>(), put = Promise.withResolvers<void>();
    const errors: string[] = [];
    page.on("pageerror", e => errors.push(e.message));
    try {
      const storage = page.locator('[data-part="storage"]');
      await storage.click();
      const row = glass(page).locator('[data-item="history"]');
      const slider = row.getByRole("slider");
      await expect(slider).toHaveAttribute("aria-valuetext", "35 days");
      const refresh = async (installed: string) => {
        s.answers["GET /api/upgrade"] = { installed };
        await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
      };
      const unavailable = () => new Response(null, { status: 503 });
      if (read === "failed") s.answers["GET /api/history"] = unavailable;
      await page.route("**/api/history", async route => {
        if (route.request().method() === "PUT") {
          await put.promise;
          await route.fulfill({ json: {} });
        } else {
          const response = await route.fetch();
          await get.promise;
          await route.fulfill({ response });
        }
      });
      const started = page.waitForRequest("**/api/history");
      await refresh("1.2.5");
      await started;
      await row.locator('button[title="90 days"]').click();
      await expect(row.locator(".sv")).toHaveText("Saving");
      if (last === "refresh") {
        put.resolve();
        await expect(storage).toContainText("History 90 d");
      }
      get.resolve();
      const version = page.locator('[data-part="splice"]');
      await expect(version).toContainText("1.2.5");
      put.resolve();
      await expect(row.locator(".sv")).toHaveText("Applied");
      await expect(slider).toHaveAttribute("aria-valuetext", "90 days");
      await expect(storage).toContainText("History 90 d");
      if (read === "failed") {
        await expect(row).not.toContainText("9 MB");
        await expect(storage).not.toContainText("0 B on disk");
      }
      bunExpect(errors).toEqual([]);
      s.answers["GET /api/history"] = unavailable;
      await refresh("1.2.6");
      await expect(version).toContainText("1.2.6");
      await expect(row).toHaveCount(0);
    } finally {
      get.resolve();
      put.resolve();
      await page.close();
    }
  }, 30_000);
}

test("full prompts follow history until a retention is explicitly saved", async () => {
  s.answers["GET /api/history"] = { window: { forever: true } };
  s.answers["GET /api/config"] = { effective, knobs: { traceRetentionDays: { value: 7, source: "default" } } };
  const page = await at();
  try {
    await page.locator('[data-part="storage"]').click();
    const row = glass(page).locator('[data-item="traces"]');
    await row.getByRole("button", { name: "Follows usage history" }).click();
    await page.getByRole("menuitem", { name: "7 days", exact: true }).click();
    await expect.poll(() => sent("PATCH", "/api/config").map(c => c.body)).toEqual([{ traceRetentionDays: 7 }]);
    await expect(row.getByRole("button", { name: "7 days" })).toBeVisible();
  } finally { await page.close(); }
}, 30_000);

test("a gateway-only restart warns only about requests that cannot hand over", async () => {
  s.answers["GET /api/heads"] = { heads: [], providers: [
    { key: "safe", gate: { inflight: 3 }, hands_over: true },
    { key: "cut", gate: { inflight: 2 }, hands_over: false },
  ] };
  s.answers["GET /api/daemon/restart"] = { status: "idle", hands_over: true };
  const page = await at();
  try {
    await page.locator('[data-part="splice"]').click();
    const row = glass(page).locator('[data-item="restart"]');
    await expect(row).toContainText("5 running");
    await expect(row).not.toContainText("Answers in progress finish");
    await row.getByRole("button", { name: "Restart now" }).click();
    await expect(row.locator(".lr-ask")).toContainText("Restarting will interrupt 2 requests.");
    await expect(row.locator(".lr-ask")).toBeInViewport({ ratio: 1 });
    bunExpect(sent("POST", "/api/daemon/restart")).toHaveLength(0);
  } finally { await page.close(); }
}, 30_000);

test("a shorter usage history asks first, says what it deletes, and deletes only on the yes", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="storage"]').click();
    const row = glass(page).locator(".lr", { hasText: "Usage history" }).first();
    await row.locator('button.notch-stop[title="7 days"]').click();
    await expect(row.locator(".lr-ask")).toContainText("5 MB");
    await expect(row.locator(".lr-ask")).toContainText("1,234 requests");
    bunExpect(sent("PUT", "/api/history")).toHaveLength(0);
    s.answers["GET /api/history"] = () => new Response(null, { status: 503 });
    s.answers["GET /api/upgrade"] = { installed: "1.2.5" };
    await row.getByRole("button", { name: "Delete" }).click();
    await expect.poll(() => sent("PUT", "/api/history").map((c) => JSON.stringify(c.body))).toEqual([JSON.stringify({ days: 7, delete_before_epoch_ms: NOW - 7 * DAY })]);
    // The post-delete inventory refresh failed, not the window change.
    await expect(page.locator('[data-part="splice"]')).toContainText("1.2.5");
    await expect(row.getByRole("slider")).toHaveAttribute("aria-valuetext", "7 days");
    await expect(row.locator(".sv")).toContainText("Applied");
    await expect(row).not.toContainText("9 MB");
  } finally {
    await page.close();
  }
}, 30_000);

// Nov 21, 2026: a request is running in this world, so Restart now says what it cuts and takes a second press, as an
// upgrade and a rollback do (the page asks only while requests are running). This test still pressed it once.
test("upgrading, going back and restarting ask first while a request is running, send what they name, and Restart says when splice is back", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="splice"]').click();
    await glass(page).getByRole("button", { name: "Upgrade to 1.2.4" }).click();
    bunExpect(sent("POST", "/api/upgrade")).toHaveLength(0);
    await glass(page).getByRole("button", { name: "Upgrade", exact: true }).click();
    await expect.poll(() => sent("POST", "/api/upgrade").map((c) => JSON.stringify(c.body))).toEqual(['{"to":"1.2.4"}']);
    await glass(page).getByRole("button", { name: "Rollback to 1.2.2" }).click();
    await glass(page).getByRole("button", { name: "Rollback", exact: true }).click();
    await expect.poll(() => sent("POST", "/api/upgrade").map((c) => JSON.stringify(c.body))).toContain('{"rollback":true}');
    await glass(page).getByRole("button", { name: "Restart now" }).click();
    bunExpect(sent("POST", "/api/daemon/restart")).toHaveLength(0);
    await glass(page).locator(".lr-ask").getByRole("button", { name: "Restart now" }).click();
    await expect.poll(() => sent("POST", "/api/daemon/restart").map((c) => c.query.get("now"))).toEqual(["1"]);
    await expect(glass(page).locator(".lr", { hasText: "Restart now" }).locator(".sv")).toContainText("Back", { timeout: 10_000 });
  } finally {
    await page.close();
  }
}, 30_000);

test("an MCP server splice cannot share says why", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="mcp"]').click();
    await expect(glass(page).locator(".lr", { hasText: "Not shareable" })).toContainText("made-up-notes");
    await expect(glass(page).locator(".lr", { hasText: "Not shareable" })).toContainText("A different value in each session");
  } finally {
    await page.close();
  }
}, 30_000);

// Dec 22, 2026: the page could import servers and connect apps, as two separate rows; one button now does both.
test("Move all to Splice takes in every app's servers, connects every app, and says what an app kept for itself", async () => {
  const app = (id: string, label: string, connected: boolean, detected = true) => ({ id, label, detected, connected });
  const before = {
    servers: [{ name: "notes", transport: "http", source: "claude-code" }],
    available: [
      { name: "search", transport: "stdio", source: "codex", source_label: "Codex" },
      { name: "search", transport: "stdio", source: "agy", source_label: "Antigravity" },
      { name: "files", transport: "stdio", source: "agy", source_label: "Antigravity" },
    ],
    harnesses: [app("claude", "Claude Code", false), app("agy", "Antigravity", false), app("codex", "Codex", false, false)],
  };
  const after = { servers: [...before.servers, ...before.available.slice(1)], available: [], harnesses: [app("claude", "Claude Code", true), app("agy", "Antigravity", true), app("codex", "Codex", false, false)] };
  s.answers["GET /api/mcp/harnesses"] = before;
  s.answers["POST /api/mcp/harnesses/sync"] = { ok: true, outcomes: [{ harness: "agy", ok: true, changed: true, kept: ["notes"] }], state: after };
  const page = await at();
  try {
    await page.locator('[data-part="mcp"]').click();
    const row = glass(page).locator('[data-item="mcpMove"]');
    await expect(row).toContainText("2 servers from Codex and Antigravity · changed files are backed up");
    await row.getByRole("button", { name: "Move all to Splice" }).click();
    await expect(row.locator(".sv")).toContainText("Moved 2 · Antigravity keeps its own notes");
    bunExpect(sent("POST", "/api/mcp/harnesses/sync").map((c) => c.body)).toEqual([{ import: true, harnesses: ["claude", "agy"] }]);
    await expect(row).toContainText("Every app here uses the servers in Splice");
    await expect(row.getByRole("button")).toHaveCount(0);
  } finally {
    delete s.answers["GET /api/mcp/harnesses"];
    delete s.answers["POST /api/mcp/harnesses/sync"];
    await page.close();
  }
}, 30_000);

test("fresh null effort shows Default, partial provider reasoning deduplicates, and Add provider keeps restart state", async () => {
  const baseEffective = { ...effective, effort: null };
  const baseKnobs = Object.fromEntries(Object.entries(baseEffective).map(([k, v]) => [
    k, { value: v, words: k === "effort" ? effortWords : undefined, scope: "default", source: "default", disposition: k === "effort" ? "restart" : "live", editable: true, command_target: "provider" },
  ]));
  s.answers["GET /api/topology"] = { topology: {
    heads: { acme: { provider: "pool" }, beta: { provider: "pool" } }, providers: { pool: {} },
  } };
  s.answers["GET /api/config"] = (url: URL) => {
    const head = url.searchParams.get("head");
    if (head === "acme" || head === "beta") {
      return {
        effective: { ...baseEffective, summary: "concise" },
        layers: { defaults: baseEffective, perHead: { [head]: { summary: "concise" } } },
        knobs: {
          ...baseKnobs,
          summary: { value: "concise", source: "provider", scope: "head", disposition: "live", editable: true, command_target: "provider" },
          showReasoning: { value: "text", source: "default", scope: "default", disposition: "live", editable: true, command_target: "provider" },
        },
      };
    }
    return {
      effective: baseEffective,
      layers: { defaults: baseEffective, perHead: { acme: { summary: "concise" }, beta: { summary: "concise" } } },
      knobs: baseKnobs,
    };
  };
  s.answers["PATCH /api/config"] = (_u: URL, body: unknown) => {
    const b = body as Record<string, unknown>;
    return {
      applied: b, rejected: {}, restart_required: "effort" in b ? ["effort"] : [],
      provider: { key: "pool", knobs: Object.keys(b), commands: ["acme", "beta"] }, persisted: "splice.toml",
    };
  };
  const page = await at();
  try {
    await expect(page.locator('[data-part="cc"]')).toContainText("Default effort: Default");
    await page.locator('[data-part="reasoning"]').click();
    const reasoningRows = glass(page).locator('[data-item="reasoning:cmds"] .lr');
    await expect(reasoningRows).toHaveCount(1);
    await expect(reasoningRows.first()).toContainText("pool");
    await expect(reasoningRows.first()).toContainText("Shared by its commands");
    await page.keyboard.press("Escape");

    await page.locator('[data-part="cc"]').click();
    const effortCmds = glass(page).locator('[data-item="effort:cmds"]');
    await effortCmds.getByRole("button", { name: "Add provider" }).click();
    await page.locator(".menu button", { hasText: "pool" }).first().click();
    await expect.poll(() => sent("PATCH", "/api/config").map((c) => c.body)).toEqual([{ effort: "high" }]);
    await expect(effortCmds.locator(".lr").first().locator(".sv")).toContainText("At restart");
  } finally {
    await page.close();
  }
}, 30_000);

test("restart offers the exact parts that would go off and preserves the chosen wait", async () => {
  const path = "/api/daemon/restart";
  const post = "POST " + path;
  s.answers[post] = (url: URL) => url.searchParams.has("leave_out") ? { status: "draining" }
    : Response.json({ error: "Would switch off work", would_switch_off: [
      { part: "providers.work", reason: "missing certificate" },
    ] }, { status: 422 });
  const page = await at();
  try {
    await page.locator('[data-part="splice"]').click();
    const row = glass(page).locator('[data-item="restart"]');
    const wait = row.getByRole("button", { name: "Restart when idle" });
    await wait.click();
    await expect(row).toContainText("missing certificate");
    await row.getByRole("button", { name: "Cancel" }).click();
    bunExpect(sent("POST", path)).toHaveLength(1);
    await wait.click();
    await row.getByRole("button", { name: "Restart without providers.work" }).click();
    await expect.poll(() => sent("POST", path).map(c => c.query.toString()))
      .toEqual(["wait=1", "wait=1", "wait=1&leave_out=providers.work"]);
    await expect(row.locator(".sv")).toContainText("Back", { timeout: 10_000 });
  } finally {
    delete s.answers[post];
    await page.close();
  }
}, 30_000);
for (const [state, choice, button] of [
  ["lost", null, "Try again"],
  ["failed", null, "Try again"],
  ["failed", "set_aside", "Set aside and roll back"],
  ["failed", "leave_out_broken", "Restart without these parts"],
  ["failed", "unchecked", "Go on without the check"],
] as const) {
  test("Settings explains " + state + " and offers " + button, async () => {
    const rollback = choice === "set_aside";
    const run = {
      state, choice, started_at_epoch_millis: NOW, output: ["last output"],
      args: rollback ? ["upgrade", "--rollback"] : ["upgrade", "--to", "1.1.8"],
      said: state === "lost" ? null : "The release could not start.",
    };
    s.answers["GET /api/upgrade/run"] = { run };
    const page = await at();
    try {
      await page.locator('[data-part="splice"]').click();
      const row = glass(page).locator('[data-item="version"]');
      await expect(row).toContainText("Now on 1.2.3");
      await expect(row).toContainText(run.said || "last output");
      await expect(row).not.toContainText("Pending");
      await row.getByRole("button", { name: button, exact: true }).click();
      bunExpect(sent("POST", "/api/upgrade")).toHaveLength(0);
      await row.locator(".lr-ask").getByRole("button", { name: button }).click();
      const request = { ...(rollback ? { rollback: true } : { to: "1.1.8" }), ...(choice ? { with: choice } : {}) };
      await expect.poll(() => sent("POST", "/api/upgrade").map(c => c.body)).toEqual([request]);
    } finally { await page.close(); }
  }, 30_000);
}
