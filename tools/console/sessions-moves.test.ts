// The Sessions page's moves reach whom the person meant, and lose nothing when they stop part way: a session moved to
// a team, made a team of, switched to another login or redirected, and a message to a name that several share or typed
// under an ended conversation. Each keeps what he typed and offers the ways on. Through the real page against a stub
// daemon with made-up rows, which keeps teams as TeamStore does: a session sits on one team at a time.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, stub, type Answer, type Stub } from "./deck-stub.ts";

const MIN = 60_000;
const row = (id: string, name: string, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "door", route: "door", model: "claude-two--swift", availability: "live", status: "working", cwd: `/work/${name}`,
  last: { role: "assistant", tool: null, text: `${name} finished a step.`, ts: Date.now() - MIN },
  updated_at: new Date(Date.now() - 2 * MIN).toISOString(), status_updated_at: Date.now() - 2 * MIN, project: null, ...over,
});
type Slot = { id: string; role: string; head: string; lead: boolean; session?: string | null };
type Team = { id: string; name: string; goal: string; repo: string; archived: boolean; slots: Slot[] };
const slot = (id: string, session: string | null, lead = false): Slot => ({ id, role: lead ? "Lead" : "Member", head: "door", lead, session });
const team = (id: string, name: string, ...slots: Slot[]): Team => ({ id, name, goal: "", repo: "/work", archived: false, slots });
const refuse = (error: string, status = 400) => Response.json({ error }, { status });

/** a daemon keeping [teams]; [refused] answers why a team's binding is refused, or nothing */
function daemon(sessions: () => object[], teams: Team[], answers: Record<string, Answer> = {}, refused: (id: string, bindings: Record<string, string | null>) => string | undefined = () => undefined) {
  const on = stub({
    ...served(provider("one", "First", "anthropic", [["steady", "Steady"]]), provider("two", "Second", "openai", [["swift", "Swift"]])),
    "/api/heads": { heads: [] },
    "/api/sessions": () => ({ reading: true, sessions: sessions() }),
    "/api/teams": () => ({ teams }),
    "/api/sessions/history": { sessions: [] },
    "PUT /api/teams": (_u: URL, body: unknown) => {
      const made = { ...(body as Team), id: "t-new", archived: false };
      teams.push(made);
      keep(made);
      return made;
    },
    ...answers,
  });
  function keep(t: Team) {
    on.answers[`PUT /api/teams/${t.id}`] = (_u: URL, body: unknown) => Object.assign(t, body);
    on.answers[`PUT /api/teams/${t.id}/sessions`] = (_u: URL, body: unknown) => {
      const { bindings } = body as { bindings: Record<string, string | null> }, no = refused(t.id, bindings);
      if (no) return refuse(no);
      for (const session of Object.values(bindings)) {
        const holder = teams.find((x) => x !== t && x.slots.some((sl) => session && sl.session === session));
        if (holder) return refuse(`session ${session} is already on the team ${holder.name}`);
      }
      for (const sl of t.slots) if (sl.id in bindings) sl.session = bindings[sl.id]!;
      return t;
    };
  }
  teams.forEach(keep);
  return on;
}
const bodies = (on: Stub, path: string) => on.calls.filter((c) => c.method !== "GET" && c.path === path).map((c) => c.body);
const seats = (t: Team) => t.slots.map((sl) => sl.session ?? null);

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
const glass = (page: Page) => page.locator(".lens:not([hidden])");
const choose = (page: Page, name: string) => glass(page).locator(".pk-row", { hasText: name }).click();
const menuItem = (page: Page, name: string) => page.locator(".menu:not([hidden])").getByRole("menuitem", { name });
const box = (page: Page) => page.locator("#compWrap textarea");
const strip = (page: Page) => page.locator(".comp-context");
async function opened(page: Page, name: string) {
  await expect(page.locator("#title")).toHaveText(name, { timeout: 10_000 });
}
/** moves the open session through the rail's own picker */
async function moveTo(page: Page, name: string) {
  await page.locator("#railR .rl-row", { hasText: "Move to team" }).click();
  await choose(page, name);
}
const read = (page: Page) => page.evaluate(() => dispatchEvent(new Event("splice:signed-in")));

test("a session leaves its team while the board also draws a group of its own", async () => {
  const crew = team("t1", "crew", slot("lead", "s-move", true));
  const pair = { repo: { root: "/work/pier", worktree: "/work/pier/north" } };
  const at = daemon(() => [row("s-move", "chart-writer"), row("s-a", "pier-one", pair), row("s-b", "pier-two", pair)], [crew]);
  await on(at, "#s-move", async (page) => {
    await opened(page, "chart-writer");
    await moveTo(page, "Not in a team");
    await expect(strip(page)).toContainText("Moved out of its team");
    bunExpect(seats(crew)).toEqual([null]);
  });
}, 30_000);

