// What the checks of the console's Settings page share: the version the stub daemon says is installed, its answers on
// the routes a check does not script, and the browser.

import { afterAll, beforeAll } from "bun:test";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { chromium, type Browser } from "@playwright/test";
import { ROOT } from "./harness.ts";

const consoleDir = join(ROOT, "app/src/main/resources/console");

export const UPGRADE = {
  installed: "0.4.0",
  latest: null,
  latest_unavailable_reason: "not checked",
  rollback_target: null,
  rollback_unavailable_reason: null,
  checked_at_epoch_millis: null,
} as const;

/** The answer on a path the check scripts none for: no models, config or turns, an empty object on any other route of
 *  the API, else the console's own file. */
export function unscripted(path: string): Response {
  if (path === "/api/models") return Response.json({ heads: [] });
  if (path === "/api/config") return Response.json({ layers: {} });
  if (path === "/api/perf/turns") return Response.json({ heads: [] });
  if (path.startsWith("/api/")) return Response.json({});
  const file = join(consoleDir, path === "/" ? "settings.html" : path.slice(1));
  return existsSync(file) && file.startsWith(consoleDir) ? new Response(Bun.file(file)) : new Response("no", { status: 404 });
}

/** Starts a browser before the calling file's tests, and after them closes it and stops their stub daemon `server`.
 *  Answers how a test reaches the browser. */
export function browserBeside(server: ReturnType<typeof Bun.serve>): () => Browser {
  let browser: Browser;
  beforeAll(async () => {
    browser = await chromium.launch({
      executablePath: process.env.SCREEN_REVIEW_BROWSER || undefined,
      args: ["--no-sandbox", "--disable-background-networking"],
    });
  }, 60_000);
  afterAll(async () => {
    await browser?.close();
    server.stop(true);
  });
  return () => browser;
}
