// A person's login runs out while they work. The packaged daemon serves every provider whose login it renews, against
// providers that behave as the real ones do: a token stops working when it ends, and a refresh token works once. So a
// renewal done twice, saved wrongly or left undone shows as it does to the person, as a turn that is not answered.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { randomBytes, randomUUID } from "node:crypto";
import { mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { daemonEnv } from "../src/daemon-env.ts";
import { waitForDaemonHealth, withDaemonHome } from "../src/lib/private-daemon.ts";
import { journeyJar } from "../src/matrix/journey-results.ts";
import { allocateFreePort } from "./env-e2e-harness.ts";

const START_MS = 60_000;
const TURN_MS = 30_000;
const HOUR_MS = 3_600_000;
const AT_ONCE = 8;

type Dialect = "openai-responses" | "anthropic-passthrough";

/** A provider's side: who is signed in, what it answers, and the login file its own program would have written. */
class Provider {
  access = "";
  refresh = "";
  /** Muse alone: the key a login is traded for. */
  key = "";
  /** What the login server says to a renewal: it works, is down, keeps it waiting, or has forgotten this person. */
  renewals: "work" | "are down" | "are refused" | "never end" = "work";
  /** Every login the login server turned down when asked to renew it. */
  readonly turnedDown: string[] = [];
  /** Muse alone: whether the plan is paid, whether it is asked too often, and how often it was asked for a key. */
  plan: "paid" | "ended" | "asked too often" = "paid";
  keysAsked = 0;
  /** What the page that says how much of the plan is used does, and how often it was asked. */
  usage: "answers" | "cannot be reached" | "asked too often" | "answers a date nobody can read" = "answers";
  usageAsked = 0;
  /** Claude alone: what the page that says whose login it is answers, and how often it was asked. */
  whose: "answers" | "refuses" | "fails" = "answers";
  whoseAsked = 0;
  private made = 0;
  private readonly server = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: (request) => this.answer(request) });
  readonly url = `http://127.0.0.1:${this.server.port}`;

  constructor(
    readonly name: string,
    readonly kind: string,
    readonly dialect: Dialect,
    private readonly envOf: (url: string) => Record<string, string>,
    private readonly fileOf: (login: Provider, endsAt: number) => object,
  ) {
    this.signIn();
  }

  /** The person signs in: tokens nobody had before. */
  signIn(): void {
    this.made += 1;
    this.access = this.name === "codex" ? jwt(`${this.name}-access-${this.made}`, Date.now() + HOUR_MS) : `${this.name}-access-${this.made}`;
    this.refresh = `${this.name}-refresh-${this.made}`;
    this.key = `${this.name}-key-${this.made}`;
  }

  /** The provider ends what it gave for turns, and keeps the login. */
  endToken(): void {
    if (this.name === "muse") this.key = "";
    else this.access = "";
  }

  env(): Record<string, string> {
    return this.envOf(this.url);
  }

  file(endsAt: number): string {
    // Codex's token says itself when it ends; the others' files say it for them.
    if (this.name === "codex" && this.access !== "") this.access = jwt(`codex-access-${this.made}`, endsAt);
    return JSON.stringify({ ...this.fileOf(this, endsAt), theirs: "kept" });
  }

  stop(): void {
    this.server.stop(true);
  }

  private async answer(request: Request): Promise<Response> {
    const { pathname } = new URL(request.url);
    const bearer = (request.headers.get("authorization") ?? "").replace(/^Bearer /i, "") || (request.headers.get("x-api-key") ?? "");
    if (pathname === "/renew-json") return this.renew(((await request.json()) as { refresh_token: string }).refresh_token);
    if (pathname === "/renew" || pathname === "/api/oauth/token") return this.renew(new URLSearchParams(await request.text()).get("refresh_token") ?? "");
    if (pathname === "/backend-api/wham/usage" || pathname === "/v1/usages") return this.used();
    if (pathname === "/whose") return this.owner(bearer);
    if (pathname === "/key") return this.trade(bearer);
    if (!/\/(?:responses|messages)$/.test(pathname)) return new Response("not found", { status: 404 });
    const works = this.name === "muse" ? this.key : this.access;
    if (works === "" || bearer !== works) {
      return Response.json({ type: "error", error: { type: "authentication_error", message: "token expired" } }, { status: 401 });
    }
    const asked = (await request.json()) as { stream?: boolean };
    return this.dialect === "openai-responses" ? responses(this.said()) : messages(this.said(), asked.stream !== false);
  }

  said(): string {
    return `${this.name} answered`;
  }

  private owner(bearer: string): Response {
    this.whoseAsked += 1;
    if (this.whose !== "answers" || bearer !== this.access) return new Response("no", { status: this.whose === "fails" ? 503 : 403 });
    return Response.json({ account: { uuid: "00000000-0000-0000-0000-000000000002", email: "proved@example.invalid" } });
  }

  private used(): Response {
    this.usageAsked += 1;
    if (this.usage === "cannot be reached") return Response.redirect("http://127.0.0.1:1/"); // where nothing listens
    if (this.usage === "asked too often") return new Response("slow down", { status: 429 });
    const unread = this.usage !== "answers";
    if (this.name === "codex") {
      return Response.json({ plan_type: "plus", rate_limit: { secondary_window: { used_percent: 37, limit_window_seconds: 604_800, reset_at: unread ? "soon" : 4_102_444_800 } } });
    }
    return Response.json({ usage: { limit: "100", remaining: "63", resetTime: unread ? "soon" : "2100-01-01T00:00:00Z" } });
  }

  private refusal(): Response | undefined {
    if (this.renewals === "are down") return new Response("bad gateway", { status: 502 });
    if (this.renewals === "are refused") return Response.json({ error: "invalid_grant" }, { status: 400 });
    return undefined;
  }

  private renew(refresh: string): Response | Promise<Response> {
    if (this.renewals === "never end") return new Promise(() => {});
    if (this.renewals === "are refused") this.turnedDown.push(refresh);
    const refused = this.refusal();
    if (refused) return refused;
    if (refresh !== this.refresh) return Response.json({ error: "invalid_grant" }, { status: 400 });
    this.signIn();
    return Response.json({ access_token: this.access, refresh_token: this.refresh, id_token: jwt("id", Date.now() + HOUR_MS), token_type: "Bearer", expires_in: 3600 });
  }

  private trade(access: string): Response {
    this.keysAsked += 1;
    if (this.plan === "asked too often") return new Response("slow down", { status: 429, headers: { "retry-after": "600" } });
    if (this.plan === "ended") return Response.json({ is_subs_active: false, require_payment: true, action_url: `https://www.meta.ai/plan/${this.access}?account=${this.access}` });
    if (this.renewals === "are down") return new Response("bad gateway", { status: 502 });
    if (this.renewals === "are refused") this.turnedDown.push(access);
    if (this.renewals === "are refused" || access !== this.access) return new Response(null, { status: 401 });
    this.made += 1;
    this.key = `muse-key-${this.made}`;
    return Response.json({ is_subs_active: true, require_payment: false, api_key: this.key });
  }
}

