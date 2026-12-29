// What the tests that read the console's pages without a stub daemon's rows share: a server of the console folder that
// answers every read of the daemon empty, and Chromium. Each test file has its own of both. (deck-stub.ts is the other
// one: a stub daemon that answers with rows and records every call.)
import { afterAll, beforeAll } from "bun:test";
import type { Browser, BrowserContextOptions } from "@playwright/test";
import { existsSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../gate/src/lib/repo.ts";
import { launchBrowser } from "../lib/browser.ts";

const CONSOLE = join(layout().repoRoot, "app/src/main/resources/console");

/** Every page of the console, listed from its folder, so a page added later is covered the day it lands. */
export const pages = readdirSync(CONSOLE).filter((name) => name.endsWith(".html")).sort();

/** Serves the console folder and launches Chromium for the test file that calls it, and stops both after its last test.
 *  [answer] comes first: what it answers is sent, and what it leaves is a file of the console or an empty /api/ reply. */
export function servePages(answer: (req: Request, url: URL) => Response | undefined | Promise<Response | undefined> = () => undefined) {
  const server = Bun.serve({
    port: 0,
    async fetch(req) {
      const url = new URL(req.url), path = url.pathname;
      const own = await answer(req, url);
      if (own) return own;
      if (path.startsWith("/api/")) return Response.json({});
      const file = join(CONSOLE, path.slice(1));
      return path !== "/" && existsSync(file) && file.startsWith(CONSOLE) ? new Response(Bun.file(file)) : new Response("no", { status: 404 });
    },
  });
  let browser: Browser;
  beforeAll(async () => {
    browser = await launchBrowser();
  }, 30_000);
  afterAll(async () => {
    await browser?.close();
    server.stop(true);
  });
  return {
    url: `http://127.0.0.1:${server.port}`,
    newPage: (options: BrowserContextOptions) => browser.newPage(options),
    newContext: (options: BrowserContextOptions) => browser.newContext(options),
  };
}
