// Settings' Claude Code Desktop Policy part (GET and PATCH /api/desktop/policy), through the real page against a stub
// daemon with made-up keys: a choice the daemon holds no value for says Default, never "null"; Enter in a list's field
// adds the entry, empties the field and draws the glass again; every control waits while a save is out, so a second
// press can't race the first; and a value splice refuses keeps its reason under its row across later reads, until it saves.
import { afterAll, beforeAll, beforeEach, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, stub, type Stub } from "./deck-stub.ts";

type ModelOption = { id: string; label: string; provider: string };
type Key = {
  key: string; label: string; description: string; type: string;
  options?: string[]; models?: ModelOption[]; min?: number; max?: number; max_chars?: number; def: unknown;
};
const KEYS: Key[] = [
  { key: "codeDefaultPermissionMode", label: "Permission mode", description: "How Code asks first", type: "enum", options: ["manual", "acceptEdits", "plan", "auto", "dontAsk", "bypassPermissions"], def: null },
  {
    key: "autoModeClassifierModel",
    label: "Auto mode classifier model",
    description: "Gateway model ID for auto mode security checks",
    type: "model",
    models: [
      { id: "claude-sonnet-5", label: "Sonnet 5", provider: "claude" },
      { id: "claude-codex--gpt-6.2-sol", label: "GPT-6.2 Sol", provider: "codex" },
    ],
    def: null,
  },
  {
    key: "autoModeRules",
    label: "Auto mode rules",
    description: "Allow, soft deny, hard deny, environment, and shell check rules",
    type: "auto_mode_rules",
    max_chars: 16384,
    def: null,
  },
  { key: "mcpToolTimeoutSec", label: "MCP tool timeout", description: "How long one MCP tool call may run", type: "integer", min: 60, max: 3600, def: 1800 },
  { key: "coworkEgressAllowedHosts", label: "Cowork hosts", description: "Hosts Cowork may reach", type: "hosts", def: ["*"] },
  { key: "artifactsDesignSystemPlugins", label: "Design systems", description: "Design system plugins for Design canvases (name@marketplace)", type: "plugin_refs", def: null },
  { key: "keepAwakeEnabled", label: "Keep awake", description: "Keep the computer awake", type: "boolean", def: true },
];
let held: Record<string, unknown> = {};
/** the values Desktop's own configuration holds that the console never set */
let kept: Record<string, unknown> = {};
/** a PATCH waits for this before it is answered, while a test holds it */
let hold: Promise<void> | null = null;

const snapshot = () => ({
  groups: [{ id: "code", title: "Code & models", keys: KEYS.map(({ def, ...k }) => ({
    ...k, default: def, effective: held[k.key] ?? kept[k.key] ?? def, override: held[k.key] ?? null, overridden: k.key in held,
  })) }],
  locked: ["inferenceProvider"], overrides_error: null, ignored: [], restart_required: false,
});

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: { inflight: 0 } }] },
    "/api/status": { registry: [{ key: "acme", label: "claude-acme", family: "openai" }] },
    "/api/config": { effective: { effort: "high" }, layers: { perHead: {} }, knobs: {} },
    "/api/upgrade": { installed: "1.2.3", latest: "1.2.3", rollback_target: null },
    "GET /api/desktop/policy": () => snapshot(),
    "PATCH /api/desktop/policy": async (_u: URL, body: unknown) => {
      if (hold) await hold;
      const b = body as Record<string, unknown>;
      const t = b.mcpToolTimeoutSec;
      if (typeof t === "number" && (t < 60 || t > 3600)) {
        return Response.json({ error: "mcpToolTimeoutSec: expected a whole number from 60 to 3600", keys: { mcpToolTimeoutSec: "expected a whole number from 60 to 3600" } }, { status: 400 });
      }
      for (const [k, v] of Object.entries(b)) { if (v === null) { delete held[k]; delete kept[k]; } else held[k] = v; }
      return { ...snapshot(), published: 1 };
    },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});
