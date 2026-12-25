// Teams (Night Deck): each live team is a band, its members a map with today's messages on the wires; a member's glass
// changes its role, model, login and instructions on the routes the console has always used, asks before it stops a
// session, and answers the question a member waits on, a folder trust question read off its screen included, with the
// client's own option number and words; a team ends only once asked, its sessions ended and the team archived; the
// sessions on no team become a team. Through the real page against a stub daemon with made-up rows. (Rewritten from
// teams-trust and account-reads' Teams case; teams-restored and teams-walk pinned the old page's form rows, bars and
// tags, which the approved page does not have.)
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, servedFamilies, stub, type Stub } from "./deck-stub.ts";

const MIN = 60_000, NOW = Date.now();
const proj = { id: "/work/harbor", name: "harbor", label: "harbor" };
const session = (id: string, name: string, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "claude", route: "head", availability: "live", status: "idle", cwd: "/work/harbor",
  repo: { root: "/work/harbor" }, project: proj, account: "work", last: { role: "assistant", text: `${name} finished a step.`, ts: NOW - MIN },
  status_updated_at: NOW - 2 * MIN, ...over,
});
const SESSIONS = [
  session("s-lead", "chart-lead", { status: "working" }),
  session("s-build", "chart-builder"),
  session("s-loose", "tide-reader"),
];
const TEAM = {
  id: "t1", name: "harbor-crew", goal: "Chart the harbor", repo: "/work/harbor", archived: false,
  slots: [
    { id: "lead", role: "Lead", head: "claude", lead: true, session: "s-lead", instructions: "Plan first." },
    { id: "builder", role: "Builder", head: "claude", lead: false, session: "s-build" },
    { id: "reviewer", role: "Reviewer", head: "claude", lead: false, session: "s-trust" },
  ],
};
const ENDED = { id: "t9", name: "old-dock", goal: "", repo: "/work/dock", archived: true, slots: [], updated_epoch_millis: NOW - 3 * 86_400_000 };
// the trust panel as SessionDrive.offered serves it, for a start that stopped before its session registered
const TRUST = {
  asked: "Security guide",
  panel: [{ text: "Accessing workspace:" }, { text: "/work/harbor" }, { text: "Quick safety check: Is this a project you created or one you trust? (Like your own code)" }],
  choices: [{ choice: 1, label: "No, exit" }, { choice: 2, label: "Yes, I trust this folder" }],
};
const week = (turns: number, cost: number) => ({ turns, tokens: { input: 0, cache_read: 0, cache_write: 0, output: turns * 100 }, cost_usd: cost });

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "claude", label: "claude-splice", gate: {} }, { key: "codex", label: "codex", gate: {} }] },
    ...servedFamilies([{key: "claude", family: "anthropic", provider: "claude", models: [["made-up-opus", "Made Opus"], ["made-up-sonnet", "Made Sonnet"]]}, {key: "codex", family: "openai", provider: "codex", models: [["made-up-gpt", "Made GPT"]]}]),
    "/api/models": { heads: [{ head: "claude", models: [{ id: "made-up-opus", label: "Made Opus" }, { id: "made-up-sonnet", label: "Made Sonnet" }] }, { head: "codex", models: [{ id: "made-up-gpt", label: "Made GPT" }] }] },
    "/api/sessions": { reading: true, sessions: SESSIONS },
    "/api/teams": { teams: [TEAM, ENDED] },
    "/api/accounts": { accounts: [
      { label: "work", display_name: "Work login", heads: ["claude"], provider: "anthropic", kind: "client", seven_day_used_percent: 94 },
      { label: "home", display_name: "Home login", heads: ["claude"], provider: "anthropic", kind: "client", seven_day_used_percent: 12 },
    ] },
    "/api/teams/t1/economics": { slots: [{ slot: "lead", week: week(1200, 40) }, { slot: "builder", week: week(300, 10) }, { slot: "reviewer", week: week(0, 0) }] },
    "/api/teams/t1/chat": { state: "on", messages: [
      { at: NOW - 30 * MIN, from_slot: "lead", to_slot: "builder", text: "Take the tide table." },
      { at: NOW - 20 * MIN, from_slot: "builder", to_slot: "lead", text: "Done with the table." },
    ] },
    "/api/teams/t1/slots/reviewer/screen": TRUST,
    "PUT /api/teams": { id: "t2" },
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

