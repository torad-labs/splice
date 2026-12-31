// modes-console: splice's Settings page has a Splice Mods tile that opens every mode `GET /api/modes` lists, each on
// a card: its display name, its summary, what kind it is, the tools it adds as the model sees them, the callers it is
// never offered to, and an On/Off switch per provider. A press saves at once through `PUT /api/modes/<name>` and the
// switch shows what the daemon answered; a press back to the mode's own default clears the provider's entry; a provider
// the mode is never offered on has no switch to press; a refused save says why and leaves the switch where it was.

import { afterAll, beforeAll, describe, expect as bunExpect, test } from "bun:test";
import { type Browser, type Page, expect } from "@playwright/test";
import { NARROW, WIDE, browser, daemon, open, world, type Daemon } from "../console-night-deck/lib/deck.ts";

type HeadRow = { on: boolean; from: string };
type Row = { name: string; on: { value: boolean; from: string }; heads: Record<string, HeadRow>; [k: string]: unknown };

const TEMPLATE: Row = {
  name: "template",
  display_name: "Door Mod Template",
  is_template: true,
  summary: "Says back the text it is given: a mode to copy.",
  kind: "door",
  server: "template",
  prompt: true,
  tools: [{ name: "say_back", offered_as: "mcp__template__say_back", description: "Say the text back." }],
  resources: [],
  callers_off: ["desktop"],
  on: { value: false, from: "manifest" },
  heads: { "claude-splice": { on: false, from: "manifest" }, acme: { on: false, from: "manifest" } },
};

const VISUAL: Row = {
  name: "visual",
  display_name: "Visual Stage",
  is_template: false,
  summary: "Draws a picture beside the answer.",
  kind: "mcp",
  server: "visual",
  prompt: false,
  tools: [{ name: "show_visual", offered_as: "mcp__visual__show_visual", description: "Show a picture.", _meta: { ui: { resourceUri: "ui://visual/app.html" } } }],
  resources: [{ uri: "ui://visual/app.html", name: "app", mimeType: "text/html;profile=mcp-app" }],
  callers_off: [],
  on: { value: true, from: "manifest" },
  heads: { "claude-splice": { on: true, from: "manifest" }, acme: { on: false, from: "never" } },
};

let rows: Record<string, Row>;
const fresh = () => ({ template: structuredClone(TEMPLATE), visual: structuredClone(VISUAL) });

/** What the daemon does with a PUT: a head set to true or false is the head's own, null is the mode's default again.
 *  A save for acme on the template is refused. */
function saved(req: Request, url: URL, body: unknown): Response | unknown {
  if (req.method !== "PUT") return new Response("", { status: 405 });
  const name = decodeURIComponent(url.pathname.split("/").pop() ?? "");
  const row = rows[name];
  if (!row) return Response.json({ error: `no mode is named ${name}` }, { status: 404 });
  const heads = ((body ?? {}) as { heads?: Record<string, boolean | null> }).heads ?? {};
  if (name === "template" && "acme" in heads) return Response.json({ error: "splice.toml could not be written: boom" }, { status: 400 });
  for (const [h, v] of Object.entries(heads)) {
    row.heads[h] = v === null ? { on: row.on.value, from: row.on.from === "splice.toml" ? "splice.toml" : "manifest" } : { on: v, from: "head" };
  }
  return row;
}

let b: Browser;
let d: Daemon;

beforeAll(async () => {
  rows = fresh();
  b = await browser();
  d = daemon(
    world({
      "/api/modes": () => ({ modes: [rows.template, rows.visual] }),
      "/api/modes/template": saved,
      "/api/modes/visual": saved,
    }),
  );
}, 30_000);

afterAll(async () => {
  await b?.close();
  d?.stop();
});

const card = (o: { page: Page }, name: string) => o.page.locator(`[data-mod-card="${name}"]`);
const row = (o: { page: Page }, name: string, provider: string) => card(o, name).locator(`[data-mode="${name}"][data-cmd="${provider}"]`);
const sw = (o: { page: Page }, name: string, provider: string, v: "On" | "Off") => row(o, name, provider).getByRole("radio", { name: v });
const puts = () => d.seen.filter((x) => x.method === "PUT" && x.path.startsWith("/api/modes/"));
/** A card starts collapsed: its tools and switches show once it is opened. */
const expand = (o: { page: Page }, name: string) => card(o, name).locator(`[data-mod-toggle="${name}"]`).click();