beforeEach(() => { held = {}; kept = {}; hold = null; s.calls.length = 0; });

async function glass(): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto(`${s.url}/settings.html`);
  await expect(page.locator('[data-part="desktop"] .pt-name')).toHaveText("Claude Code Desktop Policy", { timeout: 10_000 });
  await expect(page.locator('[data-part="desktop"] .pt-fig')).toHaveText("Defaults", { timeout: 10_000 });
  await expect(page.locator('[data-part="desktop"] .pt-cap')).toHaveText("Policy active · 0 custom overrides", { timeout: 10_000 });
  await page.locator('[data-part="desktop"]').click();
  await expect(page.locator(".lens:not([hidden]) h3")).toHaveText("Claude Code Desktop Policy");
  await expect(page.locator(".lens:not([hidden]) .dp-intro")).toContainText("Policy is active with built-in defaults");
  return page;
}
const row = (page: Page, key: string) => page.locator(`.lens:not([hidden]) [data-item="dp:${key}"]`);
const patches = () => s.calls.filter((c) => c.method === "PATCH" && c.path === "/api/desktop/policy");

test("a choice splice holds no value for says Default, never null", async () => {
  const page = await glass();
  try {
    await expect(row(page, "codeDefaultPermissionMode").locator(".pickbtn-v")).toHaveText("Default");
  } finally {
    await page.close();
  }
}, 30_000);

test("a value Desktop's own configuration keeps is not called Default, and Reset puts the default back", async () => {
  kept = { mcpToolTimeoutSec: 600 };
  const page = await glass();
  try {
    const timeout = row(page, "mcpToolTimeoutSec");
    await expect(timeout).toContainText("Kept in Desktop");
    await expect(timeout.locator("input")).toHaveValue("600");
    await expect(row(page, "keepAwakeEnabled").getByRole("button", { name: "Reset" })).toHaveCount(0);
    await timeout.getByRole("button", { name: "Reset" }).click();
    await expect(timeout.locator("input")).toHaveValue("1800");
    await expect(timeout.getByRole("button", { name: "Reset" })).toHaveCount(0);
    bunExpect(patches().map((c) => c.body)).toEqual([{ mcpToolTimeoutSec: null }]);
  } finally {
    await page.close();
  }
}, 30_000);

test("Enter in a list's field adds the entry once, empties the field and draws the glass again", async () => {
  const page = await glass();
  try {
    const field = row(page, "coworkEgressAllowedHosts").locator("input");
    await field.fill("api.example.com");
    await field.press("Enter");
    await expect(row(page, "coworkEgressAllowedHosts").locator(".kvs b")).toHaveText(["*", "api.example.com"]);
    await expect(row(page, "coworkEgressAllowedHosts").locator("input")).toHaveValue("");
    bunExpect(patches().length).toBe(1);
    bunExpect(patches()[0]!.body).toEqual({ coworkEgressAllowedHosts: ["*", "api.example.com"] });
  } finally {
    await page.close();
  }
}, 30_000);

test("every control waits while a save is out, and the save draws the glass again", async () => {
  const page = await glass();
  let release = () => {};
  hold = new Promise<void>((r) => { release = r; });
  try {
    await row(page, "keepAwakeEnabled").getByRole("radio", { name: "Off" }).click();
    await expect(row(page, "mcpToolTimeoutSec").locator("input")).toBeDisabled();
    await expect(row(page, "keepAwakeEnabled").getByRole("radio", { name: "On" })).toBeDisabled();
    release();
    await expect(row(page, "keepAwakeEnabled").getByRole("button", { name: "Reset" })).toBeVisible();
    await expect(row(page, "mcpToolTimeoutSec").locator("input")).toBeEnabled();
    bunExpect(patches().length).toBe(1);
  } finally {
    release();
    await page.close();
  }
}, 30_000);