async function at(): Promise<Page> {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto(`${s.url}/teams.html`);
  await expect(page.locator('.band[data-team="t1"] .mb')).toHaveCount(3, { timeout: 10_000 });
  return page;
}
const glass = (page: Page) => page.locator(".lens:not([hidden])");
const member = (page: Page, slot: string) => page.locator(`.band[data-team="t1"] [data-member="${slot}"]`);
const sent = (method: string, path: string) => s.calls.filter((c) => c.method === method && c.path === path).map((c) => c.body);
const lr = (page: Page, name: string) => glass(page).locator(".lr").filter({ has: page.locator(".lr-nm", { hasText: name }) });

test("a team's band carries its week, its lead's login and today's messages on the wire; ended teams are not bands", async () => {
  const page = await at();
  try {
    const band = page.locator('.band[data-team="t1"]');
    await expect(band.locator(".tc")).toContainText("1.5k");
    await expect(band.locator(".tc")).toContainText("$50");
    await expect(band.locator(".tc-login")).toContainText("Work login");
    await expect(band.locator(".tc-login")).toContainText("94% of week");
    await expect(page.locator('.band[data-team="t9"]')).toHaveCount(0);
    await band.locator(".msg").first().click();
    await expect(glass(page).locator("h3")).toHaveText("Messages today");
    await expect(glass(page)).toContainText("Take the tide table.");
    await expect(glass(page)).toContainText("Done with the table.");
  } finally {
    await page.close();
  }
}, 30_000);

test("a member's glass changes its role, model, login and instructions through the team's routes", async () => {
  const page = await at();
  try {
    await member(page, "builder").click();
    await lr(page, "Role").getByRole("radio", { name: "Reviewer" }).click();
    await expect.poll(() => sent("PUT", "/api/teams/t1").map((b) => (b as { slots: { id: string; role: string }[] }).slots.find((x) => x.id === "builder")?.role)).toEqual(["Reviewer"]);
    await lr(page, "Model").getByRole("radio", { name: "Made Sonnet" }).click();
    await expect.poll(() => sent("PUT", "/api/teams/t1").map((b) => (b as { slots: { id: string; model?: string }[] }).slots.find((x) => x.id === "builder")?.model).pop()).toBe("made-up-sonnet");
    // the login pick offers this command's own logins, by the names Accounts gives them
    await lr(page, "Login").locator(".pickbtn").click();
    const offered = (await page.locator(".menu:not([hidden]) button[role=menuitem]").allInnerTexts()).join(" | ");
    bunExpect(offered).toContain("Work login");
    bunExpect(offered).toContain("Home login");
    await page.locator(".menu:not([hidden]) button", { hasText: "Home login" }).click();
    await expect.poll(() => sent("PUT", "/api/teams/t1").map((b) => (b as { slots: { id: string; account?: string }[] }).slots.find((x) => x.id === "builder")?.account).pop()).toBe("home");
    await glass(page).locator("textarea").fill("Run the checks first.");
    await lr(page, "Instructions").getByRole("button", { name: "Save" }).click();
    await expect.poll(() => sent("PUT", "/api/teams/t1/slots/builder/instructions")).toEqual([{ instructions: "Run the checks first." }]);
  } finally {
    await page.close();
  }
}, 40_000);

