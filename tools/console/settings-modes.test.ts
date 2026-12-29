// Settings' Splice Mods modal (Night Deck; modes/README.md), through the real page against a stub daemon:
// the tile is named Splice Mods and counts real mods separately from Starter Templates; clicking it opens a full
// spacious modal dialog (not the narrow inspector lens) that closes on Escape or backdrop click; mods are grouped by
// mod with human-readable display names (never raw slugs as headings), split into Splice Mods and Starter Templates;
// hooks-only request-lifecycle mods render Request Lifecycle badges and hook moments; the master "Enable all Splice
// Mods" toggle switches all eligible real mods on/off at once while skipping templates and blocked mods (server_taken
// or [callers] off); per-mod Every session / All sessions and per-provider switches save at once and revert on refusal.
import { afterAll, beforeAll, beforeEach, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, servedFamilies, stub, type Stub } from "./deck-stub.ts";

type HeadRow = { on: boolean; from: string };
type CallerRow = { on: boolean; from: string };
type Mode = {
  name: string;
  display_name?: string;
  is_template?: boolean;
  external?: boolean;
  summary: string;
  kind: string;
  server: string;
  server_taken?: boolean;
  prompt: boolean;
  tools: { name: string; offered_as: string; description: string }[];
  resources: { uri: string; name: string; mimeType: string }[];
  hooks?: { moment: string; timeout_s: number; on_failure: string; worker: string | { kind: string } }[];
  callers_off: string[];
  on_for?: string[];
  on: { value: boolean; from: string };
  callers?: Record<string, CallerRow>;
  heads: Record<string, HeadRow>;
};

const state = (on: boolean, from = "manifest"): HeadRow => ({ on, from });
/** visual's row with splice.toml's [modes.visual] on at [on] (null: no table) */
const visualState = (on: boolean | null) => {
  const from = on === null ? "manifest" : "splice.toml";
  return {
    on: { value: on === true, from },
    heads: { acme: state(on === true, from), beta: state(on === true, from) },
    callers: { door: state(on === true, from), head: state(on === true, from), desktop: state(on !== false, from) },
  };
};
const visualMod = (): Mode => ({
  name: "visual",
  summary: "Lets the model draw charts, diagrams, small tools and whole pages.",
  kind: "mcp",
  server: "visual",
  server_taken: false,
  prompt: true,
  tools: [{ name: "show_widget", offered_as: "mcp__visual__show_widget", description: "Draw an inline widget." }],
  resources: [{ uri: "ui://visual/reply.html", name: "reply", mimeType: "text/html;profile=mcp-app" }],
  hooks: [],
  callers_off: [],
  on_for: ["desktop"],
  ...visualState(null),
});
const fresh = (): Mode[] => [
  {
    name: "template",
    summary: "Says back the text it is given: a mode to copy.",
    kind: "door",
    server: "template",
    prompt: true,
    tools: [{ name: "say_back", offered_as: "mcp__template__say_back", description: "Say the text back." }],
    resources: [],
    hooks: [],
    callers_off: ["desktop"],
    on: { value: false, from: "manifest" },
    callers: { door: state(false), head: state(false), desktop: state(false, "never") },
    heads: { acme: state(false), beta: state(false) },
  },
  {
    name: "templateapp",
    summary: "Shows a note as a page beside the conversation: an mcp mode to copy.",
    kind: "mcp",
    server: "templateapp",
    server_taken: false,
    prompt: true,
    tools: [{ name: "show_note", offered_as: "mcp__templateapp__show_note", description: "Show a note." }],
    resources: [{ uri: "ui://templateapp/note", name: "note", mimeType: "text/html;profile=mcp-app" }],
    hooks: [],
    callers_off: [],
    on: { value: false, from: "manifest" },
    callers: { door: state(false), head: state(false), desktop: state(false) },
    heads: { acme: state(false), beta: state(false) },
  },
  {
    name: "ccdsession",
    summary: "Suggested follow-up tasks and session chapters for sessions on the door.",
    kind: "door",
    server: "ccd_session",
    prompt: false,
    tools: [{ name: "spawn_task", offered_as: "mcp__ccd_session__spawn_task", description: "Suggest a follow-up task." }],
    resources: [],
    hooks: [],
    callers_off: ["desktop"],
    on: { value: true, from: "manifest" },
    callers: { door: state(true), head: state(true), desktop: state(false, "never") },
    heads: { acme: state(true), beta: state(false, "never") },
  },
  {
    name: "tableapp",
    summary: "Renders a Markdown table as an interactive sortable MCP App.",
    kind: "mcp",
    server: "tableapp",
    server_taken: false,
    prompt: true,
    tools: [{ name: "render_table", offered_as: "mcp__tableapp__render_table", description: "Render a sortable table." }],
    resources: [{ uri: "ui://tableapp/table", name: "table", mimeType: "text/html;profile=mcp-app" }],
    hooks: [],
    callers_off: [],
    on: { value: false, from: "manifest" },
    callers: { door: state(false), head: state(false), desktop: state(false) },
    heads: { acme: state(false), beta: state(false) },
  },
  {
    name: "gather",
    summary: "Gathers workspace context automatically before each request.",
    kind: "door",
    server: "gather",
    prompt: false,
    tools: [],
    resources: [],
    hooks: [{ moment: "before_request", timeout_s: 5, on_failure: "open", worker: "in-process" }],
    callers_off: [],
    on: { value: false, from: "manifest" },
    callers: { door: state(false), head: state(false), desktop: state(false) },
    heads: { acme: state(false), beta: state(false) },
  },
];

