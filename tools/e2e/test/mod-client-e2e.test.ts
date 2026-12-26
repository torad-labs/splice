import { test } from "bun:test";
import { expect, type Browser } from "@playwright/test";
import { join } from "node:path";
import { launch } from "../../console/deck-stub.ts";
import { freePort } from "../../console-own/splice.ts";
import { consoleKey } from "../src/lib/console-key.ts";
import { connectReviews, showBoard } from "../src/lib/reviews-client.ts";
import { journey, unavailable } from "../src/matrix/journey-results.ts";
import { BASIC, ModRun } from "../src/mods/run.ts";
import { packagedArtifacts } from "./env-e2e-harness.ts";

test("M1: approve a rendered review, disable the Mod, then reconnect without replaying work", async () => {
  let browser: Browser;
  try {
    browser = await launch();
  } catch (error) {
    if (error instanceof Error && /executable doesn't exist|executable not found/i.test(error.message)) {
      unavailable("M1", "browser", "Chromium is not installed");
    }
    throw error;
  }
  try {
    await journey("M1", "browser", async () => {
      const run = new ModRun(await freePort());
      try {
        const { jarPath, shimFile, repoRoot } = packagedArtifacts();
        const root = run.home.root;
        run.env.SPLICE_LINUX_SYSTEM_ROOT = join(root, "system");
        run.env.SPLICE_MAC_APPLICATIONS_DIR = join(root, "Applications");
        run.env.JAVA_TOOL_OPTIONS = `-Dsplice.managedSettingsDir=${root}/etc/code -Dsplice.desktopManagedFile=${root}/etc/desktop.json`;
        await run.prepare(jarPath, shimFile);
        const started = await run.start();
        expect(started.pid).toBe(started.supervisor);
        const { daemon } = run;
        const rotate = await daemon.api("/api/mcp/access-key/rotate", { method: "POST", body: "{}" });
        expect(rotate.status).toBe(200);
        await rotate.body?.cancel();
        await run.command("mod", "install", join(repoRoot, "mods/example"));
        await run.running("reviews");

        const key = await consoleKey(daemon.url, daemon.key());
        const sessions = await browser.newPage({ storageState: {
          cookies: [], origins: [{ origin: daemon.url, localStorage: [{ name: "splice-console-access-key", value: key }] }],
        } });
        const host = await browser.newPage();
        const button = (name: string) => sessions.getByRole("button", { name, exact: true });
        const title = "Check the export";
        const review = (id: string, label: string, cwd?: string) =>
          run.client(id, ["review"], { cwd, interactive: true, env: { SPLICE_LABEL_REVIEW: label } });
        const sibling = "Keep the other project's review";
        const first = review("review-one", title);
        try {
          expect((await first.report).answers[0]?.text).toBe(BASIC);
          await sessions.goto(daemon.url + "/sessions.html");
          await expect(button("Approve")).toBeVisible({ timeout: 15_000 });
          await button("Review queue").click();
          const sheet = sessions.getByRole("dialog");
          await expect(sheet.frameLocator("iframe").getByRole("listitem")).toHaveText(title);
          await button("Close").click();

          const reader = await connectReviews(run);
          await reader.refuseApproval("review-one");
          await showBoard(host, await reader.read(), [title]);
          await button("Approve").click();
          await expect(sheet).toContainText(title);
          await button("Confirm Approve").click();
          await expect(sheet).toContainText("Review review-one closed as approved.");
          await button("Close").click();
          await expect(button("Approve")).toBeHidden();
          await showBoard(host, await reader.read(), []);

          // Preserve an unresolved review: empty storage after re-enable must not pass as opt-out.
          const control = review("review-control", sibling, join(run.home.root, "other-project"));
          try {
            await control.report;
            await expect(sessions.getByRole("region", { name: "Mods" })).toContainText(sibling, { timeout: 15_000 });
            await showBoard(host, await reader.read(), [sibling]);
          } finally {
            await control.close();
          }
          await run.command("mod", "disable", "reviews");
          expect((await run.mod("reviews")).state).toBe("disabled");
          await expect(button("Review queue")).toBeHidden({ timeout: 15_000 });
          await reader.expectDisconnected();
        } finally {
          await first.close();
        }

        // A hidden page alone cannot show whether the hook still collected new work.
        const ignored = review("review-off", "Must not be queued");
        try {
          expect((await ignored.report).answers[0]?.text).toBe(BASIC);
        } finally {
          await ignored.close();
        }
        await run.command("mod", "enable", "reviews");
        await run.running("reviews");
        await sessions.reload();
        await expect(button("Review queue")).toBeVisible({ timeout: 15_000 });
        const reconnected = await connectReviews(run);
        await showBoard(host, await reconnected.read(), [sibling]);
        await run.stop();
      } finally {
        await run.cleanup();
      }
    });
  } finally {
    await browser.close();
  }
}, 180_000);
