// The Sessions page holds on to what it was told: a session resumed from history is steered again, the address a person
// goes to outlasts a slower one, ending one session leaves another open, a team made of a group is finished rather
// than made twice, and the SendMessage line names the session as its own client registered it. Through the real page
// against a stub daemon with made-up rows.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, stub, type Answer, type Stub } from "./deck-stub.ts";

const MIN = 60_000;
const row = (id: string, name: string | null, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "door", route: "door", model: "claude-two--swift", availability: "live", status: "working", cwd: "/work",
  last: { role: "assistant", tool: null, text: "Finished a step.", ts: Date.now() - MIN },
  updated_at: new Date(Date.now() - 2 * MIN).toISOString(), status_updated_at: Date.now() - 2 * MIN, project: null, ...over,
});
const daemon = (sessions: () => object[], answers: Record<string, Answer> = {}) => stub({
  ...served(provider("two", "Second", "openai", [["swift", "Swift"]])),
  "/api/heads": { heads: [] },
  "/api/sessions": () => ({ reading: true, sessions: sessions() }),
  "/api/teams": { teams: [] },
  "/api/sessions/history": { sessions: [] },
  ...answers,
});

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

async function on(at: Stub, hash: string, work: (page: Page) => Promise<void>) {
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${at.url}/sessions.html${hash}`);
    await work(page);
  } finally {
    await page.close();
    at.stop();
  }
}
const titled = (page: Page, name: string) => expect(page.locator("#title")).toHaveText(name, { timeout: 10_000 });

test("a session resumed while its ended conversation is open can be steered again, and is on the board", async () => {
  let ended = true;
  const at = daemon(() => [row("s-past", "old-writer", { availability: ended ? "gone" : "live" })]);
  await on(at, "#s-past", async (page) => {
    await titled(page, "old-writer");
    await expect(page.locator("#steer")).toBeHidden();
    ended = false;
    await expect(page.locator("#steer")).toBeVisible({ timeout: 10_000 });
    await expect(page.locator("#railR .rl-row", { hasText: "End this session" })).toBeVisible();
    await page.locator("#back").click();
    await expect(page.locator('#board [data-sid="s-past"]')).toHaveCount(1);
  });
}, 30_000);

test("a slow look for one address does not take the page from the one he went to since", async () => {
  let answer = () => {};
  const asked = new Promise<void>((done) => { answer = done; });
  const at = daemon(() => [row("s-b", "map-drawer")], {
    "/api/sessions/history": async () => { await asked; return { sessions: [row("s-a", "old-writer", { availability: "gone" })] }; },
  });
  await on(at, "#s-a", async (page) => {
    await expect.poll(() => at.calls.some((c) => c.path === "/api/sessions/history")).toBe(true);
    await page.evaluate(() => { location.hash = "#s-b"; });
    await titled(page, "map-drawer");
    const landed = page.waitForResponse((r) => r.url().includes("/api/sessions/history"));
    answer();
    await landed;
    await page.waitForTimeout(300);
    await titled(page, "map-drawer");
    bunExpect(new URL(page.url()).hash).toBe("#s-b");
  });
}, 30_000);

test("an End that answers late leaves the session he opened meanwhile open", async () => {
  let answer = () => {};
  const ending = new Promise<void>((done) => { answer = done; });
  const at = daemon(() => [row("s-a", "chart-writer"), row("s-b", "map-drawer")], {
    "POST /api/sessions/s-a/end": async () => { await ending; return { ok: true }; },
  });
  await on(at, "#s-a", async (page) => {
    await titled(page, "chart-writer");
    await page.locator("#railR .rl-row", { hasText: "End this session" }).click();
    await page.evaluate(() => { location.hash = "#s-b"; });
    await titled(page, "map-drawer");
    answer();
    await expect(page.locator(".comp-context")).toContainText("Ended");
    await titled(page, "map-drawer");
  });
}, 30_000);

test("a group made a team whose sessions were not seated is finished on the next try, not made twice", async () => {
  const pair = { repo: { root: "/work/pier", worktree: "/work/pier/north" } };
  const teams: { id: string; slots: { id: string; session?: string }[] }[] = [], keys: (string | null)[] = [];
  let held = true;
  const at = daemon(() => [row("s-a", "pier-one", pair), row("s-b", "pier-two", pair)], {
    "/api/teams": () => ({ teams }),
    "PUT /api/teams": (_u: URL, body: unknown, req: Request) => {
      keys.push(req.headers.get("idempotency-key"));
      const made = teams[0] ?? { ...(body as { slots: [] }), id: "t-new", archived: false };
      if (!teams.length) teams.push(made);
      return made;
    },
    "PUT /api/teams/t-new/sessions": (_u: URL, body: unknown) => {
      if (held) return Response.json({ error: "teams.json is held" }, { status: 500 });
      for (const sl of teams[0]!.slots) sl.session = (body as { bindings: Record<string, string> }).bindings[sl.id]!;
      return teams[0];
    },
  });
  await on(at, "", async (page) => {
    await page.locator("#board .team-name", { hasText: "north" }).dblclick({ timeout: 10_000 });
    await page.locator(".team-rename").fill("pier-crew");
    await page.keyboard.press("Enter");
    const glass = page.locator(".lens:not([hidden])");
    await expect(glass).toContainText("pier-crew is a team now, but its sessions are not on it: teams.json is held");
    held = false;
    await glass.locator(".pk-row", { hasText: "Try again" }).click();
    await expect(page.locator(".comp-context")).toContainText("Named pier-crew");
    bunExpect(keys).toHaveLength(2);
    bunExpect(keys[0]).toBeTruthy();
    bunExpect(keys[1]).toBe(keys[0]!);
    bunExpect(teams[0]!.slots.map((sl) => sl.session)).toEqual(["s-a", "s-b"]);
  });
}, 30_000);

test("the SendMessage line names the session as its client registered it, else its address, whatever this browser calls it", async () => {
  const at = daemon(() => [row("s-a", 'atlas "north"'), row("s-b", null, { title: "Fix the parser", address: "uds:/tmp/made-up.sock" })]);
  await on(at, "#s-a", async (page) => {
    await titled(page, 'atlas "north"');
    await page.locator("#rName").fill("my writer");
    await page.locator("#rName").press("Enter");
    await titled(page, "my writer");
    await expect(page.locator(".rl-send")).toHaveText('SendMessage(to="atlas \\"north\\"")');
    await page.evaluate(() => { location.hash = "#s-b"; });
    await titled(page, "Fix the parser");
    await expect(page.locator(".rl-send")).toHaveText('SendMessage(to="uds:/tmp/made-up.sock")');
  });
}, 30_000);