let modes: Mode[] = fresh();
let refuseFor: Record<string, string> = {};

function applyPut(name: string, body: unknown): Mode | Response {
  if (refuseFor[name]) return Response.json({ error: refuseFor[name] }, { status: 409 });
  const m = modes.find((x) => x.name === name);
  if (!m) return Response.json({ error: `no mode ${name}` }, { status: 404 });
  const b = (body ?? {}) as { on?: boolean | null; heads?: Record<string, boolean | null> };
  if ("on" in b) {
    if (m.on_for && m.on_for.length) {
      Object.assign(m, visualState(b.on ?? null));
    } else {
      const next = b.on === null ? false : !!b.on;
      const from = b.on === null ? "manifest" : "splice.toml";
      m.on = { value: next, from };
      for (const h of Object.keys(m.heads)) {
        if (m.heads[h]!.from !== "never" && m.heads[h]!.from !== "head") m.heads[h] = state(next, from);
      }
      if (m.callers) {
        for (const c of Object.keys(m.callers)) {
          if (m.callers[c]!.from !== "never") m.callers[c] = state(next, from);
        }
      }
    }
  }
  if (b.heads) {
    for (const [h, v] of Object.entries(b.heads)) {
      if (m.heads[h]?.from === "never") continue;
      m.heads[h] = v === null ? state(m.on.value, m.on.from) : state(v, "head");
    }
  }
  return m;
}

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: { inflight: 0 } }, { key: "beta", label: "claude-beta", gate: { inflight: 0 } }] },
    ...servedFamilies([{key: "acme", family: "openai", provider: "acme"}, {key: "beta", family: "xai", provider: "beta"}]),
    "/api/config": { effective: { effort: "high" }, layers: { perHead: {} }, knobs: {} },
    "/api/upgrade": { installed: "1.2.3", latest: "1.2.3", rollback_target: null },
    "/api/modes": () => ({ modes }),
    "PUT /api/modes/visual": (_u: URL, body: unknown) => applyPut("visual", body),
    "PUT /api/modes/template": (_u: URL, body: unknown) => applyPut("template", body),
    "PUT /api/modes/templateapp": (_u: URL, body: unknown) => applyPut("templateapp", body),
    "PUT /api/modes/ccdsession": (_u: URL, body: unknown) => applyPut("ccdsession", body),
    "PUT /api/modes/tableapp": (_u: URL, body: unknown) => ({ ...applyPut("tableapp", body), not_published: ["Claude-3p: the folder is read-only"] }),
    "PUT /api/modes/gather": (_u: URL, body: unknown) => applyPut("gather", body),
    "PUT /api/modes/takenapp": (_u: URL, body: unknown) => applyPut("takenapp", body),
    "PUT /api/modes/blockedmod": (_u: URL, body: unknown) => applyPut("blockedmod", body),
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});
beforeEach(() => { modes = fresh(); refuseFor = {}; s.calls.length = 0; });

