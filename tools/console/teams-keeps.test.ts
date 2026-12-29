// The Teams page sends what a person wrote once and keeps the rest: saved instructions survive the next edit of the
// same member, words typed while a message is on its way stay, a goal can be cleared, and the last suggestion dismissed
// can be brought back. Through the real page against a stub daemon with made-up rows, which keeps the team it is sent.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, stub, type Answer, type Stub } from "./deck-stub.ts";

type Slot = { id: string; role: string; head: string; lead: boolean; session?: string | null; instructions?: string | null };
const session = (id: string, name: string, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "door", route: "door", model: "claude-two--swift", availability: "live", status: "idle", cwd: "/work/harbor",
  repo: { root: "/work/harbor" }, project: { id: "/work/harbor", name: "harbor", label: "harbor" }, status_updated_at: Date.now() - 60_000, ...over,
});
/** a daemon keeping one team of two */
function daemon(answers: Record<string, Answer> = {}) {
  const slots: Slot[] = [{ id: "lead", role: "Lead", head: "door", lead: true, session: "s-lead" }, { id: "builder", role: "Builder", head: "door", lead: false, session: "s-build", instructions: "Plan first." }];
  const team = { id: "t1", name: "harbor-crew", goal: "Chart the harbor", repo: "/work/harbor", archived: false, slots };
  return stub({
    ...served(provider("two", "Second", "openai", [["swift", "Swift"]])),
    "/api/heads": { heads: [] },
    "/api/accounts": { accounts: [] },
    "/api/sessions": { reading: true, sessions: [session("s-lead", "chart-lead"), session("s-build", "chart-builder")] },
    "/api/teams": () => ({ teams: [team] }),
    "PUT /api/teams/t1": (_u: URL, body: unknown) => Object.assign(team, body),
    "PUT /api/teams/t1/slots/builder/instructions": (_u: URL, body: unknown) => {
      team.slots.find((sl) => sl.id === "builder")!.instructions = (body as { instructions: string | null }).instructions;
      return team;
    },
    ...answers,
  });
}
const puts = (at: Stub) => at.calls.filter((c) => c.method === "PUT" && c.path === "/api/teams/t1").map((c) => c.body as { goal: string; slots: Slot[] });

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

async function on(at: Stub, work: (page: Page) => Promise<void>) {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  try {
    await page.goto(`${at.url}/teams.html`);
    await work(page);
  } finally {
    await page.close();
    at.stop();
  }
}
const lr = (page: Page, name: string) => page.locator(".lens:not([hidden]) .lr").filter({ has: page.locator(".lr-nm", { hasText: name }) });

test("instructions just saved are the ones the member's next edit keeps", async () => {
  const at = daemon();
  await on(at, async (page) => {
    await page.locator('[data-member="builder"]').click({ timeout: 10_000 });
    await lr(page, "Instructions").locator("textarea").fill("Run the checks first.");
    await lr(page, "Instructions").getByRole("button", { name: "Save" }).click();
    // the glass is drawn again from the saved slot once the save is read back
    await expect.poll(() => at.calls.findLastIndex((c) => c.path === "/api/teams") > at.calls.findIndex((c) => c.path.endsWith("/instructions"))).toBe(true);
    await expect(lr(page, "Role").getByRole("radio", { name: "Reviewer" })).toBeEnabled();
    await lr(page, "Role").getByRole("radio", { name: "Reviewer" }).click();
    await expect.poll(() => puts(at).map((b) => b.slots[1]!.instructions)).toEqual(["Run the checks first."]);
  });
}, 30_000);

test("two Enters send one message, and what he typed while it went stays in the line", async () => {
  let answer = () => {};
  const going = new Promise<void>((done) => { answer = done; });
  const at = daemon({ "POST /api/sessions/s-build/say": async () => { await going; return { ok: true }; } });
  const said = () => at.calls.filter((c) => c.path === "/api/sessions/s-build/say").map((c) => c.body);
  await on(at, async (page) => {
    await page.locator('[data-member="builder"]').click({ timeout: 10_000 });
    const line = lr(page, "Message").locator("input");
    await line.fill("Take the tide table");
    await line.press("Enter");
    await line.press("Enter");
    await line.fill("Then the north pier");
    answer();
    await expect(lr(page, "Message")).toContainText("Sent");
    await expect(line).toHaveValue("Then the north pier");
    bunExpect(said()).toEqual([{ text: "Take the tide table" }]);
  });
}, 30_000);

test("a goal is saved once on Enter, and can be cleared", async () => {
  const at = daemon();
  await on(at, async (page) => {
    const open = page.locator('.tc[data-team="t1"]'), goal = () => lr(page, "Goal").locator("input");
    await open.click({ timeout: 10_000 });
    await goal().fill("Chart the pier");
    await goal().press("Enter");
    await expect(page.locator(".tc-goal")).toHaveText("Chart the pier");
    bunExpect(puts(at).map((b) => b.goal)).toEqual(["Chart the pier"]);
    await expect(goal()).toHaveValue("Chart the pier");
    await goal().fill("");
    await goal().press("Enter");
    await expect(page.locator(".tc-goal")).toHaveText("");
    bunExpect(puts(at).map((b) => b.goal)).toEqual(["Chart the pier", ""]);
  });
}, 30_000);

test("dismissing the only suggestion leaves the way to bring it back", async () => {
  const pair = [session("s-a", "one", { repo: { root: "/work/Reef" }, project: null }), session("s-b", "two", { repo: { root: "/work/Reef" }, project: null })];
  const at = daemon({ "/api/teams": { teams: [] }, "/api/sessions": { reading: true, sessions: pair } });
  await on(at, async (page) => {
    const cards = page.locator("#suggested .sg-card");
    await expect(cards).toHaveCount(1, { timeout: 10_000 });
    await cards.getByRole("button", { name: "Dismiss" }).click();
    await expect(cards).toHaveCount(0);
    await page.locator("#suggested").getByRole("button", { name: "Show 1 dismissed" }).click();
    await expect(cards).toHaveCount(1);
  });
}, 30_000);