// Nov 21, 2026: the glass was drawn again after every read, changed or not, so a menu opened in it closed by itself
// within five seconds. The test above failed on a slow machine when a read landed between opening the login menu and
// pressing a login. Here two reads that change nothing land while the menu is open.
test("a read that changes nothing leaves an open glass as the person has it, with the menu they opened in it", async () => {
  const page = await at();
  try {
    await member(page, "builder").click();
    await lr(page, "Login").locator(".pickbtn").click();
    const menu = page.locator(".menu:not([hidden])");
    await expect(menu.locator("button[role=menuitem]", { hasText: "Home login" })).toBeVisible();
    // a mark on the glass's own heading: a glass drawn again has a new heading, without it
    await glass(page).locator(".hd").evaluate((el) => el.setAttribute("data-kept", "1"));
    const reads = () => s.calls.filter((c) => c.method === "GET" && c.path === "/api/teams").length;
    const before = reads();
    await expect.poll(reads, { timeout: 20_000 }).toBeGreaterThanOrEqual(before + 2);
    await expect(glass(page).locator(".hd[data-kept]")).toHaveCount(1);
    await expect(menu.locator("button[role=menuitem]", { hasText: "Home login" })).toBeVisible();
    await menu.locator("button", { hasText: "Home login" }).click();
    await expect.poll(() => sent("PUT", "/api/teams/t1").map((b) => (b as { slots: { id: string; account?: string }[] }).slots.find((x) => x.id === "builder")?.account).pop()).toBe("home");
  } finally {
    await page.close();
  }
}, 40_000);

// Rewritten Nov 19, 2026: stopping and ending are one action (the owner's law of that day); the row says beforehand
// what a press stops, and no ask stands between the press and the act.
test("Stop says whose session it ends and stops it on its one press", async () => {
  const page = await at();
  try {
    await member(page, "builder").click();
    await expect(glass(page)).toContainText("Stop ends chart-builder's session");
    await glass(page).getByRole("button", { name: "Stop", exact: true }).click();
    await expect.poll(() => sent("POST", "/api/teams/t1/slots/builder/stop").length).toBe(1);
  } finally {
    await page.close();
  }
}, 30_000);

test("a member stopped at the folder trust question needs you, and its answer is the client's own number and words", async () => {
  const page = await at();
  try {
    await expect(member(page, "reviewer")).toHaveClass(/is-needs/);
    await expect(member(page, "reviewer")).toContainText("Quick safety check: Is this a project you created or one you trust?");
    await member(page, "reviewer").click();
    await expect(glass(page).locator(".ask .opt")).toHaveText([/No, exit/, /Yes, I trust this folder/]);
    bunExpect(sent("POST", "/api/teams/t1/slots/reviewer/answer")).toHaveLength(0);
    await glass(page).locator(".ask .opt", { hasText: "Yes, I trust this folder" }).click();
    await expect.poll(() => sent("POST", "/api/teams/t1/slots/reviewer/answer")).toEqual([{ choice: 2, label: "Yes, I trust this folder", asked: TRUST.asked, panel: TRUST.panel }]);
  } finally {
    await page.close();
  }
}, 30_000);