async function at(): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto(`${s.url}/settings.html`);
  await expect(page.locator('[data-part="splice"]')).toContainText("1.2.3", { timeout: 10_000 });
  return page;
}
const modal = (page: Page) => page.locator('.mods-modal[role="dialog"][aria-modal="true"]');
const card = (page: Page, mode: string) => modal(page).locator(`[data-mod-card="${mode}"]`);
const expand = async (page: Page, mode: string) => {
  const c = card(page, mode);
  if (!(await c.evaluate((el) => el.classList.contains("is-expanded")))) {
    await c.locator(`[data-mod-toggle="${mode}"]`).click();
  }
};
const cmdRow = (page: Page, mode: string, cmd: string) => card(page, mode).locator(`[data-mode="${mode}"][data-cmd="${cmd}"]`);
const putsFor = (name: string) => s.calls.filter((c) => c.method === "PUT" && c.path === `/api/modes/${name}`).map((c) => c.body);

test("Splice Mods tile counts real mods separately from templates and opens a full spacious modal with collapsible rows, display names, and split sections", async () => {
  const page = await at();
  try {
    const part = page.locator('[data-part="modes"]');
    await expect(part.locator(".pt-name")).toHaveText("Splice Mods");
    await expect(part.locator(".pt-fig")).toHaveText("1 of 3 on");
    await expect(part).toContainText("2 templates");

    await part.click();
    const m = modal(page);
    await expect(m).toBeVisible();
    // opens the spacious full modal, NOT the narrow inspector lens
    await expect(page.locator(".lens:not([hidden])")).toHaveCount(0);
    const box = await m.boundingBox();
    bunExpect(box).not.toBeNull();
    bunExpect(box!.width).toBeGreaterThan(1100);
    await expect(m.locator("#modsModalTitle")).toHaveText("Splice Mods");

    // real Splice Mods section uses human-readable display names, never raw slugs as primary headings
    const realSec = m.locator('[data-section="real"]');
    await expect(realSec.locator(".mod-name")).toHaveText([
      "Claude Desktop Sessions",
      "Context Gatherer",
      "Interactive Tables",
    ]);
    // Starter Templates section is split out cleanly with human-readable display names
    const tplSec = m.locator('[data-section="templates"]');
    await expect(tplSec.locator(".mod-name")).toHaveText([
      "Door Mod Template",
      "MCP App Mod Template",
    ]);

    // Cards start collapsed for fast scanning with badges, counts, and quick toggle visible
    await expect(card(page, "tableapp").locator(".mod-card-body")).toBeHidden();
    await expect(card(page, "gather")).toContainText("Request Lifecycle");
    await expect(card(page, "gather")).toContainText("before_request");
    await expect(card(page, "gather")).toContainText("1 hook");
    await expect(card(page, "tableapp")).toContainText("MCP App");
    await expect(card(page, "tableapp")).toContainText("1 tool");
    await expect(card(page, "ccdsession")).toContainText("Door Tools");

    // Expanding a card reveals its tools, descriptions, and caller notes
    await expand(page, "tableapp");
    await expect(card(page, "tableapp").locator(".mod-card-body")).toBeVisible();
    await expect(card(page, "tableapp")).toContainText("mcp__tableapp__render_table");
    await expand(page, "ccdsession");
    await expect(card(page, "ccdsession")).toContainText("Not offered to Claude Desktop's own sessions");

    // Expand all / Collapse all toggles every visible card
    await m.getByRole("button", { name: "Expand all" }).click();
    await expect(m.locator(".mod-card.is-expanded")).toHaveCount(5);
    await m.getByRole("button", { name: "Collapse all" }).click();
    await expect(m.locator(".mod-card.is-expanded")).toHaveCount(0);

    // Quick On/Off toggle in collapsed header works without expanding the card
    await card(page, "tableapp").locator('[data-mod-quick="tableapp"]').getByRole("radio", { name: "On" }).click();
    await expect.poll(() => putsFor("tableapp")).toEqual([{ on: true }]);
    await expect(card(page, "tableapp").locator(".mod-card-body")).toBeHidden();
    // and the card says which Claude Desktop folder did not get it
    await expect(card(page, "tableapp")).toContainText("Saved, but Claude Desktop was not updated: Claude-3p: the folder is read-only");

    // Escape closes the modal
    await page.keyboard.press("Escape");
    await expect(m).toBeHidden();

    // Backdrop click also closes the modal
    await part.click();
    await expect(m).toBeVisible();
    await page.locator(".mods-backdrop").click({ position: { x: 10, y: 10 } });
    await expect(m).toBeHidden();
  } finally {
    await page.close();
  }
}, 30_000);