test("a team that went away while the picker was open costs the session nothing, and he picks another", async () => {
  const crew = team("t1", "crew", slot("lead", "s-move", true)), dock = team("t2", "dock", slot("lead", null, true)), pier = team("t3", "pier", slot("lead", null, true));
  const teams = [crew, dock, pier];
  const at = daemon(() => [row("s-move", "chart-writer")], teams);
  await on(at, "#s-move", async (page) => {
    await opened(page, "chart-writer");
    await page.locator("#railR .rl-row", { hasText: "Move to team" }).click();
    teams.splice(1, 1);
    await read(page);
    // the board behind the open session is drawn from the read that no longer has it
    await expect(page.locator("#board .team-name", { hasText: "dock" })).toHaveCount(0, { timeout: 10_000 });
    await choose(page, "dock");
    await expect(glass(page)).toContainText("That team is gone. chart-writer has not moved.");
    bunExpect(seats(crew)).toEqual(["s-move"]);
    await choose(page, "pier");
    await expect(strip(page)).toContainText("Moved to pier");
    bunExpect([seats(crew), seats(pier)]).toEqual([[null], ["s-move"]]);
  });
}, 30_000);

for (const back of [true, false]) {
  test(`a session that left one team and was refused by the next can ${back ? "be put back in its slot" : "try the move again"}`, async () => {
    const crew = team("t1", "crew", slot("spare", null), slot("lead", "s-move", true)), dock = team("t2", "dock", slot("lead", null, true));
    let full = true;
    const at = daemon(() => [row("s-move", "chart-writer")], [crew, dock], {}, (id) => (id === "t2" && full ? "teams.json is held" : undefined));
    await on(at, "#s-move", async (page) => {
      await opened(page, "chart-writer");
      await moveTo(page, "dock");
      await expect(glass(page)).toContainText("chart-writer left crew but is not on dock: teams.json is held");
      full = false;
      await choose(page, back ? "Put it back" : "Try again");
      await expect(strip(page)).toContainText(back ? "Back on crew" : "Moved to dock");
      bunExpect([seats(crew), seats(dock)]).toEqual(back ? [[null, "s-move"], [null]] : [[null, null], ["s-move"]]);
    });
  }, 30_000);
}

test("a new team whose session could not leave its old one says so, and the same new team takes it on a second try", async () => {
  const crew = team("t1", "crew", slot("lead", "s-move", true)), teams = [crew];
  let held = true;
  const at = daemon(() => [row("s-move", "chart-writer")], teams, {}, (id) => (id === "t1" && held ? "teams.json is held" : undefined));
  await on(at, "#s-move", async (page) => {
    await opened(page, "chart-writer");
    await moveTo(page, "New team");
    await expect(glass(page)).toContainText("The new team is made. chart-writer is not on New team: teams.json is held");
    await expect(strip(page)).not.toContainText("Team made");
    held = false;
    await choose(page, "Try again");
    await expect(strip(page)).toContainText("Moved to New team");
    bunExpect(teams.map(seats)).toEqual([[null], ["s-move"]]);
    bunExpect(bodies(at, "/api/teams")).toHaveLength(1);
  });
}, 30_000);

test("Switch account lists every login of the provider the session runs on, and sends the label that provider knows it by", async () => {
  const at = daemon(() => [row("s-open", "chart-writer", { account: "two-work", account_provider: "two" })], [], {
    "/api/accounts": { accounts: [
      // one credential on both providers: the row names the first, and each knows it by a label of its own
      { provider: "one", heads: [], label: "one-work", display_name: "Harbor login", gateway_labels: { one: "one-work", two: "two-work" }, account_labels: {} },
      { provider: "one", heads: [], label: "one-dock", display_name: "Dock", gateway_labels: { one: "one-dock", two: "two-dock" }, account_labels: {} },
      { provider: "two", heads: ["two"], label: "place", selector_key: "native:place", display_name: "Native", gateway_labels: {}, account_labels: {}, login_place: { id: "place" } },
      { provider: "one", heads: [], label: "elsewhere", display_name: "Elsewhere", gateway_labels: { one: "elsewhere" }, account_labels: {} },
    ] },
  });
  const sent = () => bodies(at, "/api/auth/two/switch");
  await on(at, "#s-open", async (page) => {
    await opened(page, "chart-writer");
    await expect(page.locator("#sub")).toContainText("Harbor login", { timeout: 10_000 });
    await page.locator("#stAcct").click();
    await expect(glass(page).locator(".pk-row .nm")).toHaveText(["Harbor login", "Dock", "Native"]);
    await expect(glass(page).locator(".pk-row", { has: page.locator(".ico") })).toContainText("Harbor login");
    await choose(page, "Dock");
    await expect.poll(sent).toEqual([{ label: "two-dock", session: "s-open" }]);
    await expect(glass(page)).toHaveCount(0);
    await page.locator("#stAcct").click();
    await choose(page, "Native");
    await expect.poll(sent).toEqual([{ label: "two-dock", session: "s-open" }, { label: "native:place", session: "s-open" }]);
  });
}, 30_000);

