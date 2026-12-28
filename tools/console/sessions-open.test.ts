// An open session on the Sessions board (Night Deck): its conversation drawn by the shared session reader (reply-view)
// from its transcript and its live feed, a compaction's summary as one quiet line that opens in place, each tool call as
// one closed line, a reply that is being written streaming in, earlier messages one press away, and a line above what
// is new since the person last looked, with the newest line resting above whatever floats over the foot of the screen
// (the composer, and on a phone the switch above it) while a reply grows; the question it waits on as a numbered
// answer pressed for it on splice, and the steering sent where the console sends it. A link to one session
// (sessions.html#<id>) opens it however slow the first read is; one splice cannot find, or whose conversation it cannot
// read, says so in the console's words with the daemon's own kept off the page. Through the real page against a stub
// daemon with made-up rows. (Rewritten from sessions-conversation, sessions-notecard, sessions-door-slow and
// transcript-gone's Sessions cases, which pinned the old page's pane. Nov 21, 2026: the conversation's own cases are
// rewritten for the reader, which replaced the page's own drawing of messages and folded tool runs.)
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser, type Page } from "@playwright/test";
import { launch, provider, served, servedFamilies, stub, type Answer, type Stub } from "./deck-stub.ts";

const MIN = 60_000;
const DAEMON_WORDS = "java.nio.file.AccessDeniedException: /made/up/projects/x.jsonl";
const row = (id: string, name: string, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "acme", route: "head", availability: "live", status: "idle", cwd: `/work/harbor/${name}`,
  last: { role: "assistant", tool: null, text: `${name} finished a step.`, ts: Date.now() - MIN },
  updated_at: new Date(Date.now() - 2 * MIN).toISOString(), status_updated_at: Date.now() - 2 * MIN,
  project: { id: "/work/harbor", name: "harbor", label: "harbor" }, ...over,
});
const SESSIONS = [
  row("s-talk", "chart-writer", { status: "working" }),
  row("s-ask", "chart-checker", {
    waiting_for: "input needed",
    last: { role: "assistant", tool: null, text: "Which tide table?", ts: Date.now() - MIN, asks: [{ question: "Which tide table?", options: ["The new one", "The old one"] }] },
  }),
  row("s-unread", "chart-reader", { status: "working" }),
  row("s-live", "map-drawer", { status: "working" }),
  row("s-long", "log-keeper"),
  row("s-grow", "report-writer", { status: "working" }),
];
// a feed that says hello, starts a reply and writes one whole line of it, then stays open as a live one does
const FEED = [
  ["hello", { session: "s-live", live: ["t1"] }],
  ["turn", { turn: "t1", message: "msg_live1", agent: null, model: "acme-1", head: "acme", compact: false, at: Date.now() }],
  ["text", { turn: "t1", index: 0, delta: "The north pier label moved.\n\n" }],
] as const;
const feed = () => new Response(new ReadableStream({
  start(c) { for (const [event, data] of FEED) c.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)); },
}), { headers: { "content-type": "text/event-stream", "cache-control": "no-store" } });
// a reply longer than any screen here, written a paragraph at a time; a test that scrolls up mid-stream can hold
// the second half behind holdGrow so slow runners never finish all 40 chunks before scrollTo(0, 0) runs
let holdGrow: Promise<void> | null = null;
const growing = () => new Response(new ReadableStream({
  async start(c) {
    const say = (event: string, data: unknown) => c.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`));
    say("hello", { session: "s-grow", live: ["t9"] });
    say("turn", { turn: "t9", message: "msg_grow", agent: null, model: "acme-1", head: "acme", compact: false, at: Date.now() });
    for (let i = 1; i <= 40; i++) {
      if (i === 21 && holdGrow) await holdGrow;
      await Bun.sleep(30);
      say("text", { turn: "t9", index: 0, delta: `Paragraph ${i} of the long report about the harbor chart.\n\n` });
    }
  },
}), { headers: { "content-type": "text/event-stream", "cache-control": "no-store" } });
// a conversation longer than its newest page: two messages from long ago, then two since the person last looked
const NEWEST = { messages: [
  { index: 2, role: "user", text: "An old question.", ts: Date.now() - 50 * MIN },
  { index: 3, role: "assistant", text: "An old answer.", ts: Date.now() - 49 * MIN, message: "msg_o" },
  { index: 4, role: "user", text: "The newest question.", ts: Date.now() - 2 * MIN },
  { index: 5, role: "assistant", text: "The newest answer.", ts: Date.now() - MIN, message: "msg_n" },
], earlier: "c1" };
const OLDER = { messages: [
  { index: 0, role: "user", text: "The first thing asked.", ts: Date.now() - 90 * MIN },
  { index: 1, role: "assistant", text: "The first answer.", ts: Date.now() - 89 * MIN, message: "msg_f" },
], earlier: null };
const LOG = {
  messages: [
    { index: 0, role: "system", text: "The summary: zebra tail detail of what came before.", compact: true, ts: Date.now() - 9 * MIN },
    { index: 1, role: "user", text: "Read the tide table and fix the parser.", ts: Date.now() - 8 * MIN },
    { index: 2, role: "assistant", tool: "Bash", tool_use_id: "toolu_1", text: JSON.stringify({ description: "Run the parser tests", command: "bun test parser" }), ts: Date.now() - 7 * MIN },
    { index: 3, role: "tool", tool: "Bash", tool_use_id: "toolu_1", text: "4 pass", ts: Date.now() - 7 * MIN },
    { index: 4, role: "assistant", tool: "Read", tool_use_id: "toolu_2", text: JSON.stringify({ file_path: "/work/harbor/tide.ts" }), ts: Date.now() - 7 * MIN },
    { index: 5, role: "tool", tool: "Read", tool_use_id: "toolu_2", text: "export function parseTide() {}", ts: Date.now() - 7 * MIN },
    { index: 6, role: "assistant", text: "The parser reads the new column now.", ts: Date.now() - 6 * MIN },
  ],
  earlier: null,
};
let slow = 0;

let s: Stub;
let browser: Browser;
beforeAll(async () => {
  s = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: {} }, { key: "globex", label: "claude-globex", gate: {} }] },
    ...servedFamilies([{key: "acme", family: "anthropic", provider: "acme", models: [["acme-1", "Acme 1"]]}, {key: "globex", family: "openai", provider: "globex", models: [["globex-2", "Globex 2"]]}]),
    "/api/models": { heads: [{ head: "acme", models: [{ id: "acme-1", label: "Acme 1" }] }, { head: "globex", models: [{ id: "globex-2", label: "Globex 2" }] }] },
    "/api/sessions": async () => { if (slow) await Bun.sleep(slow); return { reading: true, sessions: SESSIONS }; },
    "/api/teams": { teams: [] },
    "/api/sessions/s-talk/transcript": LOG,
    "/api/sessions/s-ask/transcript": { messages: [], earlier: null },
    "/api/sessions/s-live/transcript": (url: URL) => (url.searchParams.get("before") === "end"
      ? { messages: [{ index: 0, role: "user", text: "Fix the harbor map.", ts: Date.now() - 2 * MIN }], earlier: null } : { messages: [] }),
    "/api/sessions/s-live/live": () => feed(),
    "/api/sessions/s-grow/transcript": (url: URL) => (url.searchParams.get("before") === "end"
      ? { messages: [{ index: 0, role: "user", text: "Write the long report.", ts: Date.now() - MIN }], earlier: null } : { messages: [] }),
    "/api/sessions/s-grow/live": () => growing(),
    "/api/sessions/s-long/transcript": (url: URL) => (url.searchParams.get("before") === "end" ? NEWEST
      : url.searchParams.get("before") === "c1" ? OLDER : { messages: [] }),
    "/api/sessions/s-unread/transcript": () => Response.json({ error: DAEMON_WORDS }, { status: 500 }),
    "/api/sessions/history": { sessions: [] },
    "/api/sessions/nowhere0-0000/transcript": () => Response.json({ error: "gone" }, { status: 404 }),
  });
  browser = await launch();
}, 30_000);
afterAll(async () => {
  await browser?.close();
  s?.stop();
});

async function at(hash: string, width = 1440): Promise<Page> {
  const page = await browser.newPage({ viewport: { width, height: 900 } });
  await page.goto(`${s.url}/sessions.html${hash}`);
  return page;
}
const posts = (path: string) => s.calls.filter((c) => c.method === "POST" && c.path === path).map((c) => c.body);

test("the conversation has no top live band, opens compaction summaries in place, and groups tool calls into a horizontal chip strip with a swappable shared detail drawer", async () => {
  const page = await at("#s-talk");
  try {
    const thread = page.locator("#thread .rv");
    await expect(thread).toContainText("The parser reads the new column now.", { timeout: 10_000 });
    await expect(page.locator("#band")).toHaveCount(0);
    await expect(thread).not.toContainText("zebra tail detail", { useInnerText: true });
    await thread.locator("summary", { hasText: "Conversation compacted" }).click();
    await expect(thread).toContainText("zebra tail detail", { useInnerText: true });

    const strip = thread.locator(".rv-tool-strip");
    await expect(strip).toHaveCount(1);
    const chips = strip.locator("button.rv-chip");
    await expect(chips).toHaveCount(2);
    await expect(chips.nth(0)).toContainText("bun test parser");
    await expect(chips.nth(1)).toContainText("Read");
    await expect(chips.nth(1)).toContainText("tide.ts");
    await expect(thread).not.toContainText("4 pass", { useInnerText: true });
    await expect(thread).not.toContainText("parseTide", { useInnerText: true });

    // Clicking first chip opens the shared detail drawer
    await chips.nth(0).click();
    const drawer = strip.locator(".rv-tool-drawer");
    await expect(drawer).toBeVisible();
    await expect(chips.nth(0)).toHaveAttribute("aria-expanded", "true");
    await expect(drawer).toContainText("4 pass");

    // Clicking second chip swaps the drawer content in place
    await chips.nth(1).click();
    await expect(chips.nth(0)).toHaveAttribute("aria-expanded", "false");
    await expect(chips.nth(1)).toHaveAttribute("aria-expanded", "true");
    await expect(drawer).toContainText("parseTide");
    await expect(drawer).not.toContainText("4 pass");

    // Clicking active chip closes the drawer
    await chips.nth(1).click();
    await expect(drawer).toBeHidden();
    await expect(chips.nth(1)).toHaveAttribute("aria-expanded", "false");
  } finally {
    await page.close();
  }
}, 30_000);

test("a working open session displays an animated working line with spinner, verb, and elapsed seconds", async () => {
  const page = await at("#s-live");
  try {
    const work = page.locator("#cvWorking");
    await expect(work).toBeVisible({ timeout: 10_000 });
    await expect(page.locator("#cvWorkVerb")).toHaveText(/Working|Streaming|Thinking/);
    await expect(page.locator("#cvWorkSecs")).toHaveText(/^\d+(?:s|m \d{2}s)$/);
    const firstFrame = await page.locator("#cvWorkSpin").textContent();
    await expect.poll(() => page.locator("#cvWorkSpin").textContent(), { timeout: 3_000 }).not.toBe(firstFrame);
  } finally {
    await page.close();
  }
}, 30_000);

test("scrolling up during streaming reveals the New messages below pill and clicking it returns to the bottom", async () => {
  let release!: () => void;
  holdGrow = new Promise<void>((r) => { release = r; });
  const page = await at("#s-grow");
  try {
    await expect(page.locator("#thread .rv-turn")).toContainText("Paragraph 12 of the long report", { timeout: 10_000 });
    await page.evaluate(() => window.scrollTo(0, 0));
    release();
    const jump = page.locator("#cvJump");
    await expect(jump).toBeVisible({ timeout: 10_000 });
    await expect(jump).toContainText("New messages below");
    await jump.click();
    await expect(jump).toBeHidden({ timeout: 5_000 });
  } finally {
    release();
    holdGrow = null;
    await page.close();
  }
}, 30_000);

test("a reply that is being written streams into the open conversation", async () => {
  const page = await at("#s-live");
  try {
    const thread = page.locator("#thread .rv");
    await expect(thread).toContainText("Fix the harbor map.", { timeout: 10_000 });
    await expect(thread.locator(".rv-turn")).toContainText("The north pier label moved.", { timeout: 10_000 });
    bunExpect(s.calls.some((c) => c.method === "GET" && c.path === "/api/sessions/s-live/live")).toBe(true);
  } finally {
    await page.close();
  }
}, 30_000);

test("earlier messages are one press away, and a line stands above what is new since the person last looked", async () => {
  const page = await at("#s-long");
  try {
    const thread = page.locator("#thread");
    await expect(thread.locator(".rv")).toContainText("The newest answer.", { timeout: 10_000 });
    await expect(thread.locator(".cv-mark.is-new")).toHaveText("New since you last looked · 2");
    await expect(thread).not.toContainText("The first thing asked.");
    await thread.getByRole("button", { name: /Earlier messages/ }).click();
    await expect(thread.locator(".rv")).toContainText("The first thing asked.");
    await expect(thread.getByRole("button", { name: /Earlier messages/ })).toHaveCount(0);
  } finally {
    await page.close();
  }
}, 30_000);

test("while a reply grows past the screen its newest line rests just above the composer, and on a phone above the switch too, under nothing", async () => {
  for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    const page = await browser.newPage({ viewport });
    try {
      await page.goto(`${s.url}/sessions.html#s-grow`);
      const newest = page.locator("#thread .rv-turn").getByText("Paragraph 40 of the long report");
      await expect(newest).toBeVisible({ timeout: 20_000 });
      // where the line stands against what floats over the foot, and what is drawn on top of its two ends
      const stands = () => newest.evaluate((el) => {
        const r = el.getBoundingClientRect();
        const foot = ["#compWrap", ".switch", ".need-float"].map((q) => document.querySelector(q)?.getBoundingClientRect())
          .filter((b): b is DOMRect => !!b && b.height > 0 && b.top > innerHeight / 2).map((b) => b.top);
        const over = (x: number) => { const top = document.elementFromPoint(x, r.top + r.height / 2); return !!top && (top === el || el.contains(top) || top.contains(el)) && !!top.closest(".rv"); };
        return { above: Math.round(Math.min(...foot) - r.bottom), clear: over(r.left + 2) && over(r.right - 2) };
      });
      await expect.poll(async () => (await stands()).clear, { timeout: 10_000 }).toBe(true);
      const { above } = await stands();
      bunExpect(above).toBeGreaterThanOrEqual(0);
      bunExpect(above).toBeLessThan(160);
    } finally {
      await page.close();
    }
  }
}, 60_000);