test("Enable all Splice Mods turns all eligible real mods on and off in one click, skipping templates and blocked mods", async () => {
  modes = [
    ...fresh(),
    visualMod(),
    {
      name: "takenapp",
      summary: "Conflicts with a user MCP server.",
      kind: "mcp",
      server: "takenapp",
      server_taken: true,
      prompt: false,
      tools: [{ name: "ping", offered_as: "mcp__takenapp__ping", description: "Ping." }],
      resources: [],
      hooks: [],
      callers_off: [],
      on: { value: false, from: "manifest" },
      callers: { door: state(false), head: state(false), desktop: state(false) },
      heads: { acme: state(false), beta: state(false) },
    },
    {
      name: "blockedmod",
      summary: "Turned off for every caller.",
      kind: "door",
      server: "blockedmod",
      prompt: false,
      tools: [{ name: "noop", offered_as: "mcp__blockedmod__noop", description: "Noop." }],
      resources: [],
      hooks: [],
      callers_off: ["door", "head", "desktop"],
      on: { value: false, from: "manifest" },
      callers: { door: state(false, "never"), head: state(false, "never"), desktop: state(false, "never") },
      heads: { acme: state(false, "never"), beta: state(false, "never") },
    },
  ];
  const page = await at();
  try {
    await page.locator('[data-part="modes"]').click();
    const master = modal(page).locator('[data-item="mods:all"]');
    await expect(master).toContainText("Enable all Splice Mods");
    await expect(master).toContainText("skips Starter Templates");
    await expect(master).toContainText("2 blocked");
    await expect(card(page, "takenapp")).toContainText("Server name taken by your MCP server");
    await expect(card(page, "blockedmod")).toContainText("Disabled for all callers");

    // Click On: enables all eligible real mods (tableapp, gather, visual; ccdsession is already fully on)
    await master.getByRole("radio", { name: "On" }).click();
    await expect(master.locator(".sv")).toContainText("All on");
    const putPaths = s.calls.filter((c) => c.method === "PUT").map((c) => c.path);
    bunExpect(putPaths).toContain("/api/modes/tableapp");
    bunExpect(putPaths).toContain("/api/modes/gather");
    bunExpect(putPaths).toContain("/api/modes/visual");
    bunExpect(putPaths).not.toContain("/api/modes/template");
    bunExpect(putPaths).not.toContain("/api/modes/templateapp");
    bunExpect(putPaths).not.toContain("/api/modes/takenapp");
    bunExpect(putPaths).not.toContain("/api/modes/blockedmod");
    await expect(page.locator('[data-part="modes"] .pt-fig')).toHaveText("4 of 6 on");

    // Click Off: turns off all 4 eligible real mods without touching templates or blocked mods
    s.calls.length = 0;
    await master.getByRole("radio", { name: "Off" }).click();
    await expect(master.locator(".sv")).toContainText("All off");
    const offPaths = s.calls.filter((c) => c.method === "PUT").map((c) => c.path);
    bunExpect(offPaths.sort()).toEqual(["/api/modes/ccdsession", "/api/modes/gather", "/api/modes/tableapp", "/api/modes/visual"]);
    await expect(page.locator('[data-part="modes"] .pt-fig')).toHaveText("0 of 6 on");

    // Partial refusal on Enable all shows inline error feedback while keeping mods that succeeded
    refuseFor.gather = "splice.toml locked";
    await master.getByRole("radio", { name: "On" }).click();
    await expect(master.locator(".lr-why")).toContainText("Context Gatherer: splice.toml locked");
    await expect(page.locator('[data-part="modes"] .pt-fig')).toHaveText("3 of 6 on");
  } finally {
    await page.close();
  }
}, 30_000);

