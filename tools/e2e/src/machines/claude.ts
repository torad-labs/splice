// Claude, for a row whose machine has Claude Code signed in. The login is a fixture made for the row: two random
// tokens that open nothing but the stand-in below. The stand-in runs on the host and answers as Claude's own
// addresses do, so the machine's Claude Code and its Splice are set up exactly as a person's are, with the real
// address in every config, and the machine is told that those names are this stand-in (a hosts entry and a
// certificate authority made for the row). No real login, account or address is reached by anything in a row.
import { randomUUID } from "node:crypto";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { messageJson, messageSse } from "../../docker/mock_messages.ts";
import type { Machine } from "./machine.ts";
import type { Seen } from "./providers.ts";

/** The names Claude Code and Splice reach Claude by: turns and the profile, and the two places a login is renewed. */
export const CLAUDE_HOSTS = ["api.anthropic.com", "platform.claude.com", "console.anthropic.com"] as const;
/** A Claude model the stand-in lists and answers. */
export const CLAUDE_MODEL = "claude-sonnet-4-5";
const MODELS = [CLAUDE_MODEL, "claude-haiku-4-5", "claude-opus-4-5"];
/** The last word of every answer, as the chat stand-in's is. */
const REPLY = "Hello from the Claude stand-in. 1, 2, 3 END";
/** Where the machine keeps the row's certificate authority. */
export const CA_PATH = "/usr/local/share/ca-certificates/machine-rows-claude.crt";

/** What Claude Code keeps when a person has signed in. */
export interface ClaudeLogin {
  readonly access: string;
  readonly refresh: string;
}

interface Certificate {
  readonly ca: string;
  readonly cert: string;
  readonly key: string;
}

function openssl(args: readonly string[], cwd: string): void {
  const ran = Bun.spawnSync(["openssl", ...args], { cwd, stdout: "pipe", stderr: "pipe" });
  if (ran.exitCode !== 0) throw new Error(`machines: openssl ${args[0]} failed: ${ran.stderr.toString().trim()}`);
}