function jwt(id: string, endsAt: number): string {
  const part = (value: unknown): string => Buffer.from(JSON.stringify(value)).toString("base64url");
  const account = { chatgpt_account_id: "account", chatgpt_plan_type: "plus" };
  return `${part({ alg: "none" })}.${part({ jti: id, exp: Math.floor(endsAt / 1000), "https://api.openai.com/auth": account })}.sig`;
}

const events = (rows: readonly { type: string; [field: string]: unknown }[]): Response =>
  new Response(rows.map((row) => `event: ${row.type}\ndata: ${JSON.stringify(row)}\n\n`).join(""), {
    headers: { "content-type": "text/event-stream" },
  });

function responses(text: string): Response {
  const item = { id: "item", type: "message", role: "assistant", status: "completed", content: [{ type: "output_text", text }] };
  const usage = { input_tokens: 5, output_tokens: 2, total_tokens: 7 };
  return events([
    { type: "response.created", response: { id: "r", status: "in_progress" } },
    { type: "response.output_item.added", output_index: 0, item: { ...item, status: "in_progress", content: [] } },
    { type: "response.output_text.delta", output_index: 0, content_index: 0, delta: text },
    { type: "response.output_item.done", output_index: 0, item },
    { type: "response.completed", response: { id: "r", status: "completed", usage } },
  ]);
}