test("the question a session waits on is a numbered answer, and pressing 2 sends that choice to splice", async () => {
  const page = await at("#s-ask");
  try {
    const ask = page.locator("#dock .ask");
    await expect(ask).toContainText("Which tide table?", { timeout: 10_000 });
    await ask.focus();
    await page.keyboard.press("2");
    await expect.poll(() => posts("/api/sessions/s-ask/answer")).toEqual([{ choice: 2, label: "The old one" }]);
  } finally {
    await page.close();
  }
}, 30_000);

test("screen-backed permission answers carry the choice's words and the prompt they were read from, from board and open dock, and failed /screen reads clear stale choices", async () => {
  let screenFail = false;
  const localStub = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: {} }] },
    ...servedFamilies([{key: "acme", family: "anthropic", provider: "acme", models: [["acme-1", "Acme 1"]]}]),
    "/api/models": { heads: [{ head: "acme", models: [{ id: "acme-1", label: "Acme 1" }] }] },
    "/api/sessions": () => ({
      reading: true,
      sessions: [
        row("s-perm", "perm-runner", {
          status: "waiting",
          waiting_for: "permission",
          last: { role: "assistant", tool: "Bash", text: JSON.stringify({ command: "git status" }), ts: Date.now() - MIN },
        }),
      ],
    }),
    "/api/teams": { teams: [] },
    "/api/sessions/s-perm/transcript": { messages: [], earlier: null },
    "/api/sessions/s-perm/screen": () => (screenFail
      ? Response.json({ error: "screen unreadable" }, { status: 503 })
      : { asked: "Run git status?", choices: [{ choice: 1, label: "Allow once" }, { choice: 2, label: "Deny" }] }),
    "/api/sessions/history": { sessions: [] },
  });
  const localPosts = (path: string) => localStub.calls.filter((c) => c.method === "POST" && c.path === path).map((c) => c.body);
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    // Board card answer posts the choice, its words and the prompt
    await page.goto(`${localStub.url}/sessions.html`);
    const boardAsk = page.locator("#board .srow .ask");
    await expect(boardAsk).toContainText("Run git status?", { timeout: 10_000 });
    await boardAsk.locator(".opt", { hasText: "Allow once" }).click();
    await expect.poll(() => localPosts("/api/sessions/s-perm/answer")).toEqual([{ choice: 1, label: "Allow once", asked: "Run git status?" }]);

    // Open session dock answer posts the same
    await page.goto(`${localStub.url}/sessions.html#s-perm`);
    const dockAsk = page.locator("#dock .ask");
    await expect(dockAsk).toContainText("Run git status?", { timeout: 10_000 });
    await dockAsk.locator(".opt", { hasText: "Deny" }).click();
    await expect.poll(() => localPosts("/api/sessions/s-perm/answer")).toEqual([
      { choice: 1, label: "Allow once", asked: "Run git status?" },
      { choice: 2, label: "Deny", asked: "Run git status?" },
    ]);

    // When a subsequent /screen read fails, stale choices are cleared and no longer clickable
    screenFail = true;
    await expect(page.locator("#dock .ask")).toHaveCount(0, { timeout: 10_000 });
    await page.locator("#back").click();
    await expect(page.locator("#board .srow .ask")).toHaveCount(0, { timeout: 10_000 });
  } finally {
    await page.close();
    localStub.stop();
  }
}, 40_000);

