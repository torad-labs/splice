// An agent's acts on the person's console (pilot.js), through a real page and a stub daemon that hands it orders. The
// answer of an act that leaves the page reaches the daemon before the page goes, and a ref to one of several controls that
// read alike is never answered with another of them.
import { afterAll, beforeAll, expect as bunExpect, test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { launch, served, stub } from "./deck-stub.ts";

interface Said { id: string; ok: boolean; text?: string; error?: string; elements?: { ref: string; name: string }[] }

let browser: Browser;
beforeAll(async () => { browser = await launch(); }, 30_000);
afterAll(async () => { await browser?.close(); });

/** Activity with a pilot: order() hands the page one order and resolves to what it answered. */
async function piloted() {
  const orders: Record<string, unknown>[] = [];
  const s = stub({
    ...served(),
    // a page that has gone takes no order
    "/api/console/pilot/next": async (_url: URL, _body: unknown, req: Request) => {
      await Bun.sleep(50);
      return (req.signal.aborted ? undefined : orders.shift()) ?? new Response(null, { status: 204 });
    },
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  await page.goto(`${s.url}/activity.html`);
  let sent = 0;
  const order = async (action: string, ...words: string[]): Promise<Said> => {
    const id = `o${++sent}`;
    const answered = () => s.calls.find((c) => c.path === "/api/console/pilot/answer" && (c.body as Said).id === id)?.body as Said | undefined;
    orders.push({ id, action, words });
    await expect.poll(answered, { timeout: 15_000 }).toBeTruthy();
    return answered()!;
  };
  return { page, order, async close() { await page.close(); s.stop(); } };
}

test("a tap on a link to another page, and going back, answer before the page goes", async () => {
  const { page, order, close } = await piloted();
  try {
    const tapped = await order("tap", "Server");
    bunExpect(tapped).toMatchObject({ ok: true });
    bunExpect(tapped.text).toContain("Opening Server");
    await expect(page).toHaveURL(/\/server\.html$/);
    bunExpect(await order("goto", "back")).toMatchObject({ ok: true });
    await expect(page).toHaveURL(/\/activity\.html$/);
  } finally {
    await close();
  }
}, 60_000);

test("when one of two controls that read alike is gone, a ref to it presses neither", async () => {
  const { page, order, close } = await piloted();
  try {
    await page.evaluate(() => {
      for (const id of ["one", "two"]) {
        const b = document.createElement("button");
        b.id = id;
        b.textContent = "Remove the row";
        b.onclick = () => { document.title = `pressed ${id}`; };
        document.querySelector("main.field .centre")!.append(b);
      }
    });
    const seen = (await order("snapshot")).elements!.filter((e) => e.name === "Remove the row");
    bunExpect(seen).toHaveLength(2);
    await page.locator("#two").evaluate((el) => el.remove());
    bunExpect(await order("tap", seen[1]!.ref)).toMatchObject({ ok: false });
    await expect(page).not.toHaveTitle(/pressed/);
    bunExpect(await order("tap", seen[0]!.ref)).toMatchObject({ ok: true });
    await expect(page).toHaveTitle("pressed one");
  } finally {
    await close();
  }
}, 60_000);