test("a name that a team and a session share goes to nobody until he picks, and then only there", async () => {
  const at = daemon(() => [row("s-a", "one"), row("s-b", "two"), row("s-ops", "ops")], [team("t1", "Ops", slot("lead", "s-a", true), slot("mate", "s-b"))]);
  const said = () => ["s-a", "s-b", "s-ops"].map((id) => bodies(at, `/api/sessions/${id}/say`).length);
  await on(at, "", async (page) => {
    await expect(page.locator("#board .srow")).toHaveCount(3, { timeout: 10_000 });
    await box(page).fill("@ops stop the build");
    await box(page).press("Enter");
    await expect(strip(page)).toContainText("Not sent: a team and a session are both named ops");
    await expect(box(page)).toHaveValue("@ops stop the build");
    bunExpect(said()).toEqual([0, 0, 0]);
    await menuItem(page, "s-ops").click();
    await expect.poll(said).toEqual([0, 0, 1]);
    bunExpect(bodies(at, "/api/sessions/s-ops/say")).toEqual([{ text: "@ops stop the build" }]);
    await expect(box(page)).toHaveValue("");
    // or everyone it could mean, each once
    await expect(page.locator("#compWrap .send")).toHaveAttribute("aria-label", "Send");
    await box(page).fill("@ops carry on");
    await box(page).press("Enter");
    await menuItem(page, "All of them").click();
    await expect.poll(said).toEqual([1, 1, 2]);
  });
}, 30_000);

test("words typed under an ended conversation stay in the box, and reach the manager only when he says so", async () => {
  const at = daemon(() => [row("s-live", "map-drawer"), row("s-past", "old-writer", { availability: "gone" })], [], {
    "/api/manager": { state: "live", session_id: "m-1", status: "idle" },
  });
  const manager = () => bodies(at, "/api/sessions/m-1/say");
  await on(at, "#s-past", async (page) => {
    await opened(page, "old-writer");
    await expect(strip(page)).toContainText("old-writer has ended");
    await box(page).fill("hello there");
    await box(page).press("Enter");
    await expect(strip(page)).toContainText("Not sent: old-writer has ended");
    await expect(box(page)).toHaveValue("hello there");
    bunExpect(manager()).toEqual([]);
    await menuItem(page, "Send to the manager").click();
    await expect.poll(manager).toEqual([{ text: "hello there" }]);
    // a session he names is written to from here as from anywhere
    await expect(page.locator("#compWrap .send")).toHaveAttribute("aria-label", "Send");
    await box(page).fill("@map-drawer carry on");
    await box(page).press("Enter");
    await expect.poll(() => bodies(at, "/api/sessions/s-live/say")).toEqual([{ text: "@map-drawer carry on" }]);
  });
}, 30_000);

test("a redirect stays with the session it was typed for, and its words are kept until that session took them", async () => {
  let refused = true;
  const at = daemon(() => [row("s-a", "chart-writer"), row("s-b", "map-drawer")], [team("t1", "crew", slot("lead", "s-a", true), slot("mate", "s-b"))], {
    "POST /api/sessions/s-a/say": () => (refused ? refuse("its prompt already holds words", 409) : { ok: true }),
  });
  const line = (page: Page) => page.locator("#redirIn");
  await on(at, "#s-a", async (page) => {
    await opened(page, "chart-writer");
    await page.locator("#stRedir").click();
    await line(page).fill("Draw the north pier instead");
    await page.locator("#peers .cv-peer", { hasText: "map-drawer" }).click();
    await opened(page, "map-drawer");
    await expect(line(page)).toBeHidden();
    await page.locator("#stRedir").click();
    await expect(line(page)).toHaveValue("");
    await page.locator("#peers .cv-peer", { hasText: "chart-writer" }).click();
    await opened(page, "chart-writer");
    await expect(line(page)).toBeVisible();
    await expect(line(page)).toHaveValue("Draw the north pier instead");
    await line(page).press("Enter");
    await expect(strip(page)).toContainText("Not redirected: its prompt already holds words");
    await expect(line(page)).toHaveValue("Draw the north pier instead");
    refused = false;
    await expect(page.locator("#redir button")).toBeEnabled();
    await line(page).press("Enter");
    await expect(line(page)).toBeHidden();
    const text = "Draw the north pier instead";
    bunExpect(bodies(at, "/api/sessions/s-a/say")).toEqual([{ text }, { text }]);
    bunExpect(bodies(at, "/api/sessions/s-b/stop")).toEqual([]);
  });
}, 30_000);
