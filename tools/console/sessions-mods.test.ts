// The real Sessions page against a daemon with a review under a task under a session.
// Only the dedicated surface returns these rows; the team board still reads the legacy listing.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, served, stub } from "./deck-stub.ts";

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

const reviews = {
  name: "reviews", runtime: "ts", state: "running", enabled: true, surfaces: ["console"],
  served: ["sessions.list", "ui.render", "tool.call", "command.run"], tools: ["resolve"],
  pages: [{ name: "queue", title: "Review queue" }],
  commands: [{ name: "summary", description: "List open reviews for a project." }],
  views: [{ name: "report", uri: "ui://reviews/report", file: "report.html" }],
};
const review = {
  id: "reviews:r1", mod: "reviews", kind: "review", parent: "reviews:batch", status: "waiting",
  title: "Review the login fix", needs: { text: "Approve the change or say what to redo." },
  labels: { ticket: "ENG-412" },
  actions: [
    { label: "Approve", tool: "resolve", arguments: { review: "r1", verdict: "approved" }, confirm: true },
    { label: "Ask for changes", tool: "resolve", arguments: { review: "r1", verdict: "changes" },
      input: { name: "reason", label: "What should change?", multiline: true } },
  ],
};
const rows = [
  review,
  { id: "host", kind: "session", title: "Fix login", status: "working" },
  { id: review.parent, mod: "reviews", kind: "task", parent: "host", title: "Login checks",
    status: "working", progress: { done: 1, total: 3 } },
  { id: "reviews:old", mod: "reviews", kind: "task", title: "Old checks", status: "paused" },
];
const unavailable = (name: string) => ({
  ...reviews, name, pages: [{ name: "queue", title: "Unavailable page" }],
});

function fixture() {
  const state = { enabled: true, revision: 1, unavailable: false, revisionDown: false, resultLost: false, verdict: "", notice: "", served: reviews.served, rows: rows as unknown[] };
  const server = stub({
    ...served(),
    "/api/mods/ui/revision": () => (state.revisionDown ? Response.json({ error: "Mods are starting" }, { status: 503 }) : { revision: state.revision }),
    "/api/mods": () => ({ mods: [
      { ...reviews, enabled: state.enabled, served: state.served, lastError: state.notice },
      { ...unavailable("off"), state: "disabled", enabled: false },
      { ...unavailable("crashed"), state: "failed" },
      { ...unavailable("elsewhere"), surfaces: ["desktop"] },
      { ...unavailable("watcher"), served: ["session.start"] },
    ] }),
    "/api/sessions": (u: URL) => {
      if (u.searchParams.get("kind") !== "all" || u.searchParams.get("surface") !== "console")
        return { sessions: [{ session_id: "host", name: "login-lead", availability: "live", status: "working" }] };
      if (state.unavailable) return Response.json({ error: "Board offline" }, { status: 503 });
      // The daemon promotes an orphan to the root and records why in the installed catalog.
      state.notice = state.verdict ? "" : "Mod reviews: row reviews:old's parent lost was not found";
      return { rows: state.verdict ? [] : state.rows, revision: state.revision };
    },
    "POST /api/mods/reviews/action": (_u: URL, body: { tool: string; arguments: Record<string, string> }) => {
      if (state.resultLost) return Response.json(null);
      const args = body.arguments;
      if (body.tool !== "resolve" || args.review !== "r1" || !args.verdict || "session" in body || "caller" in body)
        return Response.json({ error: "Not a review action" }, { status: 400 });
      if (args.reason === "draft") return { isError: true, content: [{ type: "text", text: "Be more specific." }] };
      state.verdict = args.verdict;
      state.revision++;
      return { content: [
        { type: "text", text: "Review " + args.review + ": " + state.verdict + (args.reason ? " · " + args.reason : "") },
        { type: "resource_link", name: "report", uri: "ui://reviews/report" },
        { type: "resource_link", name: "foreign", uri: "ui://elsewhere/report" },
      ] };
    },
    "POST /api/mods/reviews/command": (_u: URL, body: { command: string; args: string }) =>
      ({ text: body.command + " for " + body.args + ": " + (state.verdict || "open") }),
    "POST /api/mods/reviews/render": (_u: URL, body: { surface: string; width: number; theme: string; slot: Record<string, string> }) => {
      const slot = body.slot, name = slot.page || slot.row || slot.uri;
      if (body.surface !== "console" || !body.width || "session" in body || name === "ui://elsewhere/report")
        return Response.json({ error: "Undeclared view" }, { status: 400 });
      // A view can run its own script, but cannot sign in as the host or submit a row action.
      const script = `<script>
        let access = "blocked";
        try { access = parent.localStorage.getItem("splice-console-access-key"); } catch (e) { access = e.name; }
        parent.postMessage({type:"action",mod:"reviews",tool:"resolve",arguments:{review:"r1",verdict:"approved"}}, "*");
        document.querySelector("output").textContent = origin + " · " + access;
      </script>`;
      return {
        title: "Reviews · " + name, height: slot.kind === "page" ? 200 : undefined,
        html: `<!doctype html><style>body{font:16px system-ui;color:${body.theme === "dark" ? "white" : "black"}}</style>
          <p>${slot.kind}: ${name} · ${body.theme} · ${body.width}</p><output></output>${script}`,
      };
    },
  });
  return { server, state };
}

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });
const sheet = (page: Page) => page.getByRole("dialog");
const frame = (page: Page) => sheet(page).frameLocator("iframe");
async function open(width = 1440, theme = "night") {
  const { server, state } = fixture();
  const page = await browser.newPage({ viewport: { width, height: width === 1440 ? 900 : 2050 } });
  page.on("close", () => server.stop());
  await page.addInitScript((name) => {
    if (window !== top) return;
    localStorage.setItem("splice-console-theme", name);
    localStorage.setItem("splice-console-access-key", "fixture");
  }, theme);
  await page.goto(server.url + "/sessions.html");
  await expect(button(page, "Review queue")).toBeVisible();
  return { page, state };
}

// GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
test("Sessions keeps its teams, nests Mod work and offers only running Console surfaces", async () => {
  const { page } = await open();
  try {
    await expect(page.locator("#board .srow")).toHaveText([/login-lead/]);
    const mods = page.getByRole("region", { name: "Mods" });
    const task = mods.getByRole("listitem").filter({ has: page.getByText("Fix login", { exact: true }) })
      .getByRole("listitem").filter({ has: page.getByText("Login checks", { exact: true }) });
    await expect(task).toContainText("1 of 3");
    const progress = task.getByRole("progressbar", { name: "Login checks" });
    await expect(progress).toHaveAttribute("aria-valuenow", "1");
    await expect(progress).toHaveAttribute("aria-valuemax", "3");
    const pending = task.getByRole("listitem");
    await expect(pending).toContainText("Review the login fix");
    await expect(pending).toContainText("ENG-412");
    await expect(pending).toContainText("Approve the change or say what to redo.");
    const old = mods.getByRole("listitem").filter({ has: page.getByText("Old checks", { exact: true }) });
    await expect(old).toContainText("Listed separately because its parent “lost” was not found.");
    await expect(mods).not.toContainText("Unavailable page");
    const disclosure = mods.getByRole("button", { name: /^Mods/ });
    await disclosure.click();
    await expect(pending).toBeHidden();
    await expect(button(page, "Review queue")).toBeHidden();
    await disclosure.press("Enter");
    await expect(pending).toBeVisible();
    await button(page, "View review").click();
    await expect(frame(page).locator("p")).toContainText("row: reviews:r1 · dark");
    await page.keyboard.press("Escape");
    await expect(button(page, "View review")).toBeFocused();
  } finally { await page.close(); }
}, 30_000);

test("a folded parent stays folded across revisions and says what waits inside it", async () => {
  const { page, state } = await open();
  try {
    const mods = page.getByRole("region", { name: "Mods" });
    const toggle = button(page, "1 item in Login checks");
    const task = mods.getByRole("listitem").filter({ has: page.getByText("Login checks", { exact: true }) }).last();
    await expect(toggle).toHaveAttribute("aria-expanded", "true");
    await expect(task.getByText("1 waiting", { exact: true })).toBeHidden();
    await toggle.click();
    await expect(toggle).toHaveAttribute("aria-expanded", "false");
    await expect(button(page, "Approve")).toBeHidden();
    await expect(task.getByText("1 waiting", { exact: true })).toBeVisible();
    state.rows = rows.map((r) => (r.id === review.parent ? { ...r, progress: { done: 2, total: 3 } } : r));
    state.revision++;
    await button(page, "Refresh Mods").click();
    await expect(task).toContainText("2 of 3");
    await expect(toggle).toHaveAttribute("aria-expanded", "false");
    await expect(button(page, "Approve")).toBeHidden();
    await expect(page.getByRole("heading", { level: 1 })).toHaveText("1 Mod item needs you");
    await toggle.press("Enter");
    await expect(button(page, "Approve")).toBeVisible();
    await button(page, "1 item in Fix login").click();
    await expect(toggle).toBeHidden();
    await expect(mods.getByText("1 waiting", { exact: true }).locator("visible=true")).toHaveCount(2);
  } finally { await page.close(); }
}, 30_000);

