#!/usr/bin/env bun
/** Loopback release fixture and JSON assertions for the modern Docker upgrade. */
import { appendFileSync, readFileSync } from "node:fs";
import { join } from "node:path";

function check(ok: unknown, why: string): asserts ok {
  if (!ok) throw new Error(why);
}

type Input = { role?: string; content?: string | { type: string; text?: string }[] };

// The marker is minted only here, in the loopback upstream. The client never gets it in a prompt,
// environment or session ID. An old reply must actually precede the identical new user message.
export function historyReply() {
  const primary = "H6A_PRIMARY_" + crypto.randomUUID();
  const other = "H6A_OTHER_" + crypto.randomUUID();
  const seed = "Create the rehearsal record.";
  const neighbor = "Create the unrelated record.";
  return (body: { input?: Input[]; [field: string]: unknown }): string | undefined => {
    if (!Array.isArray(body.input)) return;
    const messages = body.input.flatMap(({ role, content }) => {
      if (role !== "user" && role !== "assistant") return [];
      const texts = typeof content === "string" ? [content] : (content ?? [])
        .filter(part => part.type === (role === "user" ? "input_text" : "output_text"))
        .map(part => part.text ?? "");
      return texts.map(text => ({ role, text: text.trim() }));
    });
    const current = messages.findLastIndex(m => m.role === "user");
    const prompt = messages[current]?.text;
    if (prompt === seed) return primary;
    if (prompt === neighbor) return other;
    if (prompt !== "Read the rehearsal record.") return;
    const wire = JSON.stringify(body);
    if (wire.includes(other) || wire.includes(neighbor)) return "H6A_INVALID";
    // Claude Code may send its own notes as user text beside the prompt, each wholly inside one tag. Any other
    // text is history.
    const notes = messages.every((m, i) => i === current || (m.role === "user" && /^<([a-z_-]+)>[^]*<\/\1>$/.test(m.text)));
    if (!wire.includes(primary) && !wire.includes(seed) && notes) return "H6A_EMPTY";
    const start = messages.findIndex(m => m.role === "user" && m.text === seed);
    const prior = messages.findIndex(m => m.role === "assistant" && m.text === primary);
    return start >= 0 && start < prior && prior < current &&
        wire.indexOf(primary) === wire.lastIndexOf(primary) ? "H6A_RECALLED" : "H6A_INVALID";
  };
}

function serve(dir: string, log: string, codexPort: string, authFile: string): void {
  const reply = historyReply();
  const login = () => JSON.parse(readFileSync(authFile, "utf8")).tokens;
  const account = login().account_id;
  // Keep discovery, usage and the exact vendored Responses stream. Only the fixture turns' text
  // changes, and only when the same synthetic login actually reached this endpoint.
  async function codex(req: Request, url: URL): Promise<Response> {
    const headers = new Headers(req.headers);
    headers.delete("host");
    const body = req.method === "POST" ? await req.text() : undefined;
    if (url.pathname === "/responses") appendFileSync(log, "codex-responses\n");
    const answer = body && url.pathname.endsWith("/responses") ? reply(JSON.parse(body)) : undefined;
    const upstream = await fetch("http://127.0.0.1:" + codexPort + url.pathname + url.search,
      { method: req.method, headers, body });
    if (!answer || !upstream.ok) return upstream;
    const access = login().access_token;
    const matched = access && headers.get("authorization") === "Bearer " + access &&
      account && headers.get("chatgpt-account-id") === account;
    const sse = (await upstream.text()).replace('"ok after auth"', JSON.stringify(matched ? answer : "H6A_INVALID"));
    return new Response(sse, { headers: { "content-type": "text/event-stream" } });
  }

  const names = new Set([
    "sha256sums.txt", "splice.jar", "splice-linux-amd64.jar", "splice-launch", "splice-mcp-holder", "splice-mcp-front",
  ]);
  const server = Bun.serve({
    port: 0,
    hostname: "127.0.0.1",
    async fetch(req) {
      const url = new URL(req.url);
      if (["/responses", "/models", "/backend-api/wham/usage"].includes(url.pathname)) return codex(req, url);
      const parts = url.pathname.split("/");
      const name = parts[2] ?? "";
      if (req.method !== "GET" || parts.length !== 3 || parts[1] !== "candidate" || !names.has(name)) {
        return new Response("not found", { status: 404 });
      }
      const asset = Bun.file(join(dir, name));
      if (!(await asset.exists())) return new Response("not found", { status: 404 });
      appendFileSync(log, name + "\n");
      return new Response(asset);
    },
  });
  console.log(JSON.stringify({ port: server.port }));
}

interface Answer {
  content?: { text?: string }[];
  data?: { id: string; max_input_tokens?: number }[];
  effective?: { maxQueued?: unknown };
  usage?: { input_tokens?: number; cache_read_input_tokens?: number; cache_creation_input_tokens?: number };
}

async function request(url: string, keyFile: string, session?: string, model?: string): Promise<Answer> {
  const headers: Record<string, string> = {
    authorization: "Bearer " + readFileSync(keyFile, "utf8").trim(),
  };
  if (session) headers["x-claude-code-session-id"] = session;
  if (model) headers["content-type"] = "application/json";
  const resp = await fetch(url, {
    headers,
    method: model ? "POST" : "GET",
    body: model ? JSON.stringify({ model, max_tokens: 64, stream: false, messages: [{ role: "user", content: "Rehearse." }] })
      : undefined,
    signal: AbortSignal.timeout(30_000),
  });
  check(resp.ok, `${url} (${model ?? "GET"}): HTTP ${resp.status}`);
  return (await resp.json()) as Answer;
}