test("a refused value keeps its reason across later reads, and Enter saves a good one that clears it", async () => {
  const page = await glass();
  try {
    const field = row(page, "mcpToolTimeoutSec").locator("input");
    await field.fill("5");
    await field.press("Enter");
    await expect(row(page, "mcpToolTimeoutSec").locator(".lr-why")).toHaveText("expected a whole number from 60 to 3600");
    await expect(row(page, "mcpToolTimeoutSec").locator("input")).toHaveValue("1800");
    // the new version is drawn only once every read of that round, the policy's among them, has landed
    s.answers["/api/upgrade"] = { installed: "1.2.4", latest: "1.2.4", rollback_target: null };
    const later = page.waitForResponse((r) => new URL(r.url()).pathname === "/api/desktop/policy" && r.request().method() === "GET");
    await page.evaluate(() => dispatchEvent(new CustomEvent("splice:signed-in")));
    await later;
    await expect(page.locator('[data-part="splice"]')).toContainText("1.2.4");
    await expect(row(page, "mcpToolTimeoutSec").locator(".lr-why")).toHaveText("expected a whole number from 60 to 3600");

    await row(page, "mcpToolTimeoutSec").locator("input").fill("600");
    await row(page, "mcpToolTimeoutSec").locator("input").press("Enter");
    await expect(row(page, "mcpToolTimeoutSec").locator(".lr-why")).toHaveCount(0);
    await expect(row(page, "mcpToolTimeoutSec").locator("input")).toHaveValue("600");
    bunExpect(patches().length).toBe(2);
  } finally {
    await page.close();
  }
}, 30_000);

test("autoModeClassifierModel picks a served gateway model, accepts a custom model ID, and resets to Default", async () => {
  const page = await glass();
  try {
    const modelRow = row(page, "autoModeClassifierModel");
    await expect(modelRow.locator(".pickbtn-v")).toHaveText("Default (Claude Code)");

    // Select a served gateway model from the dropdown.
    await modelRow.locator(".pickbtn").click();
    await page.getByRole("menuitem", { name: /GPT-6\.2 Sol/ }).click();
    await expect(modelRow.locator(".pickbtn-v")).toHaveText("GPT-6.2 Sol");
    bunExpect(patches()[0]!.body).toEqual({ autoModeClassifierModel: "claude-codex--gpt-6.2-sol" });

    // Enter a custom model ID and apply with Enter.
    const customInput = modelRow.locator(".dp-model-custom input");
    await customInput.fill("claude-openrouter--custom-reviewer");
    await customInput.press("Enter");
    await expect(modelRow.locator(".pickbtn-v")).toHaveText("claude-openrouter--custom-reviewer");
    bunExpect(patches()[1]!.body).toEqual({ autoModeClassifierModel: "claude-openrouter--custom-reviewer" });

    // Reload and confirm persisted custom model ID.
    await page.reload();
    await page.locator('[data-part="desktop"]').click();
    await expect(row(page, "autoModeClassifierModel").locator(".pickbtn-v")).toHaveText("claude-openrouter--custom-reviewer");

    // Pick Default (Claude Code) to clear override.
    await row(page, "autoModeClassifierModel").locator(".pickbtn").click();
    await page.getByRole("menuitem", { name: /Default \(Claude Code\)/ }).click();
    await expect(row(page, "autoModeClassifierModel").locator(".pickbtn-v")).toHaveText("Default (Claude Code)");
    bunExpect(patches()[2]!.body).toEqual({ autoModeClassifierModel: null });
  } finally {
    await page.close();
  }
}, 30_000);