// Dec 24, 2026: the glass drew the question without the command, dropped the words typed for "No", and never said that
// splice had refused an answer.
test("a member's permission shows the command it runs, a refused answer says why and keeps the typed words, and an accepted one sends them", async () => {
  const no = "No, and tell Claude what to do differently (esc)";
  const screen = (command: string) => ({
    asked: "Do you want to proceed?",
    panel: [{ text: "Bash command" }, { text: command, framed: true }, { text: "Do you want to proceed?" }],
    choices: [{ choice: 1, label: "Yes" }, { choice: 2, label: no }],
  });
  let command = "rm -rf build", refuse = true;
  const on = stub({
    ...s.answers,
    "/api/sessions": { reading: true, sessions: [session("s-lead", "chart-lead"), session("s-build", "chart-builder", {
      status: "waiting", waiting_for: "permission", last: { role: "assistant", tool: "Bash", text: JSON.stringify({ command: "ls" }), ts: NOW - MIN },
    })] },
    "/api/teams": { teams: [{ ...TEAM, slots: TEAM.slots.slice(0, 2) }] },
    "/api/teams/t1/slots/builder/screen": () => screen(command),
    "POST /api/teams/t1/slots/builder/answer": () => (refuse ? Response.json({ error: "the screen no longer shows that choice" }, { status: 409 }) : {}),
  });
  const bodies = (path: string) => on.calls.filter((c) => c.method === "POST" && c.path === path).map((c) => c.body);
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const refuseWith = async (words: string) => {
    await glass(page).locator(".ask .opt", { hasText: no }).click();
    await glass(page).locator(".ask .opt-say input").fill(words);
    await glass(page).locator(".ask .opt-say input").press("Enter");
  };
  try {
    await page.goto(`${on.url}/teams.html`);
    await member(page, "builder").click({ timeout: 10_000 });
    await expect(glass(page).locator(".ask-cmd")).toContainText("rm -rf build");
    // a call is named, never shown as its raw input
    await expect(lr(page, "Last message")).toContainText("Tool call: Bash");
    await expect(lr(page, "Last message")).not.toContainText("{");
    command = "rm -rf dist";
    await expect(glass(page).locator(".ask-cmd")).toContainText("rm -rf dist", { timeout: 10_000 });
    await refuseWith("Only clean the cache");
    await expect(glass(page)).toContainText("Not answered: the screen no longer shows that choice", { timeout: 10_000 });
    await expect(glass(page)).toContainText("Your words are kept under Message below.");
    await expect(lr(page, "Message").locator("input")).toHaveValue("Only clean the cache");
    bunExpect(bodies("/api/sessions/s-build/say")).toEqual([]);
    refuse = false;
    await refuseWith("Only clean the cache");
    const { asked, panel } = screen("rm -rf dist"), answer = { choice: 2, label: no, asked, panel };
    await expect.poll(() => bodies("/api/teams/t1/slots/builder/answer")).toEqual([answer, answer]);
    await expect.poll(() => bodies("/api/sessions/s-build/say")).toEqual([{ text: "Only clean the cache" }]);
    await expect(glass(page)).not.toContainText("Not answered");
  } finally {
    await page.close();
    on.stop();
  }
}, 40_000);