test("a mod on for Claude Desktop alone says what Desktop and the terminal get, and its switch sets every session", async () => {
  modes = [...fresh(), visualMod()];
  const page = await at();
  const every = () => card(page, "visual").locator('[data-mode="visual"][data-every]');
  const now = () => card(page, "visual").locator('[data-item="mode:visual:every"] .lr-now');
  try {
    const part = page.locator('[data-part="modes"]');
    await expect(part.locator(".pt-fig")).toHaveText("2 of 4 on");
    await part.click();
    await expand(page, "visual");
    await expect(card(page, "visual").locator(".mod-name")).toHaveText("Visual Stage");
    await expect(every().getByRole("radio", { name: "Default" })).toHaveAttribute("aria-checked", "true");
    await expect(now()).toContainText("Now on in Claude Desktop, off in claude in a terminal. Default: on in Claude Desktop only.");
    await expect(card(page, "visual")).toContainText("In the terminal, by provider");
    await expect(cmdRow(page, "visual", "acme").getByRole("radio", { name: "Off" })).toHaveAttribute("aria-checked", "true");

    await every().getByRole("radio", { name: "On" }).click();
    await expect.poll(() => putsFor("visual")).toEqual([{ on: true }]);
    await expect(now()).toContainText("Now on in Claude Desktop, on in claude in a terminal.");
    await expect(cmdRow(page, "visual", "acme").getByRole("radio", { name: "On" })).toHaveAttribute("aria-checked", "true");

    await every().getByRole("radio", { name: "Off" }).click();
    await expect.poll(() => putsFor("visual")).toEqual([{ on: true }, { on: false }]);
    await expect(now()).toContainText("Now off in Claude Desktop, off in claude in a terminal.");
    await expect(part.locator(".pt-fig")).toHaveText("1 of 4 on");

    await every().getByRole("radio", { name: "Default" }).click();
    await expect.poll(() => putsFor("visual")).toEqual([{ on: true }, { on: false }, { on: null }]);
    await expect(now()).toContainText("Now on in Claude Desktop, off in claude in a terminal.");
  } finally {
    await page.close();
  }
}, 30_000);

test("per-provider switch saves at once, clears overrides back to default, marks never-offered providers, and reverts on refusal", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="modes"]').click();
    await expand(page, "ccdsession");
    await expand(page, "tableapp");
    await expand(page, "template");
    // beta is never offered ccdsession
    const beta = cmdRow(page, "ccdsession", "beta");
    await expect(beta).toContainText("Never offered on this provider");
    await expect(beta.getByRole("radio")).toHaveCount(0);

    // toggle acme on tableapp (On -> override, Off -> clears override)
    const acme = cmdRow(page, "tableapp", "acme");
    await acme.getByRole("radio", { name: "On" }).click();
    await expect.poll(() => putsFor("tableapp")).toEqual([{ heads: { acme: true } }]);
    await expect(cmdRow(page, "tableapp", "acme").locator(".sv")).toContainText("Applied");
    await expect(page.locator('[data-part="modes"] .pt-fig')).toHaveText("2 of 3 on");

    await cmdRow(page, "tableapp", "acme").getByRole("radio", { name: "Off" }).click();
    await expect.poll(() => putsFor("tableapp")).toEqual([{ heads: { acme: true } }, { heads: { acme: null } }]);

    // refusal reverts switch and displays inline reason
    refuseFor.template = "splice.toml could not be written";
    const tplAcme = cmdRow(page, "template", "acme");
    await tplAcme.getByRole("radio", { name: "On" }).click();
    await expect(tplAcme.locator(".lr-why")).toHaveText("splice.toml could not be written");
    await expect(tplAcme.getByRole("radio", { name: "Off" })).toHaveAttribute("aria-checked", "true");
  } finally {
    await page.close();
  }
}, 30_000);

test("search input filters Splice Mods and Starter Templates cleanly", async () => {
  const page = await at();
  try {
    await page.locator('[data-part="modes"]').click();
    const search = modal(page).locator(".mods-search");
    await search.fill("before_request");
    await expect(modal(page).locator(".mod-name")).toHaveText(["Context Gatherer"]);
    await expect(modal(page).locator('[data-section="templates"]')).toHaveCount(0);

    await search.fill("not-a-real-mod");
    await expect(modal(page)).toContainText('No Splice Mods match "not-a-real-mod"');
  } finally {
    await page.close();
  }
}, 30_000);