function messages(text: string, stream: boolean): Response {
  const message = { id: "m", type: "message", role: "assistant", model: "m", stop_sequence: null, usage: { input_tokens: 5, output_tokens: 2 } };
  if (!stream) return Response.json({ ...message, content: [{ type: "text", text }], stop_reason: "end_turn" });
  return events([
    { type: "message_start", message: { ...message, content: [], stop_reason: null } },
    { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } },
    { type: "content_block_delta", index: 0, delta: { type: "text_delta", text } },
    { type: "content_block_stop", index: 0 },
    { type: "message_delta", delta: { stop_reason: "end_turn", stop_sequence: null }, usage: { output_tokens: 2 } },
    { type: "message_stop" },
  ]);
}

/** Each provider by its name. Its server listens from the moment it is made, so a scenario makes only its own. */
const PROVIDERS: Readonly<Record<string, () => Provider>> = {
  codex: () => new Provider("codex", "chatgpt-oauth", "openai-responses", (url) => ({ CODEX_OAUTH_TOKEN_URL: `${url}/renew` }), (login, endsAt) => ({
    auth_mode: "chatgpt",
    tokens: { id_token: jwt("id", endsAt), access_token: login.access || jwt("ended", endsAt), refresh_token: login.refresh, account_id: "account" },
    last_refresh: new Date(endsAt - HOUR_MS).toISOString(),
  })),
  grok: () => new Provider("grok", "grok-oauth", "openai-responses", (url) => ({ GROK_OAUTH_TOKEN_URL: `${url}/renew` }), (login, endsAt) => ({
    tokens: { access_token: login.access || "ended", refresh_token: login.refresh },
    expires: endsAt,
    last_refresh: new Date(endsAt - HOUR_MS).toISOString(),
  })),
  kimi: () => new Provider("kimi", "kimi-oauth", "anthropic-passthrough", (url) => ({ KIMI_OAUTH_HOST: url }), (login, endsAt) => ({
    access_token: login.access || "ended",
    refresh_token: login.refresh,
    expires_at: Math.floor(endsAt / 1000),
    expires_in: 3600,
    token_type: "Bearer",
  })),
  // An added Claude account: its login is a folder of splice's own, not a file the config names.
  claude: () => new Provider("claude", "client", "anthropic-passthrough", (url) => ({ CLAUDE_OAUTH_TOKEN_URL: `${url}/renew-json`, CLAUDE_OAUTH_PROFILE_URL: `${url}/whose` }), (login, endsAt) => ({
    claudeAiOauth: { accessToken: login.access || "ended", refreshToken: login.refresh, expiresAt: endsAt, scopes: ["user:inference", "user:profile"], subscriptionType: "max" },
  })),
  muse: () => new Provider("muse", "muse-oauth", "openai-responses", (url) => ({ MUSE_OAUTH_KEY_URL: `${url}/key` }), (login) => ({
    access_token: login.access,
    api_key: login.key || "ended",
  })),
};

interface Answer {
  readonly status: number;
  readonly text: string;
}

interface Running {
  /** The usage the console shows for a provider; `open` is a person opening the page. */
  usage(provider: Provider, open?: "open"): Promise<unknown>;
  /** The Accounts page. */
  accounts(): Promise<string>;
  turn(provider: Provider): Promise<Answer>;
  file(provider: Provider): string;
  path(provider: Provider): string;
}

