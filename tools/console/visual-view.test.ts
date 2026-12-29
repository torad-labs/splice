// The visual mode's view through a call's life as a host drives it: streaming, finished, cancelled and torn down.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch } from "./deck-stub.ts";
import { type HostScript, openView } from "./_mcp-app-host.ts";

const view = await Bun.file(new URL("../../modes/visual/resources/reply.html", import.meta.url)).text();
let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 60_000);
afterAll(async () => { await browser?.close(); });

const partial = (args: object) => ({ method: "ui/notifications/tool-input-partial", params: { arguments: args } });
const input = (args: object) => ({ method: "ui/notifications/tool-input", params: { arguments: args } });
const cancelled = { method: "ui/notifications/tool-cancelled", params: {} };

async function shown(script: HostScript, check: (view: Awaited<ReturnType<typeof openView>>) => Promise<void>) {
  const opened = await openView(browser, view, script);
  try { await check(opened); } finally { await opened.page.close(); }
}

test("visual view: a streaming fragment is only looked at, and the finished one runs", async () => {
  const widget_code = "<button id='go' onclick=\"this.textContent = 'ran'\">Go</button><p id='out'>quiet</p>" +
    "<img src='data:,' onerror=\"document.getElementById('out').textContent = 'loaded'\">";
  await shown({ messages: [partial({ widget_code })] }, async ({ frame, tell }) => {
    const go = frame.locator("#go");
    await go.evaluate(button => (button as HTMLButtonElement).click());
    await expect(go).toHaveText("Go");
    bunExpect(await go.evaluate(button => button.getAttributeNames())).toEqual(["id"]);
    await expect(frame.locator("#out")).toHaveText("quiet");
    await tell(input({ widget_code }));
    await expect(frame.locator("#out")).toHaveText("loaded");
    await go.click();
    await expect(go).toHaveText("ran");
  });
}, 30_000);

test("visual view: a cancelled call leaves no half-drawn preview, and a finished drawing stays", async () => {
  await shown({ messages: [partial({ widget_code: "<p>Half</p>" }), cancelled] }, async ({ frame }) => {
    await expect(frame.locator("#view")).toHaveText("This visual was cancelled.");
  });
  await shown({ messages: [input({ widget_code: "<p>Whole</p>" }), cancelled] }, async ({ frame }) => {
    await expect(frame.locator("#view")).toHaveText("Whole");
  });
}, 30_000);

test("visual view: after teardown nothing moves, draws or is posted", async () => {
  await shown({ messages: [partial({ loading_messages: ["First", "Second"] })] }, async ({ page, frame, tell, said }) => {
    await expect(frame.locator("#view")).toHaveText("First");
    await tell({ id: "bye", method: "ui/resource-teardown" });
    await tell(input({ widget_code: "<p>Late</p>" }));
    await page.waitForTimeout(2_200); // the waiting line changes every 1.8 s
    await expect(frame.locator("#view")).toHaveText("First");
    bunExpect((await said()).at(-1)).toEqual({ jsonrpc: "2.0", id: "bye", result: {} });
  });
}, 30_000);

test("visual view: a widget's updateContext reaches the host as blocks and says whether it went", async () => {
  const widget_code = "<p id='out'></p><script>(async () => { const went = [];" +
    "for (const text of ['taken', 'failed', 'refused']) went.push(await updateContext(text));" +
    "document.getElementById('out').textContent = went.join(); })();</script>";
  const answers = { "ui/update-model-context": [{ result: {} }, { result: { isError: true } }, { error: { code: -1, message: "no" } }] };
  await shown({ messages: [input({ widget_code })], answers }, async ({ frame, said }) => {
    await expect(frame.locator("#out")).toHaveText("true,false,false");
    const sent = (await said()).filter(message => message.method === "ui/update-model-context");
    bunExpect(sent.map(message => message.params)).toEqual(
      ["taken", "failed", "refused"].map(text => ({ content: [{ type: "text", text }] })),
    );
  });
}, 30_000);