test("a card keeps its own height beside a taller one, and finished work does not look like work still going", async () => {
  const { page, state } = await open(3600);
  try {
    const card = (title: string) => page.locator("#modRows > li", { has: page.getByText(title, { exact: true }) });
    const branch = (await card("Fix login").boundingBox())!, alone = (await card("Old checks").boundingBox())!;
    bunExpect(alone.y).toBe(branch.y);
    bunExpect(alone.height).toBeLessThan(branch.height);
    state.rows = [...rows,
      { id: "reviews:going", mod: "reviews", kind: "task", title: "Going checks", status: "working", progress: { done: 3, total: 3 } },
      { id: "reviews:over", mod: "reviews", kind: "task", title: "Finished checks", status: "done", progress: { done: 3, total: 3 } },
    ];
    state.revision++;
    await button(page, "Refresh Mods").click();
    await expect(card("Finished checks")).toBeVisible();
    const ground = (title: string, part: string) => card(title).locator(part).first().evaluate((el) => getComputedStyle(el).backgroundColor);
    const badges = await Promise.all(["Going checks", "Finished checks", "Old checks"].map((title) => ground(title, ".mod-state")));
    bunExpect(new Set(badges).size).toBe(3);
    bunExpect(await ground("Finished checks", ".meter i")).not.toBe(await ground("Going checks", ".meter i"));
  } finally { await page.close(); }
}, 30_000);

test("a canceled confirmation and a framed page cannot approve a review; a host confirmation can", async () => {
  const { page } = await open();
  try {
    await button(page, "Approve").click();
    const cancel = sheet(page).getByRole("button", { name: "Cancel" });
    await expect(cancel).toBeFocused();
    await cancel.click();
    await expect(button(page, "Approve")).toBeFocused();
    await button(page, "Review queue").click();
    await expect(frame(page).locator("output")).toHaveText("null · SecurityError");
    await expect(page.locator("iframe")).toHaveAttribute("sandbox", "allow-scripts");
    await button(page, "Close").click();
    await button(page, "/summary").click();
    await expect(sheet(page)).toContainText("List open reviews for a project.");
    await sheet(page).getByLabel("Arguments").fill("web client");
    await button(page, "Run command").click();
    await expect(sheet(page)).toContainText("summary for web client: open");
    await button(page, "Close").click();
    await button(page, "Approve").click();
    await expect(sheet(page)).toContainText("Review the login fix");
    await button(page, "Confirm Approve").click();
    await expect(sheet(page)).toContainText("Review r1: approved");
    await expect(frame(page).locator("p")).toContainText("view: ui://reviews/report");
    await expect(sheet(page)).not.toContainText("Undeclared view");
    await button(page, "Close").click();
    await expect(button(page, "Approve")).toBeHidden();
    await expect(page.getByRole("heading", { level: 1 })).toHaveText("Nothing needs you");
    await expect(page.locator("#board .srow")).toContainText("login-lead");
  } finally { await page.close(); }
}, 30_000);

test("an action keeps a rejected draft and sends the edited multiline field beside its declared arguments", async () => {
  const { page } = await open();
  try {
    await button(page, "Ask for changes").click();
    const reason = sheet(page).getByLabel("What should change?");
    await reason.fill("draft");
    const send = sheet(page).getByRole("button", { name: "Ask for changes" });
    await send.click();
    await expect(sheet(page)).toContainText("Be more specific.");
    await expect(reason).toHaveValue("draft");
    await reason.fill("Handle logout\n<em>too</em>");
    await send.click();
    await expect(sheet(page)).toContainText("Review r1: changes · Handle logout <em>too</em>");
    await expect(frame(page).locator("output")).toHaveText("null · SecurityError");
  } finally { await page.close(); }
}, 30_000);

test("a Mod without a render hook can still return a declared static view", async () => {
  const { page, state } = await open();
  try {
    state.served = ["sessions.list", "tool.call"];
    state.revision++;
    await button(page, "Refresh Mods").click();
    await expect(button(page, "Review queue")).toBeHidden();
    await expect(button(page, "View review")).toBeHidden();
    await expect(button(page, "/summary")).toBeHidden();
    await button(page, "Approve").click();
    await button(page, "Confirm Approve").click();
    await expect(frame(page).locator("p")).toContainText("view: ui://reviews/report");
  } finally { await page.close(); }
}, 30_000);