/** A certificate authority that lives for this row, and one certificate it signed for Claude's names. */
function certificate(): Certificate {
  const dir = mkdtempSync(join(tmpdir(), "sm-ca-"));
  try {
    writeFileSync(join(dir, "ca.cnf"), [
      "[req]", "distinguished_name = dn", "x509_extensions = v3", "prompt = no",
      "[dn]", "CN = Splice machine rows, Claude stand-in",
      "[v3]", "basicConstraints = critical, CA:TRUE", "keyUsage = critical, keyCertSign, cRLSign", "subjectKeyIdentifier = hash",
    ].join("\n"));
    writeFileSync(join(dir, "leaf.cnf"), [
      "basicConstraints = CA:FALSE", "keyUsage = critical, digitalSignature, keyEncipherment", "extendedKeyUsage = serverAuth",
      `subjectAltName = ${CLAUDE_HOSTS.map((name) => `DNS:${name}`).join(", ")}`,
    ].join("\n"));
    openssl(["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "3", "-config", "ca.cnf", "-keyout", "ca.key", "-out", "ca.crt"], dir);
    openssl(["req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", `/CN=${CLAUDE_HOSTS[0]}`, "-keyout", "leaf.key", "-out", "leaf.csr"], dir);
    openssl(["x509", "-req", "-in", "leaf.csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial", "-days", "3", "-extfile", "leaf.cnf", "-out", "leaf.crt"], dir);
    const read = (name: string) => readFileSync(join(dir, name), "utf8");
    return { ca: read("ca.crt"), cert: read("leaf.crt"), key: read("leaf.key") };
  } finally {
    // The authority's key is gone with the folder: nothing can be signed with it after this.
    rmSync(dir, { recursive: true, force: true });
  }
}

const json = (status: number, body: unknown, headers: Record<string, string> = {}): Response =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json", ...headers } });

export class ClaudeStandIn {
  private current: ClaudeLogin;
  private readonly issued: string[];
  private server: ReturnType<typeof Bun.serve> | undefined;
  /** How many times the login was renewed, and by what (the caller's user agent). */
  readonly renewals: string[] = [];

  private constructor(
    login: ClaudeLogin,
    /** The certificate authority a machine must trust to reach the stand-in by Claude's names. */
    readonly ca: string,
    private readonly record: (seen: Seen) => void,
  ) {
    this.current = login;
    this.issued = [login.access, login.refresh];
  }

  /** A login nobody has: two random tokens in the form Claude Code keeps. */
  static login(): ClaudeLogin {
    return { access: `sk-ant-oat01-row-${randomUUID()}`, refresh: `sk-ant-ort01-row-${randomUUID()}` };
  }

  /** Start answering as Claude on a loopback port of this computer. `record` is told of every request. */
  static start(login: ClaudeLogin, record: (seen: Seen) => void): ClaudeStandIn {
    const made = certificate();
    const standIn = new ClaudeStandIn(login, made.ca, record);
    standIn.server = Bun.serve({
      hostname: "127.0.0.1", port: 0, idleTimeout: 0,
      tls: { cert: made.cert, key: made.key },
      fetch: (request) => standIn.answer(request),
    });
    return standIn;
  }

  get port(): number {
    return this.server!.port!;
  }

  /** Every token the stand-in ever accepted or gave out. None may appear in anything a row keeps. */
  get secrets(): readonly string[] {
    return this.issued;
  }

  /** The login's hour is up: its access token is refused from now on, until the login is renewed. */
  expire(): void {
    this.current = { access: `expired-${randomUUID()}`, refresh: this.current.refresh };
  }

  stop(): void {
    this.server?.stop(true);
  }

  private authOf(request: Request): NonNullable<Seen["auth"]> {
    const given = request.headers.get("authorization") ?? request.headers.get("x-api-key");
    if (!given) return "none";
    if (given === `Bearer ${this.current.access}`) return "login";
    return this.issued.some((token) => given.includes(token)) ? "stale" : "other";
  }

  private async answer(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const body = request.method === "GET" ? "" : await request.text();
    const auth = this.authOf(request);
    const model = /"model"\s*:\s*"([^"]+)"/.exec(body)?.[1];
    const reply = this.reply(request, url.pathname, body, auth, model);
    this.record({
      at: new Date().toISOString(), provider: "claude", method: request.method, path: url.pathname,
      ...(model ? { model } : {}), status: reply.status, auth,
    });
    return reply;
  }

  private reply(request: Request, path: string, body: string, auth: NonNullable<Seen["auth"]>, model: string | undefined): Response {
    if (request.method === "POST" && path === "/v1/oauth/token") return this.renew(request, body);
    if (auth !== "login") {
      const why = auth === "stale" ? "OAuth token has expired. Please obtain a new token or refresh your existing token." : "invalid bearer token";
      return json(401, { type: "error", error: { type: "authentication_error", message: why } });
    }
    if (request.method === "GET" && path === "/v1/models") {
      const data = MODELS.map((id) => ({ type: "model", id, display_name: id, created_at: "2025-01-01T00:00:00Z" }));
      return json(200, { data, has_more: false, first_id: MODELS[0], last_id: MODELS.at(-1) });
    }
    if (request.method === "POST" && path === "/v1/messages/count_tokens") return json(200, { input_tokens: 12 });
    if (request.method === "POST" && path === "/v1/messages") {
      const message = { id: `msg_${randomUUID().replaceAll("-", "")}`, model: model ?? CLAUDE_MODEL, text: REPLY, inputTokens: 12, outputTokens: 9 };
      return /"stream"\s*:\s*true/.test(body)
        ? new Response(messageSse(message), { headers: { "content-type": "text/event-stream", "cache-control": "no-cache" } })
        : new Response(messageJson(message), { headers: { "content-type": "application/json" } });
    }
    if (request.method === "GET" && path === "/api/oauth/profile") {
      return json(200, {
        account: { uuid: "00000000-0000-4000-8000-0000000000a1", email: "person@example.invalid", display_name: "Person", has_claude_max: true },
        organization: { uuid: "00000000-0000-4000-8000-0000000000b1", organization_type: "claude_max", rate_limit_tier: "default_claude_max_5x" },
      });
    }
    return json(404, { type: "error", error: { type: "not_found_error", message: `${request.method} ${path} is not something the stand-in answers` } });
  }

  /** A renewal as Claude does it: the refresh token is used once, and both tokens are replaced. */
  private renew(request: Request, body: string): Response {
    const given = /"refresh_token"\s*:\s*"([^"]+)"/.exec(body)?.[1] ?? new URLSearchParams(body).get("refresh_token");
    if (given !== this.current.refresh) {
      return json(400, { error: "invalid_grant", error_description: "Refresh token not found or invalid" });
    }
    this.current = ClaudeStandIn.login();
    this.issued.push(this.current.access, this.current.refresh);
    this.renewals.push(request.headers.get("user-agent") ?? "");
    return json(200, {
      token_type: "Bearer", access_token: this.current.access, refresh_token: this.current.refresh, expires_in: 28_800,
      scope: "user:inference user:profile",
    });
  }
}

