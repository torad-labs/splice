// What the Night Deck pages' tests share: a stub daemon that serves the console folder by the names ConsoleMount serves
// and answers /api/* from made-up rows a test hands it (a value, or a function of the request), recording every call;
// and Chromium. Every value a test gives it is made up. A page's providers are its
// /api/gateway answer, which provider() and served() make.
import type { Browser } from "@playwright/test";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../gate/src/lib/repo.ts";
import { launchBrowser } from "../lib/browser.ts";

export const CONSOLE = join(layout().repoRoot, "app/src/main/resources/console");
const ASSET = /^((fonts|brand)\/)?[a-z0-9][a-z0-9-]*\.(html|css|js|woff2|svg|png)$/;
const READER = /^reply-view\/[a-z0-9][a-z0-9-]*\.(html|css|js)$/;
const TYPES: Record<string, string> = {
  html: "text/html; charset=utf-8", css: "text/css", js: "text/javascript", woff2: "font/woff2", svg: "image/svg+xml", png: "image/png",
};

export type Answer = unknown | ((url: URL, body: unknown, req: Request) => unknown);
export interface Call { method: string; path: string; query: URLSearchParams; body: unknown }
export interface Stub { url: string; calls: Call[]; answers: Record<string, Answer>; stop(): void }

type Provider = ReturnType<typeof provider>;
/** One provider of a made-up /api/gateway answer, as GatewayProviderSnapshots writes it: [models] are [id, label] pairs,
 *  all served, and [more] overrides any field (account_status, account_detail, desktop_only, auth_kind...). [heads] are
 *  the legacy heads splice.toml links to it, which /api/topology tells the console so it can reach a head-keyed route. */
export function provider(key: string, label: string, family: string | null, models: [string, string][], more: Record<string, unknown> = {}, heads: string[] = []) {
  return {
    key, label, family, auth_kind: "api-key",
    account_login: more.auth_kind === "client" || String(more.auth_kind).endsWith("-oauth") ? "add" : null,
    account_status: "ready", account_detail: null, desktop_only: false, mode: "gateway",
    total_count: models.length, served_count: models.length, latest_ids: [],
    models: models.map(([id, l]) => ({ id, label: l, selector: `claude-${key}--${id}`, gateway_id: null, served: true, is_latest: false, context_window: null })),
    ...more, heads,
  };
}
/** The /api/gateway and /api/topology answers of a daemon serving [providers]. */
export const served = (...providers: Provider[]) => ({
  "/api/gateway": { providers: providers.map(({ heads, ...p }) => p) },
  "/api/topology": { topology: { heads: Object.fromEntries(providers.flatMap(p => p.heads.map(k => [k, { provider: p.key }]))), providers: {} } },
});

/** [answers] by exact path ("METHOD /path" wins over "/path"); any other /api/* path answers {}. */
export function stub(answers: Record<string, Answer>): Stub {
  const calls: Call[] = [];
  const server = Bun.serve({
    port: 0,
    hostname: "127.0.0.1",
    async fetch(req) {
      const url = new URL(req.url), path = url.pathname;
      if (path.startsWith("/api/")) {
        const text = req.method === "GET" || req.method === "HEAD" ? "" : await req.text();
        let body: unknown = text;
        try { body = text ? JSON.parse(text) : null; } catch (err) { if (!(err instanceof SyntaxError)) throw err; }
        calls.push({ method: req.method, path, query: url.searchParams, body });
        const a = s.answers[`${req.method} ${path}`] ?? s.answers[path];
        const out = typeof a === "function" ? await (a as (u: URL, b: unknown, r: Request) => unknown)(url, body, req) : a;
        return out instanceof Response ? out : Response.json(out ?? {});
      }
      const name = path.slice(1), file = join(CONSOLE, name);
      if (!(ASSET.test(name) || READER.test(name)) || !existsSync(file)) return new Response("", { status: 404 });
      return new Response(readFileSync(file), { headers: { "content-type": TYPES[name.split(".").pop()!]! } });
    },
  });
  const s: Stub = { url: `http://127.0.0.1:${server.port}`, calls, answers, stop: () => server.stop(true) };
  return s;
}

export const launch = (): Promise<Browser> => launchBrowser();

const LABELS: Record<string, string> = { anthropic: "Claude", openai: "ChatGPT", xai: "Grok", moonshot: "Kimi", deepseek: "DeepSeek", meta: "Muse", openrouter: "OpenRouter" };
/** served() for one provider per family, keyed and labelled as the gateway keys and labels it, each with the heads that
 *  [rows] (an /api/status registry's shape: { key, family, authKind }) link to it; a row's [provider] keys its own. */
export function servedFamilies(rows: { key: string; family: string; authKind?: string; provider?: string; models?: [string, string][] }[]) {
  const by = new Map<string, Provider>();
  for (const r of rows) {
    const k = r.provider ?? r.family;
    const p = by.get(k) ?? provider(k, LABELS[r.family] ?? r.family, r.family, [], { auth_kind: r.authKind ?? "api-key" });
    p.heads.push(r.key);
    for (const [id, label] of r.models ?? []) p.models.push(provider(r.family, "", null, [[id, label]]).models[0]!);
    p.total_count = p.served_count = p.models.length;
    by.set(k, p);
  }
  return served(...by.values());
}