test("a failed listing does not consume the revision that restores the board", async () => {
  const { page, state } = await open();
  try {
    state.unavailable = true;
    state.revision++;
    await button(page, "Refresh Mods").click();
    await expect(page.locator("#modNotice")).toContainText("Board offline");
    state.unavailable = false;
    await expect(page.locator("#modNotice")).not.toContainText("Board offline", { timeout: 15_000 });
    await expect(button(page, "Approve")).toBeVisible();
  } finally { await page.close(); }
}, 30_000);

test("a revision that cannot be read says why, and the board returns once it can", async () => {
  const { page, state } = await open();
  try {
    state.revisionDown = true;
    await expect(page.locator("#modNotice")).toContainText("Could not load Mods: Mods are starting", { timeout: 15_000 });
    state.revisionDown = false;
    await expect(page.locator("#modNotice")).not.toContainText("Could not load Mods", { timeout: 15_000 });
    await expect(button(page, "Approve")).toBeVisible();
  } finally { await page.close(); }
}, 40_000);

test("an action whose result did not come back is not called completed", async () => {
  const { page, state } = await open();
  try {
    state.resultLost = true;
    await button(page, "Approve").click();
    await button(page, "Confirm Approve").click();
    await expect(sheet(page)).toContainText("splice sent no result, so this may have run already. Run it again?");
    await expect(sheet(page)).not.toContainText("Completed");
    state.resultLost = false;
    await button(page, "Run again").click();
    await expect(sheet(page)).toContainText("Review r1: approved");
  } finally { await page.close(); }
}, 30_000);

test("disabling a Mod while its page is open withdraws the frame and its actions on invalidation", async () => {
  const { page, state } = await open();
  try {
    await button(page, "Review queue").click();
    await expect(frame(page).locator("p")).toContainText("page: queue");
    state.enabled = false;
    state.revision++;
    await expect(sheet(page)).toBeHidden({ timeout: 15_000 });
    await expect(button(page, "Review queue")).toBeHidden();
    await expect(button(page, "Approve")).toBeHidden();
    await expect(page.locator("#board .srow")).toContainText("login-lead");
  } finally { await page.close(); }
}, 30_000);

for (const theme of ["day", "night"]) for (const width of [1440, 3600, 3840]) {
  test(`Mod work and framed pages fit the ${theme} deck at ${width}px`, async () => {
    const { page } = await open(width, theme);
    try {
      const out = process.env.SPLICE_MOD_CAPTURES;
      await expect(page.getByRole("heading", { level: 1 })).toHaveText("1 Mod item needs you");
      await page.evaluate(() => document.fonts.ready.then(() => true));
      const composer = await page.getByRole("region", { name: "Composer", exact: true }).boundingBox();
      for (const name of ["Approve", "Ask for changes", "View review"]) {
        const control = button(page, name);
        await expect(control).toBeInViewport({ ratio: 1 });
        const bounds = await control.boundingBox();
        expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(composer!.y);
      }
      for (const header of [page.locator("#board .team-top").first(), page.locator("#board .team.new").first()]) {
        await expect(header).toBeInViewport({ ratio: 1 });
        const headerBounds = await header.boundingBox();
        expect(headerBounds!.y + headerBounds!.height).toBeLessThanOrEqual(composer!.y);
      }
      if (width > 1440) {
        const firstRow = page.locator("#board .srow").first();
        await expect(firstRow).toBeInViewport({ ratio: 1 });
        const rowBounds = await firstRow.boundingBox();
        expect(rowBounds!.y + rowBounds!.height).toBeLessThanOrEqual(composer!.y);
      }
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
      if (out) await page.screenshot({ path: `${out}/work-${theme}-${width}.png`, animations: "disabled" });
      await button(page, "Review queue").click();
      const box = page.locator("iframe");
      await expect(box).toBeVisible();
      const pixels = await box.evaluate((el) => el.clientWidth);
      await expect(frame(page).locator("p")).toHaveText(`page: queue · ${theme === "day" ? "light" : "dark"} · ${pixels}`);
      await expect(frame(page).locator("html")).toHaveCSS("color-scheme", theme === "day" ? "light" : "dark");
      await expect(box).toBeInViewport();
      expect(await box.evaluate((el) => el.clientHeight)).toBe(200);
      if (out) await page.screenshot({ path: `${out}/view-${theme}-${width}.png`, animations: "disabled" });
      await button(page, "Close").click();
      await button(page, "Ask for changes").click();
      await expect(sheet(page).getByLabel("What should change?")).toBeFocused();
      await expect(sheet(page).getByRole("button", { name: "Ask for changes" })).toBeInViewport();
      if (out) await page.screenshot({ path: `${out}/action-${theme}-${width}.png`, animations: "disabled" });
    } finally { await page.close(); }
  }, 30_000);
}