/**
 * Make `machine` a computer on which a person has signed in to Claude Code with `login`, before Splice is there.
 * `guestPort` is the loopback port on the machine that reaches the stand-in.
 */
export async function signIn(machine: Machine, standIn: ClaudeStandIn, login: ClaudeLogin, guestPort: number): Promise<void> {
  const must = async (user: "person" | "harness", script: string, input?: string): Promise<void> => {
    const ran = await machine.run(user, script, { timeoutS: 120, ...(input === undefined ? {} : { input }) });
    if (ran.code !== 0) throw new Error(`machines: could not sign ${machine.name} in to the Claude stand-in: ${(ran.err || ran.out).trim().split("\n").slice(-3).join(" | ")}`);
  };
  // Claude's names are this machine, on the port every client uses; a proxy that comes with the system hands that
  // port to the one the harness forwards.
  await must("harness", `sudo install -D -m 0644 /dev/stdin ${CA_PATH} && sudo update-ca-certificates >/dev/null`, standIn.ca);
  await must("harness", `echo "127.0.0.1 ${CLAUDE_HOSTS.join(" ")}" | sudo tee -a /etc/hosts >/dev/null`);
  await must("harness", "sudo install -D -m 0644 /dev/stdin /etc/systemd/system/claude-stand-in.socket", "[Socket]\nListenStream=127.0.0.1:443\n\n[Install]\nWantedBy=sockets.target\n");
  await must("harness", "sudo install -D -m 0644 /dev/stdin /etc/systemd/system/claude-stand-in.service",
    `[Unit]\nRequires=claude-stand-in.socket\nAfter=claude-stand-in.socket\n\n[Service]\nExecStart=/usr/lib/systemd/systemd-socket-proxyd 127.0.0.1:${guestPort}\n`);
  await must("harness", "sudo systemctl daemon-reload && sudo systemctl enable --now claude-stand-in.socket >/dev/null 2>&1");
  // What signing in leaves in the person's home: the tokens, and that the first-run questions were answered.
  const credentials = {
    claudeAiOauth: {
      accessToken: login.access, refreshToken: login.refresh, expiresAt: Date.UTC(2099, 0, 1),
      scopes: ["user:inference", "user:profile"], subscriptionType: "max", rateLimitTier: "default_claude_max_5x",
    },
  };
  await must("person", "install -D -m 0600 /dev/stdin ~/.claude/.credentials.json", JSON.stringify(credentials));
  const account = {
    hasCompletedOnboarding: true,
    oauthAccount: {
      accountUuid: "00000000-0000-4000-8000-0000000000a1", emailAddress: "person@example.invalid",
      organizationUuid: "00000000-0000-4000-8000-0000000000b1", organizationRole: "admin", displayName: "Person",
    },
  };
  await must("person", "touch ~/.claude.json && { [ -s ~/.claude.json ] || echo '{}' > ~/.claude.json; } && jq -s '.[0] * .[1]' ~/.claude.json /dev/stdin > ~/.claude.json.new && mv ~/.claude.json.new ~/.claude.json", JSON.stringify(account));
}
