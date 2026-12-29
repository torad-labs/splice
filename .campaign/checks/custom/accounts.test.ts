// cp-accounts: the console's accounts page shows a provider on command auth beside the others: its name, whether it is
// served, and a Sign in. Sign in opens a dialog that runs the provider's login_command, shows the address the command
// printed while it waits, and says how it ended; signed in, the provider is served. Through the real page served by a
// real daemon, in a real browser. (`/login` on the door opens this page: docs/specs/door-default.md, decision 5.) How it
// looks is judged from captures.

import { afterAll, beforeAll, describe, expect as bunExpect, setDefaultTimeout, test } from "bun:test";
import { chromium, expect, type Browser, type Locator, type Page } from "@playwright/test";
import { Splice, freePort } from "../server/lib/harness.ts";
import { Gateway, TeamCli, acme, withCli } from "./lib/team.ts";

setDefaultTimeout(180_000);

const SSO = "https://sso.acme.example/device?user_code=WXYZ-1234";

let cli: TeamCli;
let gw: Gateway;
let s: Splice;
let browser: Browser;
let page: Page;

/** The accounts page of `on`. */
async function accounts(on: Splice): Promise<Page> {
  const p = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await p.addInitScript((k) => localStorage.setItem("splice-console-access-key", k), on.mgmtKey());
  await p.goto(`http://127.0.0.1:${on.controlPort}/accounts.html`);
  return p;
}

/** The provider's part of the page: what it serves, its logins, and its Sign in. */
const provider = (p: Page): Locator => p.getByRole("complementary", { name: "Other providers" });

/** Sign in, pressed on the provider and then in the dialog it opens, which is returned. */
async function signIn(p: Page): Promise<Locator> {
  await provider(p).getByRole("button", { name: "Sign in to Acme" }).click({ timeout: 30_000 });
  const dialog = p.getByRole("dialog", { name: "Account" });
  await dialog.getByRole("button", { name: "Sign in", exact: true }).click();
  return dialog;
}

beforeAll(async () => {
  cli = new TeamCli();
  gw = new Gateway(cli).start();
  s = await Splice.boot(acme({ url: gw.url, port: await freePort(), cli }), withCli(cli));
  browser = await chromium.launch({ executablePath: process.env.SCREEN_REVIEW_BROWSER || undefined, args: ["--no-sandbox"] });
  page = await accounts(s);
}, 300_000);

afterAll(async () => {
  await browser?.close();
  await s?.dispose();
  gw?.stop();
  cli?.dispose();
});

describe("cp-accounts", () => {
  test("the provider is on the page, not served, with a Sign in", async () => {
    await expect(provider(page)).toContainText("Acme", { timeout: 30_000 });
    await expect(provider(page)).toContainText("Not served");
    await expect(provider(page).getByRole("button", { name: "Sign in to Acme" })).toBeVisible();
  });

  test("Sign in runs the login command, shows the address it printed, and the account is served", async () => {
    cli.loginTakes(4);
    const dialog = await signIn(page);
    await expect(page.locator(`a[href="${SSO}"]`).first()).toBeVisible({ timeout: 20_000 });
    await expect(dialog).toContainText("Signed in", { timeout: 30_000 });
    await page.reload();
    await expect(provider(page)).toContainText("1 model served", { timeout: 30_000 });
    bunExpect(cli.signedIn()).toBe(true);
    const auth = (await (await s.api("/api/auth")).json()) as Record<string, { expires_at?: string }>;
    bunExpect(Date.parse(auth.acme?.expires_at ?? "")).toBeGreaterThan(Date.now());
  });

  test("a failed sign-in says so, and leaves the provider signed out", async () => {
    // a key splice holds from before is forgotten only when the provider refuses it, so this is a splice that never
    // signed in
    const fresh = new TeamCli();
    fresh.loginFails(true);
    const own = await Splice.boot(acme({ url: gw.url, port: await freePort(), cli: fresh }), withCli(fresh));
    try {
      const p = await accounts(own);
      const dialog = await signIn(p);
      await expect(dialog).toContainText("Not completed", { timeout: 30_000 });
      await p.reload();
      await expect(provider(p)).toContainText("Not served", { timeout: 30_000 });
      const auth = (await (await own.api("/api/auth")).json()) as Record<string, { present: boolean }>;
      bunExpect(auth.acme?.present).toBe(false);
    } finally {
      await own.dispose();
      fresh.dispose();
    }
  });
});
