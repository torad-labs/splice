// The reader's own page (reply-view/index.html) joins what it reads into one conversation: a short one still has a way to
// its older messages, a reply whose transcript came before its end is drawn once it ends, and the last event of a feed
// whose lines end in a bare CR is drawn. Through the real page against a stub daemon with a made-up conversation.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch, stub, type Answer } from "./deck-stub.ts";

const NOW = Date.now();
const ASKED = { index: 0, role: "user", text: "Where is the north pier?", ts: NOW - 60_000 };

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

async function reader(transcript: (url: URL) => unknown, live: Answer) {
  const s = stub({ "/api/sessions": { sessions: [] }, "/api/sessions/s-read/transcript": transcript, "/api/sessions/s-read/live": live });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1200 } });
  await page.goto(`${s.url}/reply-view/index.html?session=s-read`);
  return { page, async close() { await page.close(); s.stop(); } };
}
const noFeed = () => Response.json({ error: "no feed" }, { status: 404 });
const events = { "content-type": "text/event-stream", "cache-control": "no-store" };

test("a conversation that fits the window has a button to its earlier messages", async () => {
  const pages: Record<string, unknown> = {
    end: { messages: [{ index: 4, role: "user", text: "The newest question.", ts: NOW }], earlier: "c1" },
    c1: { messages: [ASKED], earlier: null },
  };
  const { page, close } = await reader((url) => pages[url.searchParams.get("before") ?? ""] ?? { messages: [] }, noFeed);
  try {
    await expect(page.locator("#reader")).toContainText("The newest question.");
    await page.getByRole("button", { name: "Show earlier messages" }).click();
    await expect(page.locator("#reader")).toContainText("Where is the north pier?");
    await expect(page.locator("#edge")).toHaveText("Start of the conversation");
  } finally {
    await close();
  }
}, 40_000);

test("a reply whose transcript came before its end stays on the page when it ends", async () => {
  let end = () => {};
  let read = false;
  const { page, close } = await reader((url) => {
    if (url.searchParams.get("before") === "end") return { messages: [ASKED], earlier: null };
    read = true;
    return { messages: [ASKED, { index: 1, role: "assistant", text: "Beside the harbor office.", ts: NOW, message: "msg_1", model: "acme-1" }] };
  }, () => new Response(new ReadableStream({
    start(c) {
      const say = (event: string, data: unknown) => c.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`));
      say("hello", { session: "s-read", live: ["t1"] });
      say("turn", { turn: "t1", message: "msg_1", agent: null, model: "acme-1", head: "acme", compact: false, at: NOW });
      say("text", { turn: "t1", index: 0, delta: "Beside the harbor office.\n\n" });
      end = () => say("end", { turn: "t1", stop_reason: "end_turn", error: null });
    },
  }), { headers: events }));
  try {
    await expect(page.locator(".rv-live")).toContainText("Beside the harbor office.");
    await expect.poll(() => read).toBe(true);
    end();
    await expect(page.locator(".rv-history")).toContainText("Beside the harbor office.");
    await expect(page.locator("#reader").getByText("Beside the harbor office.")).toHaveCount(1);
  } finally {
    await close();
  }
}, 40_000);

test("the last event of a feed whose lines end in a bare CR is drawn", async () => {
  let joins = 0;
  const said = [
    ["hello", { session: "s-read", live: ["t1"] }],
    ["turn", { turn: "t1", message: "msg_1", agent: null, model: "acme-1", head: "acme", compact: false, at: NOW }],
    ["text", { turn: "t1", index: 0, delta: "Beside the harbor office.\n\n" }],
  ].map(([event, data]) => `event: ${event as string}\rdata: ${JSON.stringify(data)}\r\r`).join("");
  const { page, close } = await reader((url) => (url.searchParams.get("before") === "end" ? { messages: [ASKED], earlier: null } : { messages: [] }),
    () => (joins++ ? noFeed() : new Response(said, { headers: events })));
  try {
    await expect(page.locator(".rv-live")).toContainText("Beside the harbor office.");
    bunExpect(joins).toBeGreaterThan(0);
  } finally {
    await close();
  }
}, 40_000);
