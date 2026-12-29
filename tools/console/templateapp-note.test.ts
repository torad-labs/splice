// The template app's page as a host shows it: the shipped page in a sandboxed frame.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch } from "./deck-stub.ts";
import { openView } from "./_mcp-app-host.ts";

const view = await Bun.file(new URL("../../modes/templateapp/resources/note.html", import.meta.url)).text();
let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 60_000);
afterAll(async () => { await browser?.close(); });

test("note view: a host's ping with the id of the view's own hello is answered, and the note is shown", async () => {
  const { page, frame, said } = await openView(browser, view, {
    beforeHello: [{ id: 1, method: "ping" }],
    messages: [{ method: "ui/notifications/tool-input", params: { arguments: { title: "Tide", text: "High at 04:10." } } }],
  });
  try {
    await expect(frame.locator("#title")).toHaveText("Tide");
    await expect(frame.locator("#text")).toHaveText("High at 04:10.");
    const [hello, pong, ready] = await said();
    bunExpect(hello).toMatchObject({ id: 1, method: "ui/initialize" });
    bunExpect(pong).toEqual({ jsonrpc: "2.0", id: 1, result: {} });
    bunExpect(ready).toMatchObject({ method: "ui/notifications/initialized" });
  } finally {
    await page.close();
  }
}, 30_000);
