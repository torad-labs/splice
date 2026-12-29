// The tableapp mode's MCP Apps view as a host shows it: the shipped page in a sandboxed frame, handed a tool's input.
import { afterAll, beforeAll, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch } from "./deck-stub.ts";

const view = await Bun.file(new URL("../../modes/tableapp/resources/table.html", import.meta.url)).text();
let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 60_000);
afterAll(async () => { await browser?.close(); });

/** Hands the view each of [inputs], as a host does once the view has opened, and gives the page that holds its frame.
 *  The host pings under the id of the view's own opening request, and goes on once that ping is answered. */
async function shown(...inputs: { markdown: string; title?: string }[]) {
  const page = await browser.newPage();
  // Give the host its own origin, as in an MCP Apps client. The sandboxed frame remains opaque.
  const host = "https://client.invalid/";
  await page.route(host, route => route.fulfill({ contentType: "text/html", body: "<!doctype html><body>" }));
  await page.goto(host);
  await page.evaluate(({ view, inputs }) => new Promise<void>((done, fail) => {
    const frame = document.createElement("iframe");
    frame.setAttribute("sandbox", "allow-scripts");
    const send = (message: object) => frame.contentWindow!.postMessage({ jsonrpc: "2.0", ...message }, "*");
    let hello: unknown;
    window.addEventListener("message", ({ source, data }) => {
      if (source !== frame.contentWindow) return;
      if (data.method === "ui/initialize") {
        hello = data.id;
        send({ id: hello, method: "ping" });
      } else if (data.id === hello) {
        send({ id: hello, result: { hostContext: {} } });
        hello = undefined;
      }
      if (data.method === "ui/notifications/initialized") {
        if (hello !== undefined) return fail(new Error("the view opened without answering the host's ping"));
        for (const input of inputs) send({ method: "ui/notifications/tool-input", params: { arguments: input } });
        // Wait for the view to process the input before checking what it drew.
        send({ id: "settled", method: "ping" });
      }
      if (data.id === "settled") done();
    });
    frame.srcdoc = view;
    document.body.append(frame);
  }), { view, inputs });
  return page;
}

test("tableapp view: an escaped pipe stays in its cell and the row keeps its last value", async () => {
  const page = await shown({ markdown: "| Pattern | Use |\n| --- | --- |\n| a\\|b | z |\nc\\|d | y\\|" });
  try {
    const cells = page.frameLocator("iframe").locator("#tb td");
    await expect(cells).toHaveText(["a|b", "z", "c|d", "y|"]);
  } finally {
    await page.close();
  }
}, 30_000);

test("tableapp view: a column of numbers and text sorts the same way from any row order", async () => {
  for (const values of [["15x", "$10", "2", ""], ["2", "", "15x", "$10"], ["$10", "15x", "", "2"]]) {
    const page = await shown({ markdown: ["| Size |", "| --- |", ...values.map(value => `| ${value} |`)].join("\n") });
    try {
      const view = page.frameLocator("iframe");
      await view.locator("th").click();
      await expect(view.locator("#tb td")).toHaveText(["", "2", "$10", "15x"]);
      await view.locator("th").click();
      await expect(view.locator("#tb td")).toHaveText(["15x", "$10", "2", ""]);
    } finally {
      await page.close();
    }
  }
}, 30_000);

test("tableapp view: input that is no table replaces the last table, its title and its filter", async () => {
  const good = "| A | B |\n| :-- | --: |\n| 1 | 2 |";
  for (const bad of ["no table", "| A | B |\n|---||\n| 1 | 2 |", "| A | B |\n|---|\n| 1 | 2 |"]) {
    const page = await shown({ markdown: good, title: "Sizes" }, { markdown: bad });
    try {
      const view = page.frameLocator("iframe");
      await expect(view.locator("#empty")).toHaveText("Input is not a Markdown pipe table.");
      for (const gone of ["#title", "#filter", "#tbl"]) await expect(view.locator(gone)).toBeHidden();
    } finally {
      await page.close();
    }
  }
}, 30_000);