test("a member asked two questions in one call shows the one its screen is on", async () => {
  const asks = ["Keep the old table?", "Delete the new table?"].map((question) => ({ question, options: ["Yes", "No"], multi: false }));
  const screen = { asked: asks[1]!.question, panel: [{ text: asks[1]!.question }], choices: [{ choice: 1, label: "Yes" }, { choice: 2, label: "No" }] };
  const on = stub({
    ...s.answers,
    "/api/sessions": { reading: true, sessions: [session("s-lead", "chart-lead"), session("s-build", "chart-builder", {
      status: "waiting", waiting_for: "input needed", last: { role: "assistant", tool: "AskUserQuestion", text: "{}", ts: NOW - MIN, asks },
    })] },
    "/api/teams": { teams: [{ ...TEAM, slots: TEAM.slots.slice(0, 2) }] },
    "/api/teams/t1/slots/builder/screen": screen,
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${on.url}/teams.html`);
    await member(page, "builder").click({ timeout: 10_000 });
    await expect(glass(page).locator(".ask-q")).toHaveText("Delete the new table?");
    await glass(page).locator(".ask .opt", { hasText: "Yes" }).click();
    await expect.poll(() => on.calls.filter((c) => c.path === "/api/teams/t1/slots/builder/answer").map((c) => c.body))
      .toEqual([{ choice: 1, label: "Yes", asked: screen.asked, panel: screen.panel }]);
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a member whose open session has been quiet a while is Silent, as Sessions says, and nothing offers to start it", async () => {
  const on = stub({
    ...s.answers,
    "/api/sessions": { reading: true, sessions: [session("s-lead", "chart-lead"), session("s-build", "chart-builder", { availability: "stale", status: "busy", status_updated_at: NOW - 50 * MIN })] },
    "/api/teams": { teams: [{ ...TEAM, slots: TEAM.slots.slice(0, 2) }] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${on.url}/teams.html`);
    await member(page, "builder").click({ timeout: 10_000 });
    await expect(glass(page).getByRole("button", { name: "Stop", exact: true })).toBeVisible();
    await expect(glass(page).getByRole("button", { name: "Start", exact: true })).toHaveCount(0);
    // the word it last registered is as old as its silence, so it is no longer working
    await expect(glass(page)).not.toContainText("Working");
    const said = glass(page).locator(".figs > div").first();
    await expect(said).toContainText("Silent");
    await expect(said).toContainText(/Status · 5\d min/i);
    await page.goto(`${on.url}/sessions.html`);
    await expect(page.locator(".srow", { hasText: "chart-builder" })).toContainText(/Silent · 5\d min/, { timeout: 10_000 });
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("End team says how many sessions it stops, and on its one press ends them and archives the team", async () => {
  const page = await at();
  try {
    await page.locator('.tc[data-team="t1"]').click();
    await expect(glass(page)).toContainText("Stops 3 sessions");
    await glass(page).getByRole("button", { name: "End team" }).click();
    await expect.poll(() => sent("POST", "/api/teams/t1/end")).toEqual([{ confirm: true }]);
    await expect.poll(() => sent("POST", "/api/teams/t1/archive").length).toBe(1);
  } finally {
    await page.close();
  }
}, 30_000);

test("the sessions on no team are counted and become a team; an ended team is restored from its list", async () => {
  const page = await at();
  try {
    await expect(page.locator('[data-open="loose"]')).toContainText("1");
    await page.locator('[data-open="loose"]').click();
    await glass(page).locator(".pick", { hasText: "tide-reader" }).click();
    await glass(page).locator("input").fill("tide-crew");
    await glass(page).getByRole("button", { name: "Make a team of 1" }).click();
    await expect.poll(() => sent("PUT", "/api/teams").map((b) => (b as { name: string }).name)).toEqual(["tide-crew"]);
    await expect.poll(() => sent("PUT", "/api/teams/t2/sessions")).toEqual([{ bindings: { lead: "s-loose" } }]);
    await page.locator('[data-open="ended"]').click();
    await expect(glass(page)).toContainText("old-dock");
    await glass(page).getByRole("button", { name: "Restore" }).click();
    await expect.poll(() => sent("POST", "/api/teams/t9/restore").length).toBe(1);
  } finally {
    await page.close();
  }
}, 30_000);

test("team cards carry deterministic project accents and Suggested teams proposes teams from worktrees, co-active repos, and usage without duplicating existing teams", async () => {
  const sugNow = Date.now();
  const makeSess = (id: string, name: string, repoRoot: string, projName: string, over: Record<string, unknown> = {}) => ({
    session_id: id, name, head: "claude", route: "head", availability: "live", status: "idle", cwd: repoRoot,
    repo: { root: repoRoot }, project: { id: repoRoot, name: projName, label: projName },
    status_updated_at: sugNow - 2 * MIN, updated_at: new Date(sugNow - 2 * MIN).toISOString(), ...over,
  });
  let teamsList: Record<string, unknown>[] = [TEAM];
  const sugStub = stub({
    "/api/heads": { heads: [{ key: "claude", label: "claude-splice", gate: {} }, { key: "codex", label: "codex", gate: {} }] },
    ...servedFamilies([{key: "claude", family: "anthropic", provider: "claude", models: [["made-up-opus", "Made Opus"]]}, {key: "codex", family: "openai", provider: "codex", models: [["made-up-gpt", "Made GPT"]]}]),
    "/api/models": { heads: [{ head: "claude", models: [{ id: "made-up-opus", label: "Made Opus" }] }, { head: "codex", models: [{ id: "made-up-gpt", label: "Made GPT" }] }] },
    "/api/projects": {
      projects: [
        { id: "/work/harbor", name: "harbor", label: "harbor", root: "/work/harbor" },
        { id: "/work/reef", name: "reef", label: "reef", root: "/work/reef" },
        { id: "/work/orbit", name: "orbit", label: "orbit", root: "/work/orbit" },
      ],
    },
    "/api/sessions": {
      reading: true,
      sessions: [
        ...SESSIONS,
        // Multi-worktree active project without a team -> should be suggested
        makeSess("r-1", "reef-lead", "/work/reef", "reef", { status: "working", repo: { root: "/work/reef", worktree: "/work/reef/feat-a" } }),
        makeSess("r-2", "reef-ui", "/work/reef", "reef", { status: "idle", head: "codex", repo: { root: "/work/reef", worktree: "/work/reef/feat-b" } }),
        makeSess("r-past", "reef-old", "/work/reef", "reef", { availability: "gone", status_updated_at: sugNow - 2 * 86_400_000 }),
        // Two co-active sibling repos working concurrently -> should be suggested
        makeSess("a-1", "api-worker", "/work/api", "api", { status: "working" }),
        makeSess("w-1", "web-worker", "/work/web", "web", { status: "working" }),
        // High-usage project with 3 recent sessions this week and no team -> should be suggested
        makeSess("o-1", "orbit-1", "/work/orbit", "orbit", { availability: "gone", status_updated_at: sugNow - 86_400_000 }),
        makeSess("o-2", "orbit-2", "/work/orbit", "orbit", { availability: "gone", status_updated_at: sugNow - 2 * 86_400_000 }),
        makeSess("o-3", "orbit-3", "/work/orbit", "orbit", { availability: "gone", status_updated_at: sugNow - 3 * 86_400_000 }),
      ],
    },
    "/api/teams": () => ({ teams: teamsList }),
    "/api/accounts": { accounts: [] },
    "/api/teams/t1/economics": { slots: [] },
    "/api/teams/t1/chat": { state: "on", messages: [] },
    "/api/teams/t1/slots/reviewer/screen": TRUST,
    "PUT /api/teams": (_u: URL, body: unknown) => {
      const b = body as { name: string; repo: string; slots: { id: string; role: string; head: string; lead: boolean }[] };
      const created = { id: "t-new", name: b.name, goal: "", repo: b.repo, archived: false, slots: b.slots };
      teamsList = [...teamsList, created];
      return created;
    },
    "PUT /api/teams/t-new/sessions": { id: "t-new" },
    "/api/teams/t-new/economics": { slots: [] },
    "/api/teams/t-new/chat": { state: "on", messages: [] },
  });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const page = await context.newPage();
  try {
    await page.goto(`${sugStub.url}/teams.html`);
    const harborCard = page.locator('.band[data-team="t1"] .tc');
    await expect(harborCard).toHaveClass(/has-proj/, { timeout: 10_000 });
    await expect(harborCard.locator(".tc-repo .proj-dot")).toBeVisible();
    const harborAccent = await harborCard.evaluate((el) => (el as HTMLElement).style.getPropertyValue("--proj-accent"));
    bunExpect(harborAccent).toMatch(/^var\(--proj-[0-7]\)$/);

    // Suggested teams section renders meaningful suggestions and never duplicates existing harbor team
    const suggested = page.locator("#suggested");
    await expect(suggested).toBeVisible();
    await expect(suggested.locator(".sg-card")).toHaveCount(3);
    await expect(suggested.locator('.sg-card[data-suggest="repo:/work/harbor"]')).toHaveCount(0);

    const reefCard = suggested.locator('.sg-card[data-suggest="repo:/work/reef"]');
    await expect(reefCard).toHaveClass(/has-proj/);
    await expect(reefCard.locator(".sg-title")).toHaveText("reef");
    await expect(reefCard.locator(".sg-why")).toContainText("2 active worktrees");
    await expect(reefCard.locator(".sg-why")).toContainText("1 working now");
    await expect(reefCard.locator(".sg-why")).toContainText("3 sessions this week");
    await expect(reefCard.locator(".sg-members")).toContainText("reef-lead");
    await expect(reefCard.locator(".sg-members")).toContainText("reef-ui");

    const coCard = suggested.locator('.sg-card[data-suggest="co:/work/api+/work/web"]');
    await expect(coCard).toBeVisible();
    await expect(coCard.locator(".sg-why")).toContainText("Co-active repos");

    const orbitCard = suggested.locator('.sg-card[data-suggest="proj:/work/orbit"]');
    await expect(orbitCard).toBeVisible();
    await expect(orbitCard.locator(".sg-why")).toContainText("3 sessions this week");

    // Dismissing a suggestion hides it and persists across reload, with a button to restore dismissed
    await orbitCard.getByRole("button", { name: "Dismiss" }).click();
    await expect(orbitCard).toHaveCount(0);
    await page.reload();
    await expect(page.locator('#suggested .sg-card[data-suggest="proj:/work/orbit"]')).toHaveCount(0, { timeout: 10_000 });
    await expect(page.locator("#suggested")).toContainText("Show 1 dismissed");
    await page.locator("#suggested").getByRole("button", { name: "Show 1 dismissed" }).click();
    await expect(page.locator('#suggested .sg-card[data-suggest="proj:/work/orbit"]')).toHaveCount(1);

    // One-click Create team calls PUT /api/teams and binds the suggested live sessions
    await page.locator('#suggested .sg-card[data-suggest="repo:/work/reef"]').getByRole("button", { name: "Create team" }).click();
    await expect.poll(() => sugStub.calls.find((c) => c.method === "PUT" && c.path === "/api/teams")?.body, { timeout: 10_000 })
      .toMatchObject({ name: "reef", repo: "/work/reef" });
    await expect.poll(() => sugStub.calls.find((c) => c.method === "PUT" && c.path === "/api/teams/t-new/sessions")?.body, { timeout: 10_000 })
      .toEqual({ bindings: { lead: "r-1", "member-1": "r-2" } });
    // Once created, reef is now a live team band and no longer suggested
    await expect(page.locator('.band[data-team="t-new"]')).toBeVisible({ timeout: 10_000 });
    await expect(page.locator('#suggested .sg-card[data-suggest="repo:/work/reef"]')).toHaveCount(0);
  } finally {
    await context.close();
    sugStub.stop();
  }
}, 40_000);

test("long session/worktree names and subtitles stay clipped inside Suggested teams cards and loose-session chips with zero horizontal overflow or card overlap", async () => {
  const sugNow = Date.now();
  const mk = (id: string, name: string, repoRoot: string, projName: string, over: Record<string, unknown> = {}) => ({
    session_id: id, name, head: "claude", route: "head", availability: "live", status: "working", cwd: repoRoot,
    repo: { root: repoRoot }, project: { id: repoRoot, name: projName, label: projName },
    status_updated_at: sugNow - MIN, updated_at: new Date(sugNow - MIN).toISOString(), ...over,
  });
  const longStub = stub({
    "/api/heads": { heads: [{ key: "claude", label: "claude-splice", gate: {} }] },
    ...servedFamilies([{ key: "claude", family: "anthropic", provider: "claude", models: [["made-up-opus", "Made Opus"]] }]),
    "/api/models": { heads: [{ head: "claude", models: [{ id: "made-up-opus", label: "Made Opus" }] }] },
    "/api/projects": {
      projects: [
        { id: "/work/alpha-very-long-workspace-root", name: "alpha-very-long-workspace-root", label: "alpha-very-long-workspace-root", root: "/work/alpha-very-long-workspace-root" },
        { id: "/work/beta-quant-research-suite", name: "beta-quant-research-suite", label: "beta-quant-research-suite", root: "/work/beta-quant-research-suite" },
        { id: "/work/gamma-platform-orchestrator", name: "gamma-platform-orchestrator", label: "gamma-platform-orchestrator", root: "/work/gamma-platform-orchestrator" },
      ],
    },
    "/api/sessions": {
      reading: true,
      sessions: [
        mk("l-1", "desk-close-all-coordinator-extremely-long-session-name", "/work/alpha-very-long-workspace-root", "alpha-very-long-workspace-root", { repo: { root: "/work/alpha-very-long-workspace-root", worktree: "/work/alpha-very-long-workspace-root/repo-campaign-desk-close-all-worktree" } }),
        mk("l-2", "Inkwell 2: 3-bit Quant, GPTQ, Rotation & R1+R2 Distillation Pipeline Worker", "/work/alpha-very-long-workspace-root", "alpha-very-long-workspace-root", { repo: { root: "/work/alpha-very-long-workspace-root", worktree: "/work/alpha-very-long-workspace-root/feat-long-unbreakable-branch-name-without-spaces" } }),
        mk("l-3", "unbreakable_identifier_with_zero_spaces_for_horizontal_overflow_regression_check_0001", "/work/beta-quant-research-suite", "beta-quant-research-suite", { repo: { root: "/work/beta-quant-research-suite", worktree: "/work/beta-quant-research-suite/wt-quant-distillation-v2-extra-long" } }),
        mk("l-4", "secondary-worker-with-very-long-title-and-worktree-slug", "/work/beta-quant-research-suite", "beta-quant-research-suite", { repo: { root: "/work/beta-quant-research-suite", worktree: "/work/beta-quant-research-suite/wt-quant-eval-benchmark-runner" } }),
        mk("l-5", "gamma-orchestrator-release-validation-session-one", "/work/gamma-platform-orchestrator", "gamma-platform-orchestrator", { repo: { root: "/work/gamma-platform-orchestrator", worktree: "/work/gamma-platform-orchestrator/wt-release-gate-hardening-check" } }),
        mk("l-6", "gamma-orchestrator-release-validation-session-two", "/work/gamma-platform-orchestrator", "gamma-platform-orchestrator", { repo: { root: "/work/gamma-platform-orchestrator", worktree: "/work/gamma-platform-orchestrator/wt-release-docs-verification-pass" } }),
      ],
    },
    "/api/teams": { teams: [] },
    "/api/accounts": { accounts: [] },
  });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } });
  const page = await context.newPage();
  try {
    await page.goto(`${longStub.url}/teams.html`);
    await expect(page.locator("#suggested .sg-card")).toHaveCount(3, { timeout: 10_000 });
    const checkLayout = async () => page.evaluate(() => {
      const pageOverflow = document.documentElement.scrollWidth - window.innerWidth;
      const cards = [...document.querySelectorAll("#suggested .sg-card")];
      const cardOverflows = cards.map((card) => {
        const rect = card.getBoundingClientRect();
        const children = [...card.querySelectorAll(".sg-proj, .sg-title, .sg-why, .sg-members, .sg-chip, .sg-chip-nm, .sg-acts")];
        const maxChildRight = Math.max(...children.map((el) => el.getBoundingClientRect().right));
        return {
          scrollOverflow: card.scrollWidth - card.clientWidth,
          childOverflow: Math.round((maxChildRight - rect.right) * 10) / 10,
          left: Math.round(rect.left),
          right: Math.round(rect.right),
          top: Math.round(rect.top),
        };
      });
      // Check no two cards on the same row overlap horizontally
      let overlaps = 0;
      for (let i = 0; i < cardOverflows.length; i++) {
        for (let j = i + 1; j < cardOverflows.length; j++) {
          const a = cardOverflows[i]!, b = cardOverflows[j]!;
          if (Math.abs(a.top - b.top) < 10 && a.right > b.left + 1 && b.right > a.left + 1) overlaps++;
        }
      }
      // Check loose-session chips inside .tm-more also stay clipped inside their card
      const looseCard = document.querySelector('[data-open="loose"]');
      const looseRect = looseCard?.getBoundingClientRect();
      const looseChipOverflow = looseCard && looseRect
        ? Math.max(0, ...[...looseCard.querySelectorAll(".chips > span")].map((el) => el.getBoundingClientRect().right - looseRect.right))
        : 0;
      return { pageOverflow, cardOverflows, overlaps, looseChipOverflow: Math.round(looseChipOverflow * 10) / 10 };
    });

    for (const width of [1440, 1920]) {
      await page.setViewportSize({ width, height: 1080 });
      const res = await checkLayout();
      bunExpect(res.pageOverflow).toBeLessThanOrEqual(1);
      bunExpect(res.overlaps).toBe(0);
      bunExpect(res.looseChipOverflow).toBeLessThanOrEqual(1);
      for (const c of res.cardOverflows) {
        bunExpect(c.scrollOverflow).toBeLessThanOrEqual(1);
        bunExpect(c.childOverflow).toBeLessThanOrEqual(1);
      }
    }
  } finally {
    await context.close();
    longStub.stop();
  }
}, 40_000);
