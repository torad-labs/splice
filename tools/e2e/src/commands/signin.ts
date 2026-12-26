// Chromium signs in against the packaged jar and loopback providers. Addition and removal
// run in separate installations so failure of one cannot hide the other.
import type { Browser, BrowserContext, BrowserType, Locator, Page, Route } from "@playwright/test";
import { spawn } from "node:child_process";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { join, resolve } from "node:path";
import { stopChild } from "../../fixtures/owned-nohup.ts";
import { recordHandledError } from "../../../gate/src/lib/handled-error.ts";
import { layout } from "../../../gate/src/lib/repo.ts";
import { daemonEnv, sanitizedHostEnv } from "../daemon-env.ts";
import { consoleKey } from "../lib/console-key.ts";
import { DaemonStartError, waitForDaemonHealth, withDaemonHome } from "../lib/private-daemon.ts";
import { journey, journeyJar, ownsJourney, unavailable } from "../matrix/journey-results.ts";
import {
  formatFailure,
  PAGE_CLOSED,
  readRegistryKinds,
  type KindReport,
  type Report,
  type Step,
} from "../lib/signin-registry.ts";
import { PROFILES, startStandIn, type FixtureLogin, type ProviderProfile, type StandInServer } from "../lib/signin-standin.ts";

export const usage =
  "signin [--kind <kind>] [--jar <path>] [--json <file>]   verify every provider's sign-in end to end against stand-in servers";

/** The ports this run gave out. Kinds run side by side, and a port let go for a daemon stays free until it binds. */
const givenPorts = new Set<number>();

// Each socket is held until both numbers are new to this run. The JVM binds for itself; verify its
// identity before sending any authority, even if someone else raced that bind.
function daemonPorts(): [number, number] {
  const held: ReturnType<typeof Bun.serve>[] = [];
  const pick = (): number => {
    const socket = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: () => new Response(null) });
    held.push(socket);
    if (givenPorts.has(socket.port!)) return pick();
    givenPorts.add(socket.port!);
    return socket.port!;
  };
  try {
    return [pick(), pick()];
  } finally {
    for (const socket of held) socket.stop(true);
  }
}

class CheckFailure extends Error {}

// Never forward a library error: Playwright includes launch environments, locators, authorization
// URLs and request details in diagnostics. Its operation name is enough to locate a failed wait.
function safeFailure(error: unknown): string {
  if (error instanceof CheckFailure || error instanceof DaemonStartError) return error.message;
  const action = error instanceof Error
    ? /^(?:locator|page|browserType|browserContext)\.[a-zA-Z]+(?=:)/.exec(error.message)?.[0]
    : undefined;
  return action ? `${action} failed` : "fixture or browser action failed";
}

function requireCheck(ok: unknown, reason: string): asserts ok {
  if (!ok) throw new CheckFailure(reason);
}

interface PrivateDaemon {
  home: string;
  stateDir: string;
  url: string;
  doorKey: string;
  binDir: string;
  env: Record<string, string>;
  java: string[];
  management(): string;
  restart(mode: "requested" | "fixture", seed?: () => void): Promise<void>;
}

function buildTopologyToml(profile: ProviderProfile, controlPort: number, headPort: number, baseUrl: string): string {
  const provider = profile.providerKey;
  const dialect = profile.dialect;
  return [
    "[daemon]",
    `control_port = ${controlPort}`,
    "auto_update = false",
    "",
    `[providers.${provider}]`,
    `dialect = "${dialect}"`,
    `base_url = "${baseUrl}"`,
    `auth = { kind = "${profile.kind}" }`,
    "",
    `[[providers.${provider}.models]]`,
    `id = "${profile.modelId}"`,
    `label = "${profile.modelId}"`,
    "context_window = 200000",
    "",
    `[heads.${profile.head}]`,
    `provider = "${provider}"`,
    `port = ${headPort}`,
    `discovery_prefix = "claude-${provider}--"`,
    `pinned_model = "${profile.modelId}"`,
    "",
  ].join("\n");
}