/** Runs the packaged daemon on these login files until `use` is done. */
async function withDaemon(all: readonly Provider[], endsAt: number, use: (daemon: Running) => Promise<void>): Promise<void> {
  const jar = journeyJar(join(layout().buildRoot, "app/build/libs/app-all.jar"));
  await withDaemonHome("splice-renewal-", async ({ home, start }) => {
    const control = await allocateFreePort();
    const claude = join(home, "state/claude-accounts/claude/two");
    const fileOf = (provider: Provider): string => provider.name === "claude" ? join(claude, ".credentials.json") : join(home, "logins", `${provider.name}.json`);
    mkdirSync(join(home, "logins"));
    mkdirSync(claude, { recursive: true, mode: 0o700 });
    writeFileSync(join(claude, ".claude.json"), JSON.stringify({ oauthAccount: { accountUuid: "00000000-0000-0000-0000-000000000002", emailAddress: "two@example.invalid" } }));
    const key = `splice-terminal-${randomBytes(32).toString("hex")}`;
    writeFileSync(join(home, "state/terminal-key"), `${key}\n`, { mode: 0o600 });
    const config = ["[daemon]", `control_port = ${control}`, "auto_update = false"];
    for (const provider of all) {
      const { name, kind, dialect, url } = provider;
      writeFileSync(fileOf(provider), provider.file(endsAt), { mode: 0o600 });
      config.push(
        `[providers.${name}]`, `dialect = "${dialect}"`, `base_url = "${url}"`, kind === "client" ? `auth = { kind = "client" }` : `auth = { kind = "${kind}", file = "${fileOf(provider)}" }`,
        `[[providers.${name}.models]]`, `id = "${name}-model"`, "context_window = 200000",
        `[heads.${name}]`, `provider = "${name}"`, `port = ${await allocateFreePort()}`, `pinned_model = "${name}-model"`, `discovery_prefix = "claude-${name}--"`,
      );
    }
    writeFileSync(join(home, "splice.toml"), `${config.join("\n")}\n`);
    // What asks a provider's real address finds nothing there.
    writeFileSync(join(home, "hosts"), "127.0.0.1 localhost\n");
    const env = daemonEnv({
      HOME: home, SPLICE_CONFIG: join(home, "splice.toml"), SPLICE_STATE_DIR: join(home, "state"), SPLICE_NO_AUTO_UPDATE: "1",
      ...Object.assign({}, ...all.map((provider) => provider.env())),
    });
    const child = start([Bun.which("java") ?? "java", "-XX:TieredStopAtLevel=1", `-Duser.home=${home}`, `-Djdk.net.hosts.file=${join(home, "hosts")}`, "-jar", jar, "daemon"], env);
    await waitForDaemonHealth(child, control, START_MS);
    await use({
      file: (provider) => readFileSync(fileOf(provider), "utf8"),
      path: fileOf,
      async accounts() {
        const manager = readFileSync(join(home, "state/mgmt-key"), "utf8").trim();
        return (await fetch(`http://127.0.0.1:${control}/api/accounts`, { headers: { authorization: `Bearer ${manager}` } })).text();
      },
      async usage(provider, open) {
        const manager = readFileSync(join(home, "state/mgmt-key"), "utf8").trim();
        const answer = await fetch(`http://127.0.0.1:${control}/api/usage${open ? "/probe" : ""}`, { method: open ? "POST" : "GET", headers: { authorization: `Bearer ${manager}` } });
        const { heads } = (await answer.json()) as { heads: { key: string }[] };
        return heads.find(({ key: name }) => name === provider.name);
      },
      async turn(provider) {
        const answer = await fetch(`http://127.0.0.1:${control}/door/v1/messages`, {
          method: "POST",
          headers: { "content-type": "application/json", "anthropic-version": "2023-06-01", authorization: `Bearer ${key}` },
          body: JSON.stringify({
            model: `claude-${provider.name}--${provider.name}-model`,
            max_tokens: 64,
            stream: false,
            metadata: { user_id: JSON.stringify({ session_id: randomUUID() }) },
            messages: [{ role: "user", content: "hello" }],
          }),
          signal: AbortSignal.timeout(TURN_MS),
        });
        return { status: answer.status, text: await answer.text() };
      },
    });
  });
}

/** One daemon for every provider at once, as a person runs it; each provider's test uses its own part of it. */
function scenario(what: string, endsAt: () => number, before: (provider: Provider) => void, check: (provider: Provider, daemon: Running) => Promise<void>, only: readonly string[] = []): void {
  describe(what, () => {
    const names = Object.keys(PROVIDERS).filter((name) => only.length === 0 || only.includes(name));
    const all: Provider[] = [];
    let daemon: Running;
    let done = (): void => {};
    let closed: Promise<void>;
    beforeAll(async () => {
      for (const name of names) all.push(PROVIDERS[name]!());
      all.forEach(before);
      const ready = Promise.withResolvers<void>();
      closed = withDaemon(all, endsAt(), async (running) => {
        daemon = running;
        const finish = Promise.withResolvers<void>();
        done = finish.resolve;
        ready.resolve();
        await finish.promise;
      });
      await Promise.race([ready.promise, closed]);
    }, START_MS);
    afterAll(async () => {
      done();
      try {
        await closed;
      } finally {
        for (const provider of all) provider.stop();
      }
    }, START_MS);
    for (const [at, name] of names.entries()) test(name, () => check(all[at]!, daemon), TURN_MS * 2);
  });
}

const past = (): number => Date.now() - HOUR_MS;
const later = (): number => Date.now() + HOUR_MS;

async function expectAnswered(provider: Provider, daemon: Running, turns = 1): Promise<void> {
  const answers = await Promise.all(Array.from({ length: turns }, () => daemon.turn(provider)));
  for (const { status, text } of answers) expect({ status, text }).toEqual({ status: 200, text: expect.stringContaining(provider.said()) });
}

