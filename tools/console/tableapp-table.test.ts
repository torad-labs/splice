// The tableapp mode's MCP Apps view as a host shows it: the shipped page in a sandboxed frame, handed a tool's input.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch } from "./deck-stub.ts";

const view = await Bun.file(new URL("../../modes/tableapp/resources/table.html", import.meta.url)).text();
let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 60_000);
afterAll(async () => { await browser?.close(); });

/** Shows [markdown] in the view, as a host does once the view has opened, and gives the page that holds its frame. */
async function shown(markdown: string) {
  const page = await browser.newPage();
  // Give the host its own origin, as in an MCP Apps client. The sandboxed frame remains opaque.
  const host = "https://client.invalid/";
  await page.route(host, route => route.fulfill({ contentType: "text/html", body: "<!doctype html><body>" }));
  await page.goto(host);
  await page.evaluate(({ view, markdown }) => new Promise<void>((done) => {
    const frame = document.createElement("iframe");
    frame.setAttribute("sandbox", "allow-scripts");
    const send = (message: object) => frame.contentWindow!.postMessage({ jsonrpc: "2.0", ...message }, "*");
    window.addEventListener("message", ({ source, data }) => {
      if (source !== frame.contentWindow) return;
      if (data.method === "ui/initialize") send({ id: data.id, result: { hostContext: {} } });
      if (data.method === "ui/notifications/initialized") {
        send({ method: "ui/notifications/tool-input", params: { arguments: { markdown } } });
        // Wait for the view to process the input before checking what it drew.
        send({ id: "settled", method: "ping" });
      }
      if (data.id === "settled") done();
    });
    frame.srcdoc = view;
    document.body.append(frame);
  }), { view, markdown });
  return page;
}

test("tableapp view: an escaped pipe stays in its cell and the row keeps its last value", async () => {
  const page = await shown("| Pattern | Use |\n| --- | --- |\n| a\\|b | z |\nc\\|d | y\\|");
  try {
    const cells = page.frameLocator("iframe").locator("#tb td");
    await expect(cells).toHaveText(["a|b", "z", "c|d", "y|"]);
  } finally {
    await page.close();
  }
}, 30_000);