function installStandInClaude(binDir: string, profile: ProviderProfile): void {
  const script = join(binDir, "claude");
  const page = `${profile.providerPage}?code=true&client_id=synthetic-client&response_type=code&state=synthetic-state`;
  writeFileSync(
    script,
    [
      "#!/bin/sh",
      "set -eu",
      'MODE=$(cat "$HOME/bin/claude-mode")',
      'if [ "$MODE" = "unnamed" ]; then echo "cannot start auth"; exit 1; fi',
      'echo "Opening your browser to sign in."',
      `echo "If the browser didn't open, visit: ${page}"`,
      "printf 'Paste code here if prompted > '",
      "IFS= read -r code || exit 1",
      'if [ "$MODE" = "refuse" ]; then echo "Login failed: synthetic provider refused authorization"; exit 1; fi',
      'if [ "$MODE" = "expire" ]; then echo "Login failed: authorization code expired"; exit 1; fi',
      'TOKEN=$(cat "$HOME/bin/claude-token")',
      'EMAIL=$(cat "$HOME/bin/claude-email")',
      'UUID=$(cat "$HOME/bin/claude-uuid")',
      'mkdir -p "${CLAUDE_CONFIG_DIR:?}"',
      'printf \'{"claudeAiOauth":{"accessToken":"%s","refreshToken":"ref-%s","expiresAt":4102444800000}}\' "$TOKEN" "$TOKEN" > "${CLAUDE_CONFIG_DIR:?}/.credentials.json"',
      'printf \'{"oauthAccount":{"accountUuid":"%s","emailAddress":"%s"}}\' "$UUID" "$EMAIL" > "${CLAUDE_CONFIG_DIR:?}/.claude.json"',
      'echo "Logged in"',
      "exit 0",
      "",
    ].join("\n"),
  );
  chmodSync(script, 0o755);
  writeFileSync(join(binDir, "claude-mode"), "approve");
}

async function withSignInDaemon<T>(
  jar: string, profile: ProviderProfile, standIn: StandInServer, run: (daemon: PrivateDaemon) => Promise<T>,
): Promise<T> {
  return withDaemonHome(`splice-signin-e2e-${profile.kind}-`, async ({ home, start }) => {
    const stateDir = join(home, ".splice/state");
    const configDir = join(home, ".config/splice");
    const binDir = join(home, "bin");
    for (const dir of [stateDir, configDir, binDir]) mkdirSync(dir, { recursive: true });
    const configPath = join(configDir, "splice.toml");
    const doorKey = `splice-terminal-${randomBytes(32).toString("hex")}`;
    writeFileSync(join(stateDir, "terminal-key"), doorKey + "\n", { mode: 0o600 });

    if (profile.kind === "client") installStandInClaude(binDir, profile);
    // The CLI can open a link or print it. Keep only its public page, never query/fragment data.
    for (const name of ["capture-browser", "xdg-open", "open"]) {
      writeFileSync(join(binDir, name),
        '#!/bin/sh\nprintf "%s\\n" "${1%%[?#]*}" >> "$HOME/browser-page"\n', { mode: 0o755 });
    }
    // Some ancillary vendor probes (notably Grok billing) have no loopback override.
    const hosts = join(home, "hosts");
    writeFileSync(hosts, "127.0.0.1 localhost\n");
    // These private CLI and daemon generations live for only a few seconds each.
    const startup = process.env.GITHUB_EVENT_NAME === "pull_request" ? ["-XX:TieredStopAtLevel=1"] : [];
    const java = [Bun.which("java")!, ...startup, `-Duser.home=${home}`, `-Djdk.net.hosts.file=${hosts}`, "-jar", jar];
    const env = daemonEnv({
      HOME: home,
      XDG_CONFIG_HOME: join(home, ".config"),
      XDG_STATE_HOME: join(home, ".local/state"),
      SPLICE_CONFIG: configPath,
      SPLICE_STATE_DIR: stateDir,
      SPLICE_NO_AUTO_UPDATE: "1",
      BROWSER: join(binDir, "capture-browser"),
      PATH: `${binDir}:/usr/bin:/bin`,
      ...standIn.envOverrides(),
    });
    const [controlPort, headPort] = daemonPorts();
    writeFileSync(configPath, buildTopologyToml(profile, controlPort, headPort, standIn.baseUrl));
    // This fixture is the supervisor. Have Add drain this child instead of arming a detached
    // successor, then bring up the next owned generation only after the Console says why.
    const launch = async () => {
      const child = start([...java, "daemon"], { ...env, INVOCATION_ID: randomBytes(16).toString("hex") });
      await waitForDaemonHealth(child, controlPort, 45_000);
      return child;
    };
    let proc = await launch();
    return run({
      home, stateDir, doorKey, binDir, env, java, url: `http://127.0.0.1:${controlPort}`,
      management: () => readFileSync(join(stateDir, "mgmt-key"), "utf8").trim(),
      async restart(mode, seed) {
        if (mode === "requested") {
          const exit = await Promise.race([proc.exited, Bun.sleep(30_000).then(() => null)]);
          requireCheck(exit === 0, "Add did not drain the supervised daemon cleanly");
        } else {
          await stopChild(proc);
        }
        seed?.();
        proc = await launch();
      },
    });
  });
}