async function answered(base: string, key: string, session: string, model: string, expected: string): Promise<Answer> {
  const body = await request(base + "/v1/messages", key, session, model);
  check(body.content?.some((b) => b.text?.includes(expected)), `${base}: ${model} did not return its mock's text`);
  return body;
}

async function turn(base: string, key: string, session: string, model: string, expected: string): Promise<void> {
  await answered(base, key, session, model, expected);
  console.log(`${base}: ${model} completed a real turn`);
}

function logged(log: string): { model: string; system: string[] }[] {
  return readFileSync(log, "utf8").trim().split("\n").filter(Boolean).map((line) =>
    JSON.parse(line) as { model: string; system: string[] }
  );
}

const slots = { opus: "mock-chat", sonnet: "mock-chat-2-big", haiku: "mock-chat-2" };

async function realinfer(
  base: string, key: string, session: string, log: string, prompt: string, window: string, laneFile?: string,
): Promise<void> {
  const modelData = await request(base + "/v1/models", key);
  const row = modelData.data?.find((m) => m.id.replace(/\[1m\]$/i, "").endsWith("--mock-chat"));
  check(row, `${base}: the RealInfer model is not in the catalog`);
  if (!laneFile) {
    check(row.max_input_tokens === Number(window), `${base}: RealInfer catalog window is ${row.max_input_tokens}, wanted ${window}`);
    console.log(`${base}: RealInfer catalog has the old head's context window ${window}`);
  }
  // Every selector uses the window declared in claude-lane.json; no hardcoded model-name 1M guessing.
  for (const [selector, model] of [
    ["realinfer--mock-chat", slots.opus],
    ["claude-opus-5-5", slots.opus],
    ["claude-sonnet-5-5", slots.sonnet],
    ["claude-haiku-4-5", slots.haiku],
  ] as const) {
    const before = logged(log).length;
    const body = await answered(base, key, session, selector, "END");
    if (laneFile) terminalWindow(body, laneFile, Number(window));
    const received = logged(log).slice(before);
    check(received.length > 0 && received.every((r) => r.model === model && r.system.some((s) => s.includes(prompt))),
      `${base}: ${selector} did not reach RealInfer as ${model} with the standing prompt`);
    console.log(`${selector} sent ${model} with the old standing prompt`);
  }
}

// The terminal catalog carries no window metadata. Its client observes the window through the
// billed input count: 12 raw tokens from the chat fixture, scaled from model to the lane's window.
function terminalWindow(body: Answer, laneFile: string, window: number): void {
  const lane = JSON.parse(readFileSync(laneFile, "utf8")) as { window?: number };
  check(lane.window && lane.window > 0, "the terminal never declared its window");
  const usage = body.usage;
  check(typeof usage?.input_tokens === "number", "no input usage on a completed terminal turn");
  const input = usage.input_tokens + (usage.cache_read_input_tokens ?? 0) + (usage.cache_creation_input_tokens ?? 0);
  const client = lane.window;
  const expected = Math.floor(12 * client / window);
  check(input === expected, `terminal counted ${input} input tokens, wanted ${expected} at the retained window ${window}`);
  console.log(`terminal scaled 12 input tokens to ${input} (${client} client / ${window} model window)`);
}

function fixed(path: string, prompt: string, window: string): void {
  const config = Bun.TOML.parse(readFileSync(path, "utf8")) as {
    providers?: { realinfer?: {
      context_window?: number; model_slots?: Record<string, string>; system_prompt?: string; system_prompt_mode?: string;
      overrides?: { maxInflight?: string };
    } };
  };
  const row = config.providers?.realinfer;
  check(row?.context_window === Number(window) && row.system_prompt === prompt && row.system_prompt_mode === "append",
    "the RealInfer window and standing prompt did not move together to its provider");
  check(Object.entries(slots).every(([tier, model]) => row.model_slots?.[tier] === model), "the tier map did not move");
  check(row.overrides?.maxInflight === "3", "maxInflight did not move");
  console.log("provider now holds window, tier map, standing prompt/mode and maxInflight");
}

async function knob(base: string, key: string): Promise<void> {
  const data = await request(base + "/api/config", key);
  check(String(data.effective?.maxQueued) === "64", "live effective maxQueued is not the old saved value");
  console.log("candidate applies the old saved maxQueued");
}

function savedKnob(file: string): void {
  const saved = (JSON.parse(readFileSync(file, "utf8")) as { maxQueued?: unknown }).maxQueued;
  check(String(saved) === "64", `${file} holds maxQueued ${JSON.stringify(saved)}, not the 64 that was set`);
  console.log(`${file} holds maxQueued 64`);
}

function legacyAuth(file: string): void {
  const recipe = JSON.parse(readFileSync(file, "utf8")) as { env?: Record<string, string> };
  const config = recipe.env?.["CLAUDE_CONFIG_DIR"];
  check(config, "baseline launch recipe does not name its head config directory");
  const settings = JSON.parse(readFileSync(join(config, "settings.json"), "utf8")) as { apiKeyHelper?: string };
  console.log("saved recipe has bearer:", Boolean(recipe.env?.["ANTHROPIC_AUTH_TOKEN"]),
    "; head settings have apiKeyHelper now:", Boolean(settings.apiKeyHelper));
}

const verbs: Record<string, (...args: string[]) => void | Promise<void>> = {
  serve, turn, realinfer, fixed, knob, "saved-knob": savedKnob, "legacy-auth": legacyAuth,
};
if (import.meta.main) {
  const [verb = "", ...args] = process.argv.slice(2);
  try {
    check(Object.hasOwn(verbs, verb), "unknown upgrade_064.ts command");
    await verbs[verb]!(...args);
  } catch (err) {
    console.error(err instanceof Error ? err.message : String(err));
    process.exitCode = 1;
  }
}