test("autoModeRules edits shell check, sections, $defaults toggles, enforces 16,384-char cap, persists on reload, and resets", async () => {
  const page = await glass();
  try {
    const rulesRow = row(page, "autoModeRules");
    await rulesRow.locator("[data-amr-toggle]").click();

    // Toggle Check every shell command on.
    await rulesRow.locator(".dp-amr-shell").getByRole("radio", { name: "On" }).click();

    // $defaults checkboxes start checked for allow, soft_deny, hard_deny.
    await expect(rulesRow.locator('[data-amr-defaults="allow"]')).toBeChecked();
    await expect(rulesRow.locator('[data-amr-defaults="soft_deny"]')).toBeChecked();
    await expect(rulesRow.locator('[data-amr-defaults="hard_deny"]')).toBeChecked();

    // Add rules to all four sections.
    await rulesRow.locator('[data-amr-input="allow"]').fill("Allow running unit tests");
    await rulesRow.locator('[data-amr-input="allow"]').press("Enter");
    await rulesRow.locator('[data-amr-input="allow"]').fill("Temporary rule");
    await rulesRow.locator('[data-amr-add="allow"]').click();
    await expect(rulesRow.locator('[data-amr-section="allow"] .kvs b')).toHaveText(["Allow running unit tests", "Temporary rule"]);

    // Remove the second allow rule.
    await rulesRow.locator('[data-amr-section="allow"] .kvs div').nth(1).getByRole("button", { name: "Remove" }).click();
    await expect(rulesRow.locator('[data-amr-section="allow"] .kvs b')).toHaveText(["Allow running unit tests"]);

    // Add soft_deny rule and uncheck Keep built-in defaults ($defaults) on soft_deny.
    await rulesRow.locator('[data-amr-input="soft_deny"]').fill("Block editing prod manifests");
    await rulesRow.locator('[data-amr-input="soft_deny"]').press("Enter");
    await rulesRow.locator('[data-amr-defaults="soft_deny"]').uncheck();

    // Add hard_deny and environment rules.
    await rulesRow.locator('[data-amr-input="hard_deny"]').fill("Never leak secrets");
    await rulesRow.locator('[data-amr-input="hard_deny"]').press("Enter");
    await rulesRow.locator('[data-amr-input="environment"]').fill("registry.internal");
    await rulesRow.locator('[data-amr-input="environment"]').press("Enter");

    // Verify oversized rule triggers 16,384-char cap warning and disables Save.
    const huge = "a".repeat(16_400);
    await rulesRow.locator('[data-amr-input="environment"]').fill(huge);
    await rulesRow.locator('[data-amr-add="environment"]').click();
    await expect(rulesRow.locator("[data-amr-size]")).toHaveClass(/is-over/);
    await expect(rulesRow.locator(".dp-amr-warn")).toContainText("Exceeds 16,384-character limit");
    await expect(rulesRow.locator("[data-amr-save]")).toBeDisabled();

    // Remove oversized rule -> counter recovers and Save is enabled.
    await rulesRow.locator('[data-amr-section="environment"] .kvs div').nth(1).getByRole("button", { name: "Remove" }).click();
    await expect(rulesRow.locator("[data-amr-size]")).not.toHaveClass(/is-over/);
    await expect(rulesRow.locator("[data-amr-save]")).toBeEnabled();

    // Save rules and verify exact PATCH payload.
    await rulesRow.locator("[data-amr-save]").click();
    await expect(rulesRow.locator("[data-amr-save]")).toBeDisabled();
    bunExpect(patches().length).toBe(1);
    bunExpect(patches()[0]!.body).toEqual({
      autoModeRules: {
        allow: ["$defaults", "Allow running unit tests"],
        soft_deny: ["Block editing prod manifests"],
        hard_deny: ["$defaults", "Never leak secrets"],
        environment: ["registry.internal"],
        classifyAllShell: true,
      },
    });

    // Full page reload -> open Desktop Policy -> expand rules -> verify persisted state.
    await page.reload();
    await page.locator('[data-part="desktop"]').click();
    const reloadedRow = row(page, "autoModeRules");
    await reloadedRow.locator("[data-amr-toggle]").click();
    await expect(reloadedRow.locator(".dp-amr-shell").getByRole("radio", { name: "On" })).toHaveAttribute("aria-checked", "true");
    await expect(reloadedRow.locator('[data-amr-defaults="allow"]')).toBeChecked();
    await expect(reloadedRow.locator('[data-amr-defaults="soft_deny"]')).not.toBeChecked();
    await expect(reloadedRow.locator('[data-amr-defaults="hard_deny"]')).toBeChecked();
    await expect(reloadedRow.locator('[data-amr-section="allow"] .kvs b')).toHaveText(["Allow running unit tests"]);
    await expect(reloadedRow.locator('[data-amr-section="soft_deny"] .kvs b')).toHaveText(["Block editing prod manifests"]);
    await expect(reloadedRow.locator('[data-amr-section="hard_deny"] .kvs b')).toHaveText(["Never leak secrets"]);
    await expect(reloadedRow.locator('[data-amr-section="environment"] .kvs b')).toHaveText(["registry.internal"]);

    // Reset to default sends null.
    await reloadedRow.locator("[data-amr-reset]").click();
    await expect(reloadedRow.locator('[data-amr-section="allow"] .kvs')).toContainText("No custom rules");
    bunExpect(patches()[1]!.body).toEqual({ autoModeRules: null });
  } finally {
    await page.close();
  }
}, 30_000);

