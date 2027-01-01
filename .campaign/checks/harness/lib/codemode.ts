// What the code-mode check stands on: a stand-in for the ChatGPT backend of a head whose models run in code mode. Its
// catalog says the model takes the `exec` tool only, as the real catalog does. A turn that asks `say back <marker>`
// is answered with one `exec` call whose script calls the tool named and writes what it returned; a turn that holds
// the script's output is answered with a message that quotes it. It records every request.

import { chmodSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";

interface Seen {
  path: string;
  body: Record<string, unknown> | null;
}

const ASKS = /say back (m[0-9a-f]{8})/;

/** An access token the way a ChatGPT login's file holds one: a JWT whose payload says it is good for an hour. */
function token(name: string): string {
  const payload = Buffer.from(JSON.stringify({ exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
  return `e30.${payload}.synthetic-${name}`;
}

/** The text a script's output item carries, whether it is a string or parts. */
function outputText(item: Record<string, unknown>): string {
  const o = item.output;
  if (typeof o === "string") return o;
  if (Array.isArray(o)) return o.map((p) => String((p as { text?: unknown }).text ?? "")).join("");
  return JSON.stringify(o ?? "");
}

/** Whether the request declares `exec` inside the `functions` namespace: the backend then names it on the call. */
function namespaced(body: Record<string, unknown>): boolean {
  const lists = [body.tools, ...((body.input as Record<string, unknown>[] | undefined) ?? []).map((i) => i.tools)];
  return lists.some((list) =>
    (Array.isArray(list) ? list : []).some((t) => {
      const o = t as Record<string, unknown>;
      return o.type === "namespace" && o.name === "functions" && Array.isArray(o.tools) && o.tools.some((m) => (m as { name?: unknown }).name === "exec");
    }),
  );
}

export class CodeModeBackend {
  readonly seen: Seen[] = [];
  private server: ReturnType<typeof Bun.serve> | null = null;

  /** `tool` is the tool the script calls, as the script names it: `tools.<tool>({ text })`. */
  constructor(private readonly tool: string) {}

  start(): this {
    this.server = Bun.serve({ port: 0, hostname: "127.0.0.1", idleTimeout: 0, fetch: (req) => this.answer(req) });
    return this;
  }

  stop(): void {
    this.server?.stop(true);
  }

  get url(): string {
    return `http://127.0.0.1:${this.server!.port}`;
  }

  /** The model requests whose bytes hold `marker`, oldest first. */
  with(marker: string): Seen[] {
    return this.seen.filter((s) => s.path === "/responses" && JSON.stringify(s.body).includes(marker));
  }

  /** The script the model writes for `marker`. */
  script(marker: string): string {
    return `text(await tools.${this.tool}({text:"${marker}"}));`;
  }

  private async answer(req: Request): Promise<Response> {
    const path = new URL(req.url).pathname;
    let body: Record<string, unknown> | null = null;
    if (req.method === "POST") {
      const text = await req.text();
      try {
        body = JSON.parse(text) as Record<string, unknown>;
      } catch {
        body = { unparsed: text };
      }
      this.seen.push({ path, body });
    }
    if (req.method === "GET" && path === "/models") {
      return Response.json({ models: [{ slug: "gpt-6-astra", display_name: "gpt-6-astra", context_window: 400000, tool_mode: "code_mode_only", use_responses_lite: true }] });
    }
    if (path === "/oauth/token") return Response.json({ access_token: token("refreshed"), refresh_token: "mock-refresh", expires_in: 3600 });
    if (path === "/responses") return this.responses(body ?? {});
    return new Response("unexpected mock route", { status: 404 });
  }

  private responses(body: Record<string, unknown>): Response {
    const input = (body.input as Record<string, unknown>[] | undefined) ?? [];
    const outputs = input.filter((i) => i.type === "custom_tool_call_output");
    const marker = ASKS.exec(JSON.stringify(input))?.[1];
    const n = this.seen.length;
    let item: Record<string, unknown>;
    if (outputs.length) item = message(n, `the script wrote: ${outputText(outputs.at(-1)!)}`);
    else if (marker) {
      item = { type: "custom_tool_call", id: `ctc_${n}`, call_id: `call_${n}`, ...(namespaced(body) ? { namespace: "functions" } : {}), name: "exec", input: this.script(marker), status: "completed" };
    } else item = message(n, "ok from code mode");
    const response = { id: `resp_${n}`, status: "completed", model: body.model, output: [item], usage: { input_tokens: 100, output_tokens: 10, input_tokens_details: { cached_tokens: 0 } } };
    const events: Record<string, unknown>[] = [{ type: "response.created", response: { id: response.id, output: [] } }, { type: "response.output_item.added", output_index: 0, item }];
    if (item.type === "message") {
      events.push({ type: "response.output_text.delta", output_index: 0, content_index: 0, delta: (item.content as { text: string }[])[0]!.text });
    }
    events.push({ type: "response.output_item.done", output_index: 0, item }, { type: "response.completed", response });
    return new Response(events.map((e) => `data: ${JSON.stringify(e)}\n\n`).join(""), { headers: { "content-type": "text/event-stream" } });
  }
}

function message(n: number, text: string): Record<string, unknown> {
  return { type: "message", id: `msg_${n}`, role: "assistant", status: "completed", content: [{ type: "output_text", text, annotations: [] }] };
}

/** A provider and a head signed in with a ChatGPT login (a stand-in login file under `dir`), on `backend`, whose
 *  model runs in code mode. */
export function codeModeHead(o: { key: string; command: string; port: number; backend: string; dir: string }): string {
  mkdirSync(o.dir, { recursive: true });
  const auth = join(o.dir, `${o.key}-auth.json`);
  writeFileSync(auth, JSON.stringify({ tokens: { access_token: token(o.key), refresh_token: "mock-refresh", account_id: o.key }, last_refresh: new Date().toISOString() }));
  chmodSync(auth, 0o600);
  return `
[providers.${o.key}]
dialect = "openai-responses"
base_url = "${o.backend}"
auth = { kind = "chatgpt-oauth", file = "${auth}" }
quirks = { code_mode = true, account_id_header = true, websocket = false, zstd_request_body = false, tool_surface = { enabled = true } }

[[providers.${o.key}.models]]
id = "gpt-6-astra"
context_window = 400000

[heads.${o.key}]
provider = "${o.key}"
port = ${o.port}
discovery_prefix = "claude-${o.key}--"
pinned_model = "gpt-6-astra"
[heads.${o.key}.claude]
command = "${o.command}"
`;
}