describe("modes-console", () => {
  test("Settings has a Splice Mods tile, and it opens the mods", async () => {
    const o = await open(b, d, "settings.html");
    try {
      const tile = o.page.locator('[data-part="modes"]');
      await expect(tile).toContainText("Splice Mods", { timeout: 10_000 });
      await tile.click();
      await expect(card(o, "template")).toBeVisible({ timeout: 10_000 });
      await expect(card(o, "visual")).toBeVisible();
      bunExpect(o.errors).toEqual([]);
    } finally {
      await o.close();
    }
  }, 90_000);

  test("each mode shows its name, summary, kind, tools and who it leaves out, at both widths and in both themes", async () => {
    for (const size of [NARROW, WIDE]) {
      for (const theme of ["night", "day"] as const) {
        const o = await open(b, d, "settings.html#modes", size, theme);
        try {
          const t = card(o, "template");
          await expect(t).toBeVisible({ timeout: 10_000 });
          await expand(o, "template");
          for (const words of ["Door Mod Template", TEMPLATE.summary as string, "mcp__template__say_back", "Answered inside Splice", "Not offered to Claude Desktop's own sessions"]) {
            await expect(t).toContainText(words);
          }
          await expect(sw(o, "template", "claude-splice", "On")).toHaveAttribute("aria-checked", "false");
          await expect(sw(o, "template", "claude-splice", "Off")).toHaveAttribute("aria-checked", "true");
          const v = card(o, "visual");
          await expand(o, "visual");
          for (const words of ["Visual Stage", VISUAL.summary as string, "mcp__visual__show_visual", "MCP server"]) await expect(v).toContainText(words);
          await expect(v).not.toContainText("Not offered to Claude Desktop's own sessions");
          await expect(sw(o, "visual", "claude-splice", "On")).toHaveAttribute("aria-checked", "true");
          bunExpect(o.errors).toEqual([]);
        } finally {
          await o.close();
        }
      }
    }
  }, 180_000);

  test("a press saves at once and the switch shows what the daemon answered; back to the default clears the entry", async () => {
    rows = fresh();
    const o = await open(b, d, "settings.html#modes");
    try {
      const before = puts().length;
      await expand(o, "template");
      await sw(o, "template", "claude-splice", "On").click();
      await expect(sw(o, "template", "claude-splice", "On")).toHaveAttribute("aria-checked", "true", { timeout: 10_000 });
      bunExpect(puts().slice(before).map((x) => [x.path, x.body])).toEqual([["/api/modes/template", { heads: { "claude-splice": true } }]]);
      await sw(o, "template", "claude-splice", "Off").click();
      await expect(sw(o, "template", "claude-splice", "Off")).toHaveAttribute("aria-checked", "true", { timeout: 10_000 });
      bunExpect(puts().slice(before + 1).map((x) => [x.path, x.body])).toEqual([["/api/modes/template", { heads: { "claude-splice": null } }]]);
      bunExpect(o.errors).toEqual([]);
    } finally {
      await o.close();
    }
  }, 90_000);

  test("a provider the mode is never offered on has no switch to press, and says why", async () => {
    rows = fresh();
    const o = await open(b, d, "settings.html#modes");
    try {
      await expect(card(o, "visual")).toBeVisible({ timeout: 10_000 });
      await expand(o, "visual");
      await expect(row(o, "visual", "acme")).toContainText("Never offered on this provider");
      await expect(row(o, "visual", "acme").getByRole("radio")).toHaveCount(0);
    } finally {
      await o.close();
    }
  }, 90_000);

  test("a refused save says why, and the switch stays where it was", async () => {
    rows = fresh();
    const o = await open(b, d, "settings.html#modes");
    try {
      await expect(card(o, "template")).toBeVisible({ timeout: 10_000 });
      await expand(o, "template");
      await sw(o, "template", "acme", "On").click();
      await expect(row(o, "template", "acme").locator(".lr-why")).toContainText("boom", { timeout: 10_000 });
      await expect(sw(o, "template", "acme", "On")).toHaveAttribute("aria-checked", "false");
      await expect(sw(o, "template", "acme", "Off")).toHaveAttribute("aria-checked", "true");
    } finally {
      await o.close();
    }
  }, 90_000);
});