function publicPage(url: string): string {
  const { origin, pathname } = new URL(url);
  return origin + pathname;
}

async function captureCliPage(daemon: PrivateDaemon, profile: ProviderProfile): Promise<string> {
  const logFile = join(daemon.home, "browser-page");
  const child = spawn(daemon.java[0]!, [...daemon.java.slice(1), "login", profile.head], {
    cwd: daemon.home, env: daemon.env, stdio: ["pipe", "pipe", "pipe"],
  });
  let out = "";
  const exited = new Promise<void>(resolveExit => {
    child.once("error", () => resolveExit());
    child.once("close", () => resolveExit());
  });
  try {
    child.stdout.on("data", b => { out += String(b); });
    child.stderr.on("data", b => { out += String(b); });
    const deadline = Date.now() + 25_000;
    while (Date.now() < deadline) {
      const opened = existsSync(logFile) ? readFileSync(logFile, "utf8").trim() : "";
      const link = opened || /https:\/\/[^\s"'<>]+/.exec(out)?.[0];
      if (link) return publicPage(link);
      if (child.exitCode !== null || child.signalCode !== null) break;
      await Bun.sleep(150);
    }
    throw new CheckFailure("CLI did not open or print a provider page");
  } finally {
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    await exited;
  }
}

async function cancelCliLogin(daemon: PrivateDaemon, head: string) {
  const headers = { Authorization: `Bearer ${daemon.management()}` };
  const res = await fetch(daemon.url + "/api/auth/logins", { headers, redirect: "error" });
  requireCheck(res.ok, "could not read pending CLI sign-ins");
  const { logins } = await res.json() as { logins: { id: string; head: string }[] };
  for (const login of logins.filter(item => item.head === head)) {
    const ended = await fetch(`${daemon.url}/api/auth/${head}/login/${encodeURIComponent(login.id)}`, {
      method: "DELETE", headers, redirect: "error",
    });
    requireCheck(ended.ok, "could not cancel CLI sign-in");
  }
}

async function occupyPort(port: number): Promise<() => Promise<void>> {
  return new Promise((resolveHold, rejectHold) => {
    const srv = createServer();
    srv.unref();
    srv.on("error", rejectHold);
    srv.listen(port, "127.0.0.1", () => {
      resolveHold(
        () =>
          new Promise<void>((done) => {
            srv.close(() => done());
          }),
      );
    });
  });
}

async function sendDoorTurn(
  daemon: PrivateDaemon,
  profile: ProviderProfile,
): Promise<string | null> {
  const res = await fetch(daemon.url + "/door/v1/messages", {
    method: "POST", redirect: "error",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${daemon.doorKey}`,
      "anthropic-version": "2023-06-01",
    },
    body: JSON.stringify({
      model: `claude-${profile.providerKey}--${profile.modelId}`,
      max_tokens: 64,
      stream: false,
      metadata: { user_id: JSON.stringify({ session_id: randomUUID() }) },
      messages: [{ role: "user", content: "say hello" }],
    }),
  });
  if (!res.ok) {
    await res.body?.cancel();
    return null;
  }
  const body = await res.json() as { content?: { type?: string; text?: string }[] };
  return (body.content ?? []).filter(b => b.type === "text").map(b => b.text).join("");
}

// A7 has its own B. Do not use Add, or even an artifact from A1, to arrange its starting pair.
function seedSibling(daemon: PrivateDaemon, profile: ProviderProfile, login: FixtureLogin) {
  const write = (dir: string, name: string, data: unknown) => {
    mkdirSync(dir, { recursive: true });
    writeFileSync(join(dir, name), JSON.stringify(data), { mode: 0o600, flag: "wx" });
  };
  if (profile.kind === "client") {
    const folder = join(daemon.stateDir, "claude-accounts", profile.head, "sibling");
    write(folder, ".splice-account.json", { added_at: Date.now() });
    write(folder, ".claude.json", { oauthAccount: { accountUuid: login.accountId, emailAddress: "b@synthetic.example" } });
    write(folder, ".credentials.json", { claudeAiOauth: {
      accessToken: login.accessToken, refreshToken: login.refreshToken, expiresAt: 4102444800000,
    } });
    return;
  }
  const tokens = { access_token: login.accessToken, refresh_token: login.refreshToken };
  const last_refresh = new Date().toISOString();
  const payload = {
    "chatgpt-oauth": { auth_mode: "chatgpt", tokens: { ...tokens, id_token: login.accessToken, account_id: login.accountId }, last_refresh },
    "grok-oauth": { tokens, expires: Date.now() + 3600_000, last_refresh },
    "kimi-oauth": { ...tokens, expires_at: Math.floor(Date.now() / 1000) + 3600, expires_in: 3600, token_type: "Bearer" },
    "muse-oauth": { access_token: login.accessToken, api_key: login.apiKey },
  }[profile.kind];
  requireCheck(payload, "no independent sibling fixture");
  const dir = join(daemon.home, ".config/splice/auth", profile.kind, profile.head + ".json");
  write(dir, "sibling.json", { ...payload, splice_auth_kind: profile.kind, splice_account_label: "sibling" });
}

interface Row {
  credential_present: boolean;
  primary: boolean;
  label: string | null;
  selector_key?: string;
  pinned_heads?: string[];
  display_name: string;
}

type Case = "A1" | "A7";

async function exercise(
  id: Case, daemon: PrivateDaemon, profile: ProviderProfile, standIn: StandInServer, browser: Browser, steps: Step[],
) {
  let context!: BrowserContext;
  // Only this Console, the intercepted provider and its fixed loopback callback may navigate.
  async function providerPage(route: Route) {
    const url = new URL(route.request().url());
    if (url.origin === daemon.url || publicPage(url.href) === profile.callbackUrl) return route.continue();
    if (publicPage(url.href) !== profile.providerPage) return route.abort();
    let body: string;
    if (profile.flow === "loopback") {
      if (url.searchParams.get("redirect_uri") !== profile.callbackUrl) return route.abort();
      const state = encodeURIComponent(url.searchParams.get("state") ?? "");
      body = `<a id="approve" href="${profile.callbackUrl}?code=synthetic-auth-code&amp;state=${state}">Approve</a>`;
    } else if (profile.flow === "device") {
      const code = url.searchParams.get("user_code");
      if (!code || code !== standIn.lastDeviceCode()?.userCode) return route.abort();
      body = `<p id="code">${code}</p>`;
    } else {
      body = '<code id="paste-code">synthetic-paste-code#synthetic-state</code>';
    }
    await route.fulfill({ status: 200, contentType: "text/html", body });
  }

  let key!: string;
  let page!: Page;
  // Everything the report may say is public Console text. Any credential, code or key this run holds
  // that turns up in it is a leak, and the run fails without repeating it.
  const secrets = new Set(["synthetic-auth-code", "synthetic-state", "synthetic-paste-code", daemon.doorKey]);
  function publicText(text: string): string {
    const held = [...secrets, daemon.management(), key].filter(Boolean);
    requireCheck(!held.some(secret => text.includes(secret)), "a Console sign-in sentence carried a credential");
    return text;
  }
  async function openAccounts() {
    key = await consoleKey(daemon.url, daemon.management());
    context = await browser.newContext({
      viewport: { width: 1440, height: 900 }, serviceWorkers: "block",
      storageState: { cookies: [], origins: [
        { origin: daemon.url, localStorage: [{ name: "splice-console-access-key", value: key }] },
      ] },
    });
    context.setDefaultTimeout(15_000);
    await context.route("**/*", providerPage);
    page = await context.newPage();
    await page.goto(daemon.url + "/accounts.html", { waitUntil: "domcontentloaded" });
  }
  async function restart(mode: "fixture" | "requested", seed?: () => void) {
    await context.close();
    await daemon.restart(mode, seed);
    await openAccounts();
  }
  async function roster(count: number, ...removals: Row[]) {
    const response = await page.request.get(daemon.url + "/api/accounts", {
      headers: { Authorization: `Bearer ${key}` }, maxRedirects: 0,
    });
    requireCheck(response.ok(), "Console could not read accounts");
    const { accounts } = await response.json() as { accounts: Row[] };
    for (const removed of removals) {
      if (removed.primary) {
        requireCheck(accounts.some(r => r.primary && r.credential_present === false),
          "primary sign out lost its empty slot");
      } else {
        requireCheck(!accounts.some(r => !r.selector_key && r.label === removed.label),
          "removed login remained as a signed-out slot");
      }
    }
    const owned = accounts.filter(r => r.credential_present);
    requireCheck(owned.length === count, `expected ${count} signed-in logins, found ${owned.length}`);
    return owned;
  }
  async function reload(count: number, ...removals: Row[]) {
    await page.reload({ waitUntil: "domcontentloaded" });
    const rows = await roster(count, ...removals);
    for (const row of rows) await lane(row).waitFor({ state: "visible" });
    return rows;
  }
  function lane(row: Row) {
    return page.locator(`.lane[data-id="lane:${profile.head}/${row.selector_key || row.label}"]`);
  }
  async function rename(row: Row) {
    await lane(row).locator('[data-act="menu"]').click();
    await page.getByRole("menuitem", { name: "Rename" }).click();
    const name = "Work Team 東京";
    await page.keyboard.insertText(name);
    const [response] = await Promise.all([
      page.waitForResponse(r => ["PATCH", "PUT"].includes(r.request().method()) && r.url().includes("/accounts/")),
      page.keyboard.press("Enter"),
    ]);
    requireCheck(response.ok(), "rename refused");
    const [saved] = await reload(1);
    requireCheck(saved?.display_name === name, "saved name not present on roster");
    await lane(saved).locator(".mark .nm", { hasText: name }).waitFor({ state: "visible" });
    return saved;
  }
  async function signOut(row: Row, remaining: number) {
    await lane(row).locator('[data-act="menu"]').click();
    const claude = profile.kind === "client";
    if (claude) await page.getByRole("menuitem", { name: "Remove from Splice" }).click();
    const remove = claude
      ? page.getByRole("button", { name: "Remove", exact: true })
      : page.getByRole("menuitem", { name: "Sign out" });
    const [response] = await Promise.all([
      page.waitForResponse(r => r.request().method() === "DELETE" && r.url().includes("/accounts/")),
      remove.click(),
    ]);
    requireCheck(response.ok(), "sign out refused");
    // A labeled OAuth slot belongs to the running pool until rediscovery. Its credential
    // must disappear immediately; its label must disappear from the next generation, too.
    return row.primary || profile.kind === "client" ? reload(remaining, row) : reload(remaining);
  }

  function mint(seed: string) {
    const login = standIn.mintNext(seed);
    for (const secret of [login.accessToken, login.refreshToken, login.apiKey]) secrets.add(secret);
    if (profile.kind === "client") {
      writeFileSync(join(daemon.binDir, "claude-token"), login.accessToken);
      writeFileSync(join(daemon.binDir, "claude-email"), seed + "@synthetic.example");
      writeFileSync(join(daemon.binDir, "claude-uuid"), login.accountId);
    }
    return login;
  }
  async function glass(topLevel = false) {
    if (topLevel || profile.kind === "client") {
      await page.locator("#addBtn").click();
    } else {
      await page.locator(`.rail-r [data-add="${profile.providerKey}"]`).click();
    }
    const dialog = page.locator(".lens:not([hidden])").first();
    await dialog.waitFor({ state: "visible" });
    if (await dialog.locator(".add-pick").count()) {
      await dialog.locator(`[data-act="add-pick"][data-key="${profile.providerKey}"]`).click();
    }
    return dialog;
  }
  async function begin(dialog: Locator) {
    const [tab] = await Promise.all([
      context.waitForEvent("page"),
      dialog.getByRole("button", { name: /^(Sign in|Try again)$/i }).click(),
    ]);
    return tab;
  }
  async function openProvider(dialog: Locator) {
    const tab = await begin(dialog);
    await tab.waitForURL(url => publicPage(url.href) === profile.providerPage, { waitUntil: "domcontentloaded" });
    if (profile.flow === "device") {
      const pageCode = (await tab.locator("#code").innerText()).trim();
      const link = await dialog.locator("a[target='_blank']").getAttribute("href");
      requireCheck(link && pageCode && new URL(link).searchParams.get("user_code") === pageCode,
        "device code on the Console link and provider page differ");
    }
    return tab;
  }
  async function approve(tab: Page, dialog: Locator) {
    if (profile.flow === "loopback") {
      await tab.locator("#approve").click();
    } else if (profile.flow === "device") {
      standIn.approveDevice((await tab.locator("#code").innerText()).trim());
    } else {
      await dialog.locator("input.lr-in").fill(await tab.locator("#paste-code").innerText());
      await dialog.getByRole("button", { name: /Send code/i }).click();
    }
  }
  async function complete(tab: Page, dialog: Locator, adding = false) {
    let reloaded = false;
    page.once("framenavigated", () => { reloaded = true; });
    await approve(tab, dialog);
    const word = dialog.locator(".sign-word, .lr-sub").filter({ hasText: /^(Signed in|Restarting splice)/i }).first();
    await word.waitFor({ state: "visible", timeout: 25_000 });
    const card = publicText((await word.innerText()).trim());
    requireCheck(!reloaded, "page reloaded before sign-in feedback");
    await tab.close();
    if (adding && card === "Restarting splice to use this login") {
      await restart("requested");
      return { label: null, card };
    }
    const matched = /^Signed in(?: as ([a-zA-Z0-9_-]+))?$/i.exec(card);
    requireCheck(matched, "missing signed-in feedback");
    // A head's first login carries no label, and the Console then says just "Signed in".
    return { label: matched[1] ?? null, card };
  }

  const token = (login: FixtureLogin) => profile.kind === "muse-oauth" ? login.apiKey : login.accessToken;
  async function turn(login?: FixtureLogin) {
    standIn.clearSeenCredentials();
    const reply = "verified-turn-" + randomUUID();
    standIn.setExpectedReply(reply);
    const actual = await sendDoorTurn(daemon, profile);
    const seen = standIn.seenCredentials();
    if (login) {
      requireCheck(actual === reply, "door did not return the fixture reply");
      requireCheck(seen.length && seen.every(value => value === token(login)), "turn used the wrong credential");
    } else {
      requireCheck(actual === null && !seen.length, "a turn reached inference after final sign out");
    }
    return reply;
  }
  async function select(row: Row, login: FixtureLogin) {
    const [response] = await Promise.all([
      page.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/switch")),
      lane(row).getByRole("button", { name: "Use now" }).click(),
    ]);
    requireCheck(response.ok(), "Use now refused");
    const saved = (await reload(2)).find(r => r.label === row.label);
    requireCheck(saved?.pinned_heads?.includes(profile.head), "Use now did not pin this login");
    await turn(login);
  }

  await openAccounts();
  await roster(0);
  const first = mint("first");
  const cli = id === "A7" ? await captureCliPage(daemon, profile) : null;
  if (cli) await cancelCliLogin(daemon, profile.head);
  const firstGlass = await glass(id === "A1");
  const firstTab = await openProvider(firstGlass);
  const opened = publicPage(firstTab.url());
  requireCheck(!cli || cli === opened, "CLI and Console opened different provider pages");
  steps[0] = { ...steps[0]!, ok: true, said: "ok", seen: {
    console_tab: opened, provider_page: profile.providerPage, cli_page: cli,
    ...(profile.flow === "device" ? { card_code: "matched", page_code: "matched" } : {}),
  } };
  const landed = await complete(firstTab, firstGlass);
  const [original] = await reload(1);
  requireCheck(original, "first sign-in has no usable login");
  if (id === "A1") {
    steps[1] = { ...steps[1]!, ok: true, said: "ok", seen: { first_login: true } };
    await turn(first);
    steps[1]!.ok = false;
    const second = mint("second");
    requireCheck(token(first) !== token(second), "fixture did not issue distinct credentials");
    const add = await glass();
    const added = await complete(await openProvider(add), add, true);
    const pair = await reload(2);
    const a = pair.find(row => profile.kind === "client" ? row.label === original.label : row.primary);
    const b = pair.find(row => row !== a);
    requireCheck(a && b && a.label !== b.label, "Add replaced the first login");
    steps[1] = { ...steps[1]!, ok: true, said: "ok", seen: { added: true } };
    // The serving lane has no Use now button. Start with the other one, then switch back.
    const useB = await lane(b).locator('[data-act="use"]').count();
    if (useB) {
      await select(b, second);
      await select(a, first);
    } else {
      await select(a, first);
      await select(b, second);
    }
    steps[2] = { ...steps[2]!, ok: true, said: "ok", seen: {
      both_routed: true, restarted: added.label === null,
    } };
    return;
  }

  // Seed B without exercising Add. Pin B before removing it so stale routing is observable.
  const seeded = mint("seeded");
  await restart("fixture", () => seedSibling(daemon, profile, seeded));
  const pair = await reload(2);
  const sibling = pair.find(row => row.label === "sibling");
  requireCheck(sibling, "seeded sibling missing from the roster");
  steps[1] = { ...steps[1]!, ok: true, said: "ok", seen: { ...landed, reloaded: false } };
  if (await lane(sibling).locator('[data-act="use"]').count()) {
    await select(sibling, seeded);
  } else {
    await turn(seeded);
  }
  const [remaining] = await signOut(sibling, 1);
  requireCheck(remaining && remaining.label !== "sibling", "wrong account removed");
  await turn(first);
  await signOut(await rename(remaining), 0);
  await turn();
  steps[1]!.ok = false;
  await restart("fixture");
  await roster(0, remaining, sibling);
  const second = mint("second");
  requireCheck(token(first) !== token(second) && token(seeded) !== token(second),
    "replacement must not reuse either removed credential");
  const again = await glass();
  const replacement = await complete(await openProvider(again), again);
  const [active] = await reload(1);
  requireCheck(active, "replacement login missing");
  steps[1] = { ...steps[1]!, ok: true, said: "ok", seen: {
    ...landed, reloaded: false, again_label: replacement.label, again_card: replacement.card,
  } };
  const reply = await turn(second);
  // Only role names, public page paths and verified fixture replies leave this process.
  steps[2] = { ...steps[2]!, ok: true, said: "ok", seen: {
    reply, expected_reply: reply, minted: "B", credential: "B", removed: "A", others: [],
  } };
  await signOut(active, 0);

  const failureGlass = await glass();
  const mode = (value: Parameters<StandInServer["setMode"]>[0]) => {
    standIn.setMode(value);
    if (profile.kind === "client") writeFileSync(join(daemon.binDir, "claude-mode"), value);
  };
  async function failure() {
    const word = publicText((await failureGlass.locator(".sign-word").innerText({ timeout: 25_000 })).trim());
    requireCheck(word && !/^Signed in/i.test(word), "failed login had no failure word");
    const reason = publicText((await failureGlass.locator(".sign-why").innerText()).trim());
    requireCheck(reason, "failed login had no explanation");
    await roster(0);
    // The Console's own word and sentence, as shown. The product never repeats a provider's response
    // (LoginIo.failed: only an authored diagnosis crosses into the Console), so the report judges them exactly.
    return { word, reason };
  }

  mode("refuse");
  const refused = await openProvider(failureGlass);
  await approve(refused, failureGlass);
  const refusal = await failure();
  await refused.close();

  mode("approve");
  const closed = await openProvider(failureGlass);
  await closed.close();
  await failureGlass.getByText(PAGE_CLOSED, { exact: true }).waitFor({ state: "visible" });
  const [cancelled] = await Promise.all([
    page.waitForResponse(r => r.request().method() === "DELETE" && r.url().includes("/login/")),
    failureGlass.getByRole("button", { name: "Cancel", exact: true }).click(),
  ]);
  const end = await cancelled.json() as { state?: string; failure_kind?: string };
  requireCheck(cancelled.ok() && end.state === "failed" && end.failure_kind === "cancelled",
    "pending login was not cancelled on the daemon");
  if (profile.flow === "device") standIn.approveDevice(standIn.lastDeviceCode()!.userCode);
  await roster(0);

  mode("expire");
  const expired = await openProvider(failureGlass);
  await approve(expired, failureGlass);
  const expiry = await failure();
  await expired.close();

  mode("unnamed");
  const release = profile.callbackUrl ? await occupyPort(Number(new URL(profile.callbackUrl).port)) : null;
  try {
    const blank = await begin(failureGlass);
    if (!blank.isClosed()) await blank.waitForEvent("close");
    const unnamed = await failure();
    await reload(0);
    steps[3] = { ...steps[3]!, ok: true, said: "ok", seen: {
      refused: refusal,
      page_closed: { card: PAGE_CLOSED, cancelled: true },
      expired: expiry,
      unnamed: { tab_closed: true, ...unnamed },
    } };
  } finally {
    await release?.();
  }
}

/** Whether Playwright's own Chromium starts here. A headless run can use a shell-only install, which only a launch finds. */
async function ownChromiumStarts(chromium: BrowserType): Promise<boolean> {
  try {
    await (await chromium.launch({ args: ["--no-sandbox"] })).close();
    return true;
  } catch (error) {
    recordHandledError("e2e.signin.chromium", error);
    return false;
  }
}

async function runKind(jar: string, profile: ProviderProfile): Promise<KindReport> {
  const { chromium } = await import("@playwright/test");
  const executablePath = process.env.SCREEN_REVIEW_BROWSER || undefined;
  const prerequisite = !existsSync(jar) ? "packaged jar" : !Bun.which("java") ? "Java"
    : !(executablePath ? existsSync(executablePath) : await ownChromiumStarts(chromium)) ? "Chromium" : null;
  const steps: Step[] = ["page-opens", "login-completes", "gateway-serves-turn", "failure-says-so"]
    .map((name, i) => ({ name, step: i + 1, ok: false, seen: {}, said: "not run" }));
  const occupied = structuredClone(steps).slice(0, 3);
  for (const id of ["A1", "A7"] as const) {
    const current = id === "A1" ? occupied : steps;
    const caseId = `${id}.${profile.kind}`;
    if (prerequisite) {
      unavailable(caseId, "browser", prerequisite);
      current[0]!.said = `missing ${prerequisite}`;
      continue;
    }
    try {
      await journey(caseId, "browser", async () => {
        const standIn = startStandIn(profile);
        try {
          await withSignInDaemon(jar, profile, standIn, async daemon => {
            const browser = await chromium.launch({
              executablePath, env: { ...sanitizedHostEnv(), HOME: daemon.home, PATH: "/usr/bin:/bin" },
              args: ["--no-sandbox", "--disable-background-networking"],
            });
            try {
              await exercise(id, daemon, profile, standIn, browser, current);
            } finally {
              await browser.close();
            }
          });
        } finally {
          standIn.stop();
        }
      }, profile.kind);
    } catch (error) {
      const failed = current.find(s => !s.ok) ?? current.at(-1)!;
      failed.ok = false;
      failed.said = caseId + ": " + safeFailure(error);
    }
  }
  const failure = occupied.find(s => !s.ok);
  if (failure) steps[failure.step - 1] = failure;
  else steps[2]!.seen.occupied = occupied[2]!.seen;
  return { kind: profile.kind, flow: profile.flow, head: profile.head, ok: steps.every(s => s.ok), steps };
}

export async function signin(argv: readonly string[]): Promise<number> {
  const { repoRoot } = layout();
  let kindFilter: string | undefined;
  let jarPath = join(repoRoot, "app/build/libs/app-all.jar");
  let jsonFile: string | undefined;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (arg === "--kind") {
      kindFilter = argv[++i];
      if (!kindFilter) {
        console.error("signin: --kind requires an auth kind");
        return 2;
      }
    } else if (arg === "--jar") {
      const v = argv[++i];
      if (!v) {
        console.error("signin: --jar requires a path");
        return 2;
      }
      jarPath = resolve(v);
    } else if (arg === "--json") {
      jsonFile = argv[++i];
      if (!jsonFile) {
        console.error("signin: --json requires an output path");
        return 2;
      }
    } else {
      console.error(`signin: unknown argument ${arg}`);
      return 2;
    }
  }

  const registry = readRegistryKinds(repoRoot);
  const missing = registry.filter((k) => !PROFILES[k]);
  const selected = kindFilter ? [kindFilter] : registry.filter(kind => ownsJourney("A1." + kind));
  if (kindFilter && !registry.includes(kindFilter)) {
    console.error(`signin: unknown auth kind "${kindFilter}" (known: ${registry.join(", ")})`);
    return 2;
  }

  jarPath = journeyJar(jarPath);
  const jarSha256 = createHash("sha256").update(readFileSync(jarPath)).digest("hex");
  async function check(kind: string): Promise<KindReport> {
    const profile = PROFILES[kind];
    if (!profile) {
      const step: Step = {
        step: 1,
        name: "missing-case",
        ok: false,
        said: `no sign-in check case registered for ${kind}`,
        seen: {},
      };
      console.error(formatFailure(kind, step));
      return { kind, flow: "unknown", head: kind, ok: false, steps: [step] };
    }
    const result = await runKind(jarPath, profile);
    if (result.ok) {
      console.log(`signin: PASS ${kind} (4 steps)`);
    } else {
      const firstFail = result.steps.find((s) => !s.ok) ?? result.steps[0]!;
      console.error(formatFailure(kind, firstFail));
    }
    return result;
  }

  // Each profile has its own home, daemon, browser and stand-in. Keep A1 and A7
  // sequential within it, and preserve registry order in the combined report.
  const width = process.env.GITHUB_EVENT_NAME === "pull_request" ? 3 : 1;
  const kinds: KindReport[] = [];
  for (let i = 0; i < selected.length; i += width) {
    kinds.push(...await Promise.all(selected.slice(i, i + width).map(check)));
  }
  const ok = missing.length === 0 && kinds.length > 0 && kinds.every((k) => k.ok);
  const report: Report = { ok, jar: jarPath, jarSha256, missing, kinds };
  if (jsonFile) {
    writeFileSync(jsonFile, JSON.stringify(report, null, 2) + "\n");
  }
  return ok ? 0 : 1;
}
