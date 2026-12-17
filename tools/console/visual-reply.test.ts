// A host can replay a kept page without the original tool arguments. Exercise the shipped MCP Apps view in a frame.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch } from "./deck-stub.ts";

const view = await Bun.file(new URL("../../modes/visual/resources/reply.html", import.meta.url)).text();
let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 60_000);
afterAll(async () => { await browser?.close(); });

const structuredContent = { html: "<main>Kept page</main>" };
const _meta = { "torad.ai/visual": { html: "<main>Older page</main>" } };
for (const [name, input, result, expected] of [
  ["structured content takes precedence over legacy metadata", {}, { structuredContent, _meta }, "Kept page"],
  ["older hosts still replay pages", {}, { _meta }, "Older page"],
  ["tool input owns the page", { html: "<main>Original</main>" }, { structuredContent }, "Original"],
  ["a result cannot replace a widget", { widget_code: "<p>Widget</p>" }, { structuredContent }, "Widget"],
  ["unrelated metadata is not rendered", {}, { _meta: { other: structuredContent } }, "Drawing…"],
  ["failed calls do not draw a result", {}, { isError: true, structuredContent }, "Drawing…"],
] as const) {
  test(`visual reply: ${name}`, async () => {
    const page = await browser.newPage();
    try {
      // Give the host its own origin, as in an MCP Apps client. The sandboxed frame remains opaque.
      const host = "https://client.invalid/";
      await page.route(host, route => route.fulfill({ contentType: "text/html", body: "<!doctype html><body>" }));
      await page.goto(host);
      await page.evaluate(({ view, input, result }) => new Promise<void>((done) => {
        const frame = document.createElement("iframe");
        frame.setAttribute("sandbox", "allow-scripts");
        const send = (message: object) => frame.contentWindow!.postMessage({ jsonrpc: "2.0", ...message }, "*");
        window.addEventListener("message", ({ source, data }) => {
          if (source !== frame.contentWindow) return;
          if (data.method === "ui/initialize") send({ id: data.id, result: { hostContext: {} } });
          if (data.method === "ui/notifications/initialized") {
            send({ method: "ui/notifications/tool-input", params: { arguments: input } });
            send({ method: "ui/notifications/tool-result", params: result });
            // Wait for the view to process both messages before checking what stayed on screen.
            send({ id: "settled", method: "ping" });
          }
          if (data.id === "settled") done();
        });
        frame.srcdoc = view;
        document.body.append(frame);
      }), { view, input, result });
      await expect(page.frameLocator("iframe").locator("#view")).toHaveText(expected);
    } finally {
      await page.close();
    }
  }, 30_000);
}