scenario("a login that ran out overnight: every chat that starts at once is answered", past, (provider) => provider.endToken(), async (provider, daemon) => {
  await expectAnswered(provider, daemon, AT_ONCE);
  // What was renewed is what is kept: the person's next day starts from this file.
  expect(daemon.file(provider)).toContain(provider.name === "muse" ? provider.key : provider.refresh);
  const kept = daemon.file(provider);
  await expectAnswered(provider, daemon, AT_ONCE);
  expect(daemon.file(provider)).toBe(kept);
});

scenario("a token its provider ends early, twice: the chat goes on", later, () => {}, async (provider, daemon) => {
  await expectAnswered(provider, daemon);
  for (let time = 0; time < 2; time++) {
    provider.endToken();
    await expectAnswered(provider, daemon, AT_ONCE);
  }
});

scenario("the provider forgets the login: the chat says to sign in, and works as soon as that is done", past, (provider) => {
  provider.endToken();
  provider.renewals = "are refused";
}, async (provider, daemon) => {
  const { status, text } = await daemon.turn(provider);
  expect(status).toBeGreaterThanOrEqual(400);
  expect(text).toMatch(/sign(?:ed)? in|login/i);
  // A login that was turned down is not offered again with every chat. Muse trades its access token for a key.
  for (let chat = 0; chat < AT_ONCE; chat++) await daemon.turn(provider);
  expect(provider.turnedDown).toEqual([provider.name === "muse" ? provider.access : provider.refresh]);
  provider.renewals = "work";
  provider.signIn();
  await Bun.write(daemon.path(provider), provider.file(later()));
  await expectAnswered(provider, daemon);
});

scenario("the login server is down while the token still works: chats do not notice", () => Date.now() + 120_000, (provider) => {
  provider.renewals = "are down";
}, async (provider, daemon) => expectAnswered(provider, daemon, AT_ONCE));

scenario("the login server hangs while the token still works: chats do not wait for it", () => Date.now() + 120_000, (provider) => {
  provider.renewals = "never end";
}, async (provider, daemon) => {
  const from = Date.now();
  await expectAnswered(provider, daemon, AT_ONCE);
  expect(Date.now() - from).toBeLessThan(10_000);
});

scenario("the provider's own program renews the login first: splice takes that one and leaves the file as it is", later, () => {}, async (provider, daemon) => {
  await expectAnswered(provider, daemon);
  provider.signIn();
  const theirs = provider.file(later());
  writeFileSync(daemon.path(provider), theirs);
  await expectAnswered(provider, daemon, AT_ONCE);
  expect(daemon.file(provider)).toBe(theirs);
});

scenario("a renewal keeps what else the file holds, and keeps it private", past, (provider) => provider.endToken(), async (provider, daemon) => {
  await expectAnswered(provider, daemon);
  expect(JSON.parse(daemon.file(provider))).toMatchObject({ theirs: "kept" });
  expect(statSync(daemon.path(provider)).mode & 0o777).toBe(0o600);
});

const first = new Map<string, string>();
scenario("a token about to run out is renewed while chats go on, before anyone has to wait", () => Date.now() + 120_000, (provider) => {
  first.set(provider.name, provider.refresh);
}, async (provider, daemon) => {
  await expectAnswered(provider, daemon);
  // Muse's key has no end of its own, so there is nothing to renew ahead of time.
  if (provider.name === "muse") return;
  while (daemon.file(provider).includes(first.get(provider.name)!)) await Bun.sleep(20);
  await expectAnswered(provider, daemon, AT_ONCE);
});

scenario("the plan ends: the chat says so, and works once it is renewed", later, (provider) => {
  provider.endToken();
  provider.plan = "ended";
}, async (provider, daemon) => {
  const refused = await daemon.turn(provider);
  expect(refused.status).toBeGreaterThanOrEqual(400);
  expect(refused.text).toMatch(/subscription is not active.*renew it/i);
  const asked = provider.keysAsked;
  await Promise.all(Array.from({ length: AT_ONCE }, () => daemon.turn(provider)));
  expect(provider.keysAsked).toBe(asked);
  provider.plan = "paid";
  // As long as a person takes to pay, and far less than the hour it once stayed refused.
  await Bun.sleep(6_000);
  await expectAnswered(provider, daemon, AT_ONCE);
}, ["muse"]);