/** a page over [sessions], with [more] answers; the sessions are read afresh on every request */
const board = (sessions: () => unknown[], more: Record<string, Answer> = {}) => stub({
  "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: {} }] },
  ...servedFamilies([{ key: "acme", family: "anthropic", provider: "acme", models: [["acme-1", "Acme 1"]] }]),
  "/api/models": { heads: [{ head: "acme", models: [{ id: "acme-1", label: "Acme 1" }] }] },
  "/api/sessions": () => ({ reading: true, sessions: sessions() }),
  "/api/teams": { teams: [] },
  "/api/sessions/history": { sessions: [] },
  ...more,
});
const bodies = (on: Stub, path: string) => on.calls.filter((c) => c.method === "POST" && c.path === path).map((c) => c.body);

// Dec 24, 2026: a question was told from another by its words and options alone, so the page kept drawing the first
// command under the prompt for the second, and an answer splice refused left the options dead until a reload.
test("a permission shows the command its screen shows, another command under the same question replaces it, and a refused answer can be given again", async () => {
  const panel = (command: string) => [{ text: "Bash command" }, { text: command, framed: true }, { text: "Do you want to proceed?" }];
  let command = "git status", refuse = false;
  const on = board(() => [row("s-perm", "perm-runner", {
    status: "waiting", waiting_for: "permission",
    // the transcript's last call is not what the screen asks about: it is never drawn as it
    last: { role: "assistant", tool: "Bash", text: JSON.stringify({ command: "ls /elsewhere" }), ts: Date.now() - MIN },
  })], {
    "/api/sessions/s-perm/transcript": { messages: [], earlier: null },
    "/api/sessions/s-perm/screen": () => ({ asked: "Do you want to proceed?", panel: panel(command), choices: [{ choice: 1, label: "Yes" }, { choice: 2, label: "No" }] }),
    "POST /api/sessions/s-perm/answer": () => (refuse ? Response.json({ error: "the screen no longer shows that choice" }, { status: 409 }) : {}),
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${on.url}/sessions.html#s-perm`);
    const ask = page.locator("#dock .ask"), yes = ask.locator(".opt", { hasText: "Yes" });
    await expect(ask.locator(".ask-cmd")).toContainText("git status", { timeout: 10_000 });
    await expect(ask).not.toContainText("ls /elsewhere");
    command = "git push --force";
    await expect(ask.locator(".ask-cmd")).toContainText("git push --force", { timeout: 10_000 });
    await expect(ask.locator(".ask-cmd")).not.toContainText("git status");
    refuse = true;
    await yes.click();
    await expect(page.locator(".comp-context")).toContainText("Not answered: the screen no longer shows that choice");
    await expect(yes).toBeEnabled({ timeout: 10_000 });
    refuse = false;
    await yes.click();
    const answer = { choice: 1, label: "Yes", asked: "Do you want to proceed?", panel: panel("git push --force") };
    await expect.poll(() => bodies(on, "/api/sessions/s-perm/answer")).toEqual([answer, answer]);
    // the same question over the same command, asked again: it can be answered again
    await expect(yes).toBeEnabled({ timeout: 10_000 });
  } finally {
    await page.close();
    on.stop();
  }
}, 40_000);

// Dec 24, 2026: a call that asks several questions shows them one after another, but its transcript row names them all;
// the page drew the first until the last was answered, so a Yes meant for the first answered one nobody had seen.
test("a call that asks two questions shows the one its screen is on, and each answer goes with that one", async () => {
  const panel = (question: string) => [{ text: question }];
  const asks = ["Keep the old table?", "Delete the new table?"].map((question) => ({ question, options: ["Yes", "No"], multi: false }));
  let at = 0;
  const on = board(() => [row("s-two", "chart-checker", {
    waiting_for: "input needed", last: { role: "assistant", tool: "AskUserQuestion", text: "{}", ts: Date.now() - MIN, asks },
  })], {
    "/api/sessions/s-two/transcript": { messages: [], earlier: null },
    "/api/sessions/s-two/screen": () => ({ asked: asks[at]!.question, panel: panel(asks[at]!.question), choices: [{ choice: 1, label: "Yes" }, { choice: 2, label: "No" }] }),
    "POST /api/sessions/s-two/answer": () => { at = 1; return {}; },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${on.url}/sessions.html#s-two`);
    const ask = page.locator("#dock .ask"), yes = ask.locator(".opt", { hasText: "Yes" });
    await expect(ask.locator(".ask-q")).toHaveText("Keep the old table?", { timeout: 10_000 });
    await expect(ask.locator(".eyebrow")).toHaveText("Question");
    await yes.click();
    await expect(ask.locator(".ask-q")).toHaveText("Delete the new table?", { timeout: 10_000 });
    await yes.click();
    await expect.poll(() => bodies(on, "/api/sessions/s-two/answer")).toEqual(
      asks.map(({ question }) => ({ choice: 1, label: "Yes", asked: question, panel: panel(question) })),
    );
  } finally {
    await page.close();
    on.stop();
  }
}, 40_000);

test("a message goes to the session it names, spaces in the name and all, and one that names nobody is not sent", async () => {
  const on = board(() => [row("s-open", "chart-writer"), row("s-login", "Fix the login page"), row("s-login2", "Fix the login page"), row("s-notes", "Write the tide notes"), row("s-tides", "Ask @chart-writer about tides")], {
    "/api/sessions/s-open/transcript": { messages: [], earlier: null },
  });
  const said = (id: string) => bodies(on, `/api/sessions/${id}/say`);
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${on.url}/sessions.html#s-open`);
    await expect(page.locator("#title")).toHaveText("chart-writer", { timeout: 10_000 });
    const box = page.locator("#compWrap textarea");
    // a send is over once the round button offers the next one
    const idle = () => expect(page.locator("#compWrap .send")).toHaveAttribute("aria-label", "Send");
    const strip = page.locator(".comp-context");
    // picked from the list: two sessions share the name, and the one picked gets it
    await box.pressSequentially("@Fix");
    await page.locator(".suggest .sg-row", { hasText: "Fix the login page" }).nth(1).click();
    await box.pressSequentially("run the tests");
    await box.press("Enter");
    await expect.poll(() => said("s-login2")).toEqual([{ text: "@Fix the login page run the tests" }]);
    await idle();
    // typed by hand, whole
    await box.fill("@write the tide notes and stop there");
    await box.press("Enter");
    await expect.poll(() => said("s-notes")).toEqual([{ text: "@write the tide notes and stop there" }]);
    await idle();
    // a name with an @ of its own, picked and typed: the session named inside it is not addressed
    await box.pressSequentially("@Ask");
    await page.locator(".suggest .sg-row", { hasText: "about tides" }).click();
    await box.pressSequentially("now");
    await box.press("Enter");
    await expect.poll(() => said("s-tides")).toEqual([{ text: "@Ask @chart-writer about tides now" }]);
    await idle();
    await box.fill("@ask @chart-writer about tides again");
    await box.press("Enter");
    await expect.poll(() => said("s-tides")).toHaveLength(2);
    await idle();
    // two sessions have this name, and nobody has the next: nothing is sent, and the words are still there
    await box.fill("@Fix the login page again");
    await box.press("Enter");
    await expect(strip).toContainText("Not sent: 2 sessions are named Fix the login page");
    await expect(box).toHaveValue("@Fix the login page again");
    await idle();
    await box.fill("@nobody are you there");
    await box.press("Enter");
    await expect(strip).toContainText("Not sent: no running session or team is @nobody");
    await expect(box).toHaveValue("@nobody are you there");
    await idle();
    bunExpect([...said("s-login"), ...said("s-open")]).toEqual([]);
    // an @ that is no mention is only words, for the open session
    await box.fill("Keep the @Test lines");
    await box.press("Enter");
    await expect.poll(() => said("s-open")).toEqual([{ text: "Keep the @Test lines" }]);
    bunExpect(said("s-login")).toEqual([]);
  } finally {
    await page.close();
    on.stop();
  }
}, 40_000);

test("the composer offers only what it sends, and a refused message comes back to the box", async () => {
  const on = board(() => [row("s-open", "chart-writer")], {
    "/api/sessions/s-open/transcript": { messages: [], earlier: null },
    "POST /api/sessions/s-open/say": () => Response.json({ error: "its prompt already holds words" }, { status: 409 }),
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${on.url}/sessions.html#s-open`);
    await expect(page.locator("#title")).toHaveText("chart-writer", { timeout: 10_000 });
    const comp = page.locator("#compWrap .comp"), box = comp.locator("textarea");
    await expect(comp.getByRole("button")).toHaveCount(1);
    await expect(comp.getByRole("button", { name: "Send" })).toBeVisible();
    await expect(comp.locator("input")).toHaveCount(0);
    await box.fill("Read the tide table again");
    await box.press("Enter");
    await expect(page.locator(".comp-context")).toContainText("Not sent: its prompt already holds words");
    await expect(box).toHaveValue("Read the tide table again");
    await expect(comp.getByRole("button", { name: "Send" })).toBeEnabled();
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("a team message one member refuses says which, and is not put back to be sent twice to the others", async () => {
  const on = board(() => [row("s-one", "chart-writer"), row("s-two", "chart-checker")], {
    "/api/teams": { teams: [{ id: "t1", name: "crew", goal: "", repo: "/work/harbor", archived: false, slots: [
      { id: "one", role: "Lead", head: "acme", lead: true, session: "s-one" }, { id: "two", role: "Builder", head: "acme", lead: false, session: "s-two" },
    ] }] },
    "POST /api/sessions/s-two/say": () => Response.json({ error: "its prompt already holds words" }, { status: 409 }),
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${on.url}/sessions.html`);
    // a quiet team rests folded, so its rows are read but not shown
    await expect(page.locator('#board [data-sid="s-two"]')).toHaveCount(1, { timeout: 10_000 });
    const box = page.locator("#compWrap textarea");
    await box.fill("@crew run the tests");
    await box.press("Enter");
    await expect(page.locator(".comp-context")).toContainText("Sent to 1 of 2 sessions. Not sent to chart-checker: its prompt already holds words");
    await expect(box).toHaveValue("");
    bunExpect(bodies(on, "/api/sessions/s-one/say")).toEqual([{ text: "@crew run the tests" }]);
  } finally {
    await page.close();
    on.stop();
  }
}, 30_000);

test("Stop, Continue on and Back each do their one move", async () => {
  const page = await at("#s-talk");
  try {
    await expect(page.locator("#conv")).toBeVisible({ timeout: 10_000 });
    await page.locator("#stStop").click();
    await expect.poll(() => posts("/api/sessions/s-talk/stop").length).toBe(1);
    await page.locator("#stModel").click();
    // Even when an old launcher exists, move through the provider-specific selector from the gateway.
    await expect(page.locator(".pk-row", { hasText: "claude-globex" })).toHaveCount(0);
    await page.locator(".pk-row", { hasText: "ChatGPT" }).click();
    await page.locator(".pk-row", { hasText: "Globex 2" }).click();
    await expect.poll(() => posts("/api/sessions/s-talk/continue")).toEqual([{ head: "door", model: "claude-openai--globex-2" }]);
    await page.locator("#back").click();
    await expect(page.locator("#board")).toBeVisible();
    bunExpect(new URL(page.url()).hash).toBe("");
  } finally {
    await page.close();
  }
}, 30_000);

test("opening a different session from the keyboard retires the old conversation’s model choice", async () => {
  const page = await at("#s-talk", 3840);
  try {
    await page.locator("#stModel").click();
    const choices = page.getByRole("dialog", { name: /Continue on/ });
    await choices.getByText("ChatGPT", { exact: true }).click();
    await expect(choices).toContainText("Globex 2");
    // No pointerdown outside the picker: switching conversations must dismiss it on its own.
    await page.getByRole("button", { name: /map-drawer/ }).press("Enter");
    await expect(page.locator("#title")).toHaveText("map-drawer");
    await expect(choices).toBeHidden();
    await expect(page.locator("#thread")).toContainText("Fix the harbor map.");
  } finally {
    await page.close();
  }
}, 30_000);

test("gateway-only Continue on uses the exact selector and never replays the current model", async () => {
  const first = provider("one", "First plan", "openai", [["shared", "Current"]]);
  const next = provider("two", "Other plan", "openai", [["shared", "Second"]]);
  const desktop = provider("third", "Desktop only", "openai", [["third", "Third"]], { desktop_only: true });
  const localStub = stub({
    ...served(first, next, desktop),
    "/api/gateway": { providers: [first, { ...next, models: [
      { ...next.models[0], selector: "claude-work--shared", context_window: 32000 },
      { id: "not-offered", label: "Not served", served: false },
    ] }, desktop] },
    "/api/sessions": { reading: true, sessions: [
      row("s-talk", "writer", { head: "door", model: "claude-one--shared", route: "door" }),
    ] },
    "/api/sessions/s-talk/transcript": LOG,
    "POST /api/sessions/s-talk/continue": () => Response.json({
      reason: "not_ours", error: "Switch inside the open Claude Code session.", model_command: "/model claude-work--shared",
    }, { status: 409 }),
    "/api/perf/turns": { heads: [{ rows: [
      { session: "s-talk", ts: Date.now(), in_tokens: 24000, cached_tokens: 20000, cache_write_tokens: 1000, first_byte: 240, total: 1800 },
    ] }] },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const writes = () => localStub.calls.filter(c => c.method === "POST");
  try {
    await page.goto(localStub.url + "/sessions.html#s-talk");
    const picker = page.locator(".lens:visible");
    await expect.poll(() => localStub.calls.some(c => c.path === "/api/perf/turns")).toBe(true);
    await page.locator("#stModel").click();
    await expect(picker).not.toContainText("Desktop only");
    await picker.getByText("First plan").click();
    await picker.getByText("Current model · No change").click();
    await expect(picker).toBeHidden();
    await page.setViewportSize({ width: 3840, height: 2050 });
    await page.locator("#stModel").click();
    await picker.getByText("Other plan").click();
    await expect(picker).toBeInViewport({ ratio: 1 });
    // At the desk the last input, destination and transcript stay readable together.
    const choice = await picker.boundingBox(), thread = await page.locator("#thread").boundingBox();
    bunExpect(choice!.x + choice!.width).toBeLessThanOrEqual(thread!.x);
    await expect(picker).toContainText("Last input: 24,000 tokens");
    await expect(picker).toContainText("32,000 context tokens · 75% of window");
    const reading = page.locator("#comparison");
    await expect(reading.getByText("24,000 tokens", { exact: true })).toBeVisible();
    await expect(reading.getByText("20,000 tokens", { exact: true })).toBeVisible();
    await expect(reading.getByText("83%", { exact: true })).toBeVisible();
    await expect(reading.getByText("Not reported", { exact: true })).toBeVisible();
    await expect(reading.getByText("240 ms", { exact: true })).toBeVisible();
    await expect(reading.getByText("1.8 s", { exact: true })).toBeVisible();
    await reading.getByText("Last request").click();
    await expect(reading.getByText("Read from cache")).toBeHidden();
    await expect(picker).toBeVisible();
    await expect(picker).not.toContainText("May need compaction");
    await expect(picker).not.toContainText("Not served");
    bunExpect(writes()).toEqual([]);
    await picker.getByText("Second", { exact: true }).click();
    await expect.poll(() => writes().map(c => [c.path, c.body])).toEqual([
      ["/api/sessions/s-talk/continue", { head: "door", model: "claude-work--shared" }],
    ]);
    await expect(page.locator(".pending-moves")).toContainText("/model claude-work--shared");
    await expect(page.getByRole("button", { name: "Copy model command" })).toBeVisible();
    await page.getByRole("button", { name: "Cancel move" }).click();
    await expect(page.locator(".pending-moves")).toBeHidden();
  } finally {
    await page.close();
    localStub.stop();
  }
}, 30_000);

for (const scenario of ["hidden provider", "streaming on another provider", "remote door"]) {
  test("a matching id is still a real choice: " + scenario, async () => {
    const id = "claude-opus-5-5";
    const other = provider("two", "Other plan", "anthropic", [[id, "Opus"]]);
    const next = provider("one", "Local plan", "anthropic", [[id, "Opus"]]);
    const remote = scenario === "remote door";
    const streaming = scenario === "streaming on another provider";
    const local = stub({
      ...served(next, other),
      "/api/gateway": { providers: [
        { ...next, models: [{ ...next.models[0], gateway_id: id }] },
        { ...other, models: streaming ? other.models : [] },
      ] },
      "/api/sessions": { reading: true, sessions: [row("s-talk", "writer", {
        head: "door", route: "door", model: remote ? next.models[0]!.selector : id,
        door: { machine: remote ? "away" : null }, account_provider: streaming ? "one" : "two",
      })] },
      "/api/sessions/s-talk/transcript": LOG,
      "/api/heads/two/turns/live": { turns: streaming ? [{ session: "s-talk", id: "live", model: id }] : [] },
    });
    const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
    try {
      await page.goto(local.url + "/sessions.html#s-talk");
      const picker = page.locator(".lens:visible");
      await page.locator("#stModel").click();
      await picker.getByText("Local plan").click();
      await expect(picker).not.toContainText("Current model");
      if (streaming) {
        await page.setViewportSize({ width: 3840, height: 2050 });
        await expect(picker.getByText("Other plan", { exact: true })).toBeVisible();
        await expect(picker.getByText("Local plan", { exact: true })).toBeVisible();
      }
      await picker.getByText("Opus", { exact: true }).click();
      await expect.poll(() => local.calls.filter(c => c.path === "/api/sessions/s-talk/continue").map(c => c.body))
        .toEqual([{ head: "door", model: "claude-one--claude-opus-5-5" }]);
    } finally {
      await page.close();
      local.stop();
    }
  }, 30_000);
}

for (const [scenario, title] of [
  ["idle", "waiting moves only the original idle client without stopping its turn"],
  ["ended", "a wait that outlives its session asks before opening a terminal"],
  ["board", "a wait on the board shows the last message without inventing a speaker"],
  ["off", "a wait keeps the resume choice but omits the conversation when reading is off"],
] as const) {
  test(title, async () => {
    const ended = scenario !== "idle";
    const path = "/api/sessions/s-talk/continue";
    const target = { head: "door", model: "claude-two--next" };
    const session = row("s-talk", "writer", { head: "door", model: "claude-one--now", route: "door", status: "working" });
    const local = stub({
      ...served(provider("one", "First plan", "openai", [["now", "Current"]]), provider("two", "Other plan", "openai", [["next", "Second"]])),
      "/api/sessions": { reading: true, sessions: [session] },
      "/api/sessions/s-talk/transcript": LOG,
      ["POST " + path]: () => Response.json({
        reason: "working", error: "Busy", owner: "42:10:5", stop_turn: "turn-1", when_idle: true,
      }, { status: 409 }),
    });
    const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
    const moves = () => local.calls.filter(c => c.method === "POST" && c.path === path).map(c => c.body);
    try {
      await page.goto(local.url + "/sessions.html#s-talk");
      const picker = page.locator(".lens:visible");
      await page.locator("#stModel").click();
      await picker.getByText("Other plan").click();
      await picker.getByText("Second", { exact: true }).click();
      const pending = page.locator(".pending-moves");
      await pending.getByRole("button", { name: "Wait until idle" }).click();
      await expect(pending).toContainText("Waiting for this session");
      if (scenario === "board") await page.locator("#back").click();
      else if (ended) await expect(page.locator("#thread")).toContainText("The parser reads the new column now.");
      local.answers["POST " + path] = { ok: true };
      const last = { text: "Harbor plan reviewed." };
      const rows = [{ ...session, status: "idle", availability: ended ? "gone" : "live", last }];
      local.answers["/api/sessions"] = { reading: scenario !== "off", sessions: rows };
      await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
      if (ended) {
        await expect(pending).toContainText("no longer running here");
        await expect(page.locator("#title")).toHaveText("1 model change needs you");
        if (scenario === "board") {
          await expect(pending.getByRole("blockquote")).toHaveText("Harbor plan reviewed.");
          await expect(pending.getByText("Reply", { exact: true })).toHaveCount(0);
        } else if (scenario === "ended") {
          await expect(pending).toContainText("The parser reads the new column now.");
          await expect(pending.getByText("Wait until idle", { exact: true })).toBeVisible();
          await expect(pending.getByText(/^Waited /)).toBeVisible();
          // The wide decision keeps the cost warning and all exits beside the read-only preview.
          await page.setViewportSize({ width: 3840, height: 2050 });
          await expect(pending.getByText(/Switching may reread/)).toBeInViewport({ ratio: 1 });
          for (const name of ["Resume in new terminal", "Choose another model", "Cancel move"]) {
            await expect(pending.getByRole("button", { name })).toBeInViewport({ ratio: 1 });
          }
          await pending.getByRole("button", { name: "Open conversation" }).click();
          await expect(page.locator("#thread")).toContainText("The parser reads the new column now.");
          await expect(page.locator("#stModel")).toBeHidden();
          await expect(pending).toBeHidden();
          await page.getByRole("button", { name: "Back to model change" }).click();
          await expect(pending.getByRole("button", { name: "Resume in new terminal" })).toBeVisible();
          local.answers["/api/sessions"] = { reading: false, sessions: rows };
          await page.evaluate(() => window.dispatchEvent(new Event("splice:signed-in")));
          await expect(pending.getByRole("blockquote")).toHaveCount(0);
        } else {
          await expect(pending.getByRole("blockquote")).toHaveCount(0);
          await expect(pending).not.toContainText("Harbor plan reviewed.");
        }
        bunExpect(moves()).toEqual([target]);
        await pending.getByRole("button", { name: "Resume in new terminal" }).click();
      }
      await expect(pending).toBeHidden();
      if (ended) await expect(page.locator("#title")).toHaveText("Nothing needs you");
      bunExpect(moves()).toEqual([target, { ...target, owner: ended ? "ended" : "42:10:5" }]);
    } finally {
      await page.close();
      local.stop();
    }
  }, 30_000);
}

test("a link to one session opens it, however slow the first read of the list is", async () => {
  slow = 2_500;
  const page = await at("#s-talk", 3840);
  try {
    await page.waitForTimeout(1_000);
    bunExpect(new URL(page.url()).hash).toBe("#s-talk");
    await expect(page.locator("#title")).toHaveText("chart-writer", { timeout: 10_000 });
  } finally {
    slow = 0;
    await page.close();
  }
}, 30_000);

// Nov 21, 2026: the page's words for a transcript splice could not read are "Transcript did not load"; this test still
// looked for "Not read", which the page stopped saying before the lane was merged.
test("a session splice cannot find opens on No transcript, an unreadable one on Transcript did not load, and the daemon's words stay off the page", async () => {
  const page = await at("#nowhere0-0000");
  const warned: string[] = [];
  page.on("console", (m) => { if (m.type() === "warning") warned.push(m.text()); });
  try {
    await expect(page.locator("#thread")).toContainText("No transcript", { timeout: 10_000 });
    await page.locator("#back").click();
    await expect(page.locator("#board .srow", { hasText: "chart-writer" })).toBeVisible();
    await page.goto("about:blank");
    await page.goto(`${s.url}/sessions.html#s-unread`);
    await expect(page.locator("#thread")).toContainText("Transcript did not load", { timeout: 10_000 });
    await expect(page.locator("body")).not.toContainText("AccessDenied");
    await expect.poll(() => warned.some((w) => w.includes("AccessDeniedException"))).toBe(true);
  } finally {
    await page.close();
  }
}, 40_000);

test("when a session is open the composer aligns with the chat history container across viewports and shows the active target bar", async () => {
  for (const viewport of [
    { width: 1440, height: 900 },
    { width: 1920, height: 1080 },
    { width: 3840, height: 2160 },
    { width: 390, height: 844 },
  ]) {
    const page = await browser.newPage({ viewport });
    try {
      await page.goto(`${s.url}/sessions.html#s-talk`);
      await expect(page.locator("#thread .rv")).toContainText("The parser reads the new column now.", { timeout: 10_000 });
      await expect(page.locator("body")).toHaveClass(/is-conv/);
      const bar = page.locator("#cvCompBar");
      await expect(bar).toBeVisible();
      await expect(bar).toContainText("Replying to");
      await expect(bar).toContainText("chart-writer");
      await expect(bar.locator(".cv-comp-proj")).toContainText("harbor");

      const geom = await page.evaluate(() => {
        const t = document.querySelector("#thread")!.getBoundingClientRect();
        const c = document.querySelector("#compWrap")!.getBoundingClientRect();
        return {
          leftDiff: Math.abs(Math.round(c.left - t.left)),
          widthDiff: Math.abs(Math.round(c.width - t.width)),
          bottomGap: Math.abs(Math.round(innerHeight - c.bottom)),
        };
      });
      bunExpect(geom.leftDiff).toBeLessThanOrEqual(2);
      bunExpect(geom.widthDiff).toBeLessThanOrEqual(2);
      bunExpect(geom.bottomGap).toBeLessThanOrEqual(2);

      // Returning to the board restores the overview mode and hides the conversation target bar
      await page.locator("#back").click();
      await expect(page.locator("body")).not.toHaveClass(/is-conv/);
      await expect(bar).toBeHidden();
    } finally {
      await page.close();
    }
  }
}, 60_000);

test("a fresh manager uses the configured gateway selector without any old commands", async () => {
  const p = provider("remote", "Plan", "openai", [["big", "Big"], ["small", "Small"]]);
  const localStub = stub({
    ...served(p),
    "/api/gateway": {
      providers: [{ ...p, models: [p.models[0], { ...p.models[1], gateway_id: "claude-api--s" }] }],
      terminal: { starting_model_selector: "claude-api--s", starting_model: "claude-api--s" },
    },
    "/api/sessions": { reading: true, sessions: [] },
    "/api/teams": { teams: [] },
    "/api/manager": { state: "off", head: null, session_id: null, heads: [] },
    "POST /api/manager/start": { state: "live", head: "door", session_id: "mgr-1" },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(localStub.url + "/sessions.html");
    const text = page.locator("#compWrap textarea");
    await text.fill("Status check");
    await text.press("Enter");
    await expect.poll(() => localStub.calls.filter(c => c.method === "POST").map(c => [c.path, c.body])).toEqual([
      ["/api/manager/start", { head: "door", model: "claude-remote--small" }],
      ["/api/sessions/mgr-1/say", { text: "Status check" }],
    ]);
  } finally {
    await page.close();
    localStub.stop();
  }
}, 30_000);

test("the Manager answers its startup question before receiving the saved draft", async () => {
  const panel = [{ text: "Trust this project?", framed: false }];
  const screen = { asked: "Trust this project?", panel, choices: [{ choice: 1, label: "I trust this folder" }] };
  let registered = false;
  const service = stub({
    ...servedFamilies([{ key: "one", family: "openai", models: [["one", "One"]] }]),
    "/api/sessions": { reading: true, sessions: [] },
    "/api/manager": () => registered ? { state: "live", session_id: "mgr", status: "idle" }
      : { state: "off", heads: [{ key: "one", ready: true }] },
    "POST /api/manager/start": () => Response.json({ state: "live", session_id: "mgr", status: "waiting" }, { status: 202 }),
    "/api/sessions/mgr/screen": screen,
    "POST /api/sessions/mgr/answer": () => { registered = true; return {}; },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(service.url + "/sessions.html");
    const text = page.locator("#compWrap textarea");
    await text.fill("Which plans have room?");
    await text.press("Enter");
    const dialog = page.locator(".lens:visible .ask");
    await expect(dialog).toContainText("Trust this project?");
    await expect(text).toHaveValue("Which plans have room?");
    const posts = () => service.calls.filter(c => c.method === "POST" && c.path.includes("/sessions/mgr/")).map(c => [c.path, c.body]);
    bunExpect(posts()).toEqual([]);
    await dialog.getByRole("button", { name: /I trust this folder/ }).click();
    await expect.poll(posts).toEqual([
      ["/api/sessions/mgr/answer", { choice: 1, label: "I trust this folder", asked: "Trust this project?", panel }],
      ["/api/sessions/mgr/say", { text: "Which plans have room?" }],
    ]);
  } finally {
    await page.close();
    service.stop();
  }
}, 30_000);

test("a vanished manager selection retains the draft until the user chooses a new model", async () => {
  const plan = provider("other", "Another plan", "openai", [["fresh", "Fresh"]]);
  const service = stub({
    ...served(plan),
    "/api/sessions": { reading: true, sessions: [] },
    "/api/teams": { teams: [] },
    "/api/manager": { state: "resumable", head: "door", session_id: "old", heads: [] },
    "POST /api/manager/start": (_url: URL, body: unknown) =>
      (body as { model?: string }).model === "claude-other--fresh"
        ? { state: "live", session_id: "old", head: "door" }
        : Response.json({ reason: "refused", error: "The saved model is gone" }, { status: 409 }),
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(service.url + "/sessions.html");
    const text = page.locator("#compWrap textarea");
    await text.fill("Finish the checks");
    await text.press("Enter");
    const alternative = page.getByRole("menuitem", { name: /Send with Fresh/ });
    await expect(alternative).toBeVisible();
    await expect(text).toHaveValue("Finish the checks");
    const posts = () => service.calls.filter(c => c.method === "POST").map(c => [c.path, c.body]);
    bunExpect(posts()).toEqual([["/api/manager/start", { head: "door" }]]);
    await alternative.click();
    await expect.poll(posts).toEqual([
      ["/api/manager/start", { head: "door" }],
      ["/api/manager/start", { head: "door", model: "claude-other--fresh" }],
      ["/api/sessions/old/say", { text: "Finish the checks" }],
    ]);
    await expect(text).toHaveValue("");
  } finally {
    await page.close();
    service.stop();
  }
}, 30_000);

test("starting the manager from the overview composer on a fresh install selects the first ready head when m.head is null", async () => {
  const localStub = stub({
    "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: {} }] },
    ...servedFamilies([{key: "acme", family: "anthropic", provider: "acme", models: [["acme-1", "Acme 1"]]}]),
    "/api/models": { heads: [{ head: "acme", models: [{ id: "acme-1", label: "Acme 1" }] }] },
    "/api/sessions": { reading: true, sessions: [] },
    "/api/teams": { teams: [] },
    "/api/manager": { state: "off", head: null, session_id: null, heads: [{ key: "acme", label: "claude-acme", ready: true }] },
    "POST /api/manager/start": { state: "live", head: "acme", session_id: "mgr-1" },
    "POST /api/sessions/mgr-1/say": { ok: true },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  try {
    await page.goto(`${localStub.url}/sessions.html`);
    const ta = page.locator("#compWrap textarea");
    await expect(ta).toBeVisible({ timeout: 10_000 });
    await ta.fill("Status check");
    await ta.press("Enter");
    await expect.poll(() => localStub.calls.find((c) => c.method === "POST" && c.path === "/api/manager/start")?.body, { timeout: 10_000 })
      .toEqual({ head: "acme" });
    await expect.poll(() => localStub.calls.find((c) => c.method === "POST" && c.path === "/api/sessions/mgr-1/say")?.body, { timeout: 10_000 })
      .toEqual({ text: "Status check" });
  } finally {
    await page.close();
    localStub.stop();
  }
}, 30_000);