test("background reads do not blink or rebuild an open Desktop Policy lens when data is unchanged, and update quietly when data changes", async () => {
  const page = await glass();
  try {
    // Mark existing header node and observe any is-entering blink animation on .lens
    await page.evaluate(() => {
      const lens = document.querySelector(".lens:not([hidden])")!;
      lens.querySelector(".hd")!.setAttribute("data-kept", "1");
      (window as unknown as { __enters: number }).__enters = 0;
      new MutationObserver(() => {
        if (lens.classList.contains("is-entering")) (window as unknown as { __enters: number }).__enters++;
      }).observe(lens, { attributes: true, attributeFilter: ["class"] });
    });

    // Trigger an unchanged background read -> zero DOM rebuild, zero enter animation
    const beforeGets = s.calls.filter((c) => c.method === "GET" && c.path === "/api/desktop/policy").length;
    await page.evaluate(() => dispatchEvent(new CustomEvent("splice:signed-in")));
    await expect.poll(() => s.calls.filter((c) => c.method === "GET" && c.path === "/api/desktop/policy").length).toBeGreaterThan(beforeGets);
    await page.waitForTimeout(300);
    await expect(page.locator(".lens:not([hidden]) .hd[data-kept='1']")).toHaveCount(1);
    bunExpect(await page.evaluate(() => (window as unknown as { __enters: number }).__enters)).toBe(0);

    // Mutate server state and trigger another background read -> updates in place with zero blink animation
    held.keepAwakeEnabled = false;
    const beforeGets2 = s.calls.filter((c) => c.method === "GET" && c.path === "/api/desktop/policy").length;
    await page.evaluate(() => dispatchEvent(new CustomEvent("splice:signed-in")));
    await expect.poll(() => s.calls.filter((c) => c.method === "GET" && c.path === "/api/desktop/policy").length).toBeGreaterThan(beforeGets2);
    await expect(page.locator('[data-part="desktop"] .pt-fig')).toHaveText("1 override");
    await expect(row(page, "keepAwakeEnabled").getByRole("radio", { name: "Off" })).toHaveAttribute("aria-checked", "true");
    bunExpect(await page.evaluate(() => (window as unknown as { __enters: number }).__enters)).toBe(0);
  } finally {
    await page.close();
  }
}, 30_000);

test("plugin_refs list renders name@marketplace placeholder and saves entries on Enter", async () => {
  const page = await glass();
  try {
    const field = row(page, "artifactsDesignSystemPlugins").locator("input");
    await expect(field).toHaveAttribute("placeholder", "name@marketplace");
    await field.fill("brand-kit@acme-marketplace");
    await field.press("Enter");
    await expect(row(page, "artifactsDesignSystemPlugins").locator(".kvs b")).toHaveText(["brand-kit@acme-marketplace"]);
    bunExpect(patches()[0]!.body).toEqual({ artifactsDesignSystemPlugins: ["brand-kit@acme-marketplace"] });
  } finally {
    await page.close();
  }
}, 30_000);