scenario("the plan is asked too often: the chat says it is a limit, and does not ask again and again", later, (provider) => {
  provider.endToken();
  provider.plan = "asked too often";
}, async (provider, daemon) => {
  const refused = await daemon.turn(provider);
  expect(refused.text).toMatch(/limit/i);
  expect(refused.text).not.toMatch(/sign in/i);
  const asked = provider.keysAsked;
  for (let chat = 0; chat < AT_ONCE; chat++) await daemon.turn(provider);
  expect(provider.keysAsked).toBe(asked);
}, ["muse"]);

scenario("the plan cannot be read while the key works: chats do not notice", later, (provider) => {
  provider.plan = "ended";
}, async (provider, daemon) => expectAnswered(provider, daemon, AT_ONCE), ["muse"]);

const METERED = ["codex", "kimi"];

const shows = (used: object): object => ({ usage: { quota: { seven_day: { current: true, ...used } } } });
const openAtOnce = (provider: Provider, daemon: Running): Promise<unknown[]> => Promise.all(Array.from({ length: AT_ONCE }, () => daemon.usage(provider, "open")));

scenario("the usage page cannot be reached when splice starts, as after a reboot: the bars come seconds after it can", later, (provider) => {
  provider.usage = "cannot be reached";
}, async (provider, daemon) => {
  while (provider.usageAsked === 0) await Bun.sleep(20);
  provider.usage = "answers";
  const from = Date.now();
  let shown = await daemon.usage(provider);
  while (!Bun.deepMatch(shows({ used_pct: 37 }), shown) && Date.now() - from < 40_000) {
    await Bun.sleep(200);
    shown = await daemon.usage(provider);
  }
  expect(shown).toMatchObject(shows({ used_pct: 37, resets_at: 4_102_444_800 }));
  // Answered, it is not asked every few seconds any more.
  const asked = provider.usageAsked;
  await Bun.sleep(12_000);
  expect(provider.usageAsked).toBe(asked);
}, ["codex"]);

scenario("the usage page gives a date nobody can read: the bar is shown without one", later, (provider) => {
  provider.usage = "answers a date nobody can read";
}, async (provider, daemon) => {
  const [shown] = await openAtOnce(provider, daemon);
  expect(shown).toMatchObject(shows({ used_pct: 37, resets_at: null }));
}, METERED);

scenario("many people open the console at once, again and again: the provider is asked once", later, () => {}, async (provider, daemon) => {
  for (let time = 0; time < 3; time++) {
    for (const shown of await openAtOnce(provider, daemon)) expect(shown).toMatchObject(shows({ used_pct: 37 }));
  }
  expect(provider.usageAsked).toBe(1);
}, METERED);

scenario("the usage page says it is asked too often: opening the console does not ask it again, and chats go on", later, (provider) => {
  provider.usage = "asked too often";
}, async (provider, daemon) => {
  for (let time = 0; time < 3; time++) await openAtOnce(provider, daemon);
  expect(provider.usageAsked).toBe(1);
  await expectAnswered(provider, daemon);
}, METERED);

const readAccounts = (daemon: Running): Promise<string[]> => Promise.all(Array.from({ length: AT_ONCE }, () => daemon.accounts()));

scenario("an added Claude account is shown with the email Anthropic gives, and keeps it when its token is renewed", later, () => {}, async (provider, daemon) => {
  while (!(await daemon.accounts()).includes("proved@example.invalid")) await Bun.sleep(100);
  await readAccounts(daemon);
  expect(provider.whoseAsked).toBe(1);
  provider.whose = "fails";
  provider.endToken();
  await expectAnswered(provider, daemon);
  for (const page of await readAccounts(daemon)) expect(page).toContain("proved@example.invalid");
}, ["claude"]);

for (const [how, what] of [["refuses", "will not say"], ["fails", "cannot say"]] as const) {
  scenario(`Anthropic ${what} whose account it is: it is asked once however often the page is read, and chats go on`, later, (provider) => {
    provider.whose = how;
  }, async (provider, daemon) => {
    while (provider.whoseAsked === 0) await daemon.accounts();
    for (let time = 0; time < 3; time++) {
      for (const page of await readAccounts(daemon)) {
        expect(page).toContain('"label":"two"');
        expect(page).not.toContain(provider.access);
      }
    }
    expect(provider.whoseAsked).toBe(1);
    await expectAnswered(provider, daemon);
  }, ["claude"]);
}
