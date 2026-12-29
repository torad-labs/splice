#!/usr/bin/env bun
/** The structured half of runtime-head.sh (V4-232): a local runtime the way `splice setup` adds one, and
 *  what the real client and that runtime each saw of a turn through it.
 *
 *  serve <log>                      a llama-server-shaped OpenAI chat runtime on 127.0.0.1: one model,
 *                                   boreal-2-27b, served for any id; every request appended to <log>
 *                                   with the status it got. Like the Boreal chat template it refuses a
 *                                   `reasoning_effort` (the row's quirk says it raises). Answers ANSWER
 *                                   with the prompt usage the last SIZE:<tokens> in the request names, so a
 *                                   session fills its window by saying so. Prints {"port": N} once listening.
 *  answer <stdout>                  print-mode text output is the runtime's answer and nothing else.
 *  served <log> <model> <from>      every chat request since line <from> named <model>, carried nothing
 *                                   the runtime refuses or does not speak, and was answered 200.
 *
 *  Contract as lib.ts: evidence on stdout and exit 0, or the reason and exit 1.
 */
import { appendFileSync, readFileSync } from "node:fs";
import { check, runVerb, type Verbs } from "./lib.ts";

export const ANSWER = "Hello from the runtime.";
/** The prompt usage of a request that names no size. */
const PROMPT_TOKENS = 24_576;
/** Keys an Anthropic request carries that an OpenAI chat runtime does not speak: the head translates
 *  them or drops them, and one arriving here would be the head passing the client's shape through. */
const ANTHROPIC_ONLY = ["thinking", "output_config", "context_management", "anthropic_beta", "system"];

type Logged = { path: string; status: number; body: Record<string, unknown> };

function logged(log: string, from: number): Logged[] {
  return readFileSync(log, "utf8").split("\n").filter(Boolean).slice(from)
    .map((l) => JSON.parse(l) as Logged)
    .filter((r) => r.path.endsWith("/chat/completions"));
}

function sse(chunk: unknown): string {
  return `data: ${JSON.stringify(chunk)}\n\n`;
}

function completion(model: string, stream: boolean, prompt: number): Response {
  const usage = { prompt_tokens: prompt, completion_tokens: 5, total_tokens: prompt + 5 };
  const base = { id: "chatcmpl-runtime", object: "chat.completion", created: 0, model };
  if (!stream) {
    const choice = { index: 0, message: { role: "assistant", content: ANSWER }, finish_reason: "stop" };
    return Response.json({ ...base, choices: [choice], usage });
  }
  const chunk = { ...base, object: "chat.completion.chunk" };
  const body = [
    sse({ ...chunk, choices: [{ index: 0, delta: { role: "assistant", content: "" }, finish_reason: null }] }),
    sse({ ...chunk, choices: [{ index: 0, delta: { content: ANSWER }, finish_reason: null }] }),
    sse({ ...chunk, choices: [{ index: 0, delta: {}, finish_reason: "stop" }] }),
    sse({ ...chunk, choices: [], usage }),
    "data: [DONE]\n\n",
  ].join("");
  return new Response(body, { headers: { "content-type": "text/event-stream" } });
}

const verbs: Verbs = {
  serve(argv) {
    const [log] = argv;
    check(log, "usage: serve <log>");
    const model = "boreal-2-27b";
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        const path = new URL(req.url).pathname;
        const text = req.method === "POST" ? await req.text() : "";
        const body = text === "" ? {} : (JSON.parse(text) as Record<string, unknown>);
        let res: Response;
        if (path.endsWith("/models")) {
          res = Response.json({ object: "list", data: [{ id: model, object: "model", owned_by: "llamacpp" }] });
        } else if (!path.endsWith("/chat/completions")) {
          res = Response.json({ error: { code: 404, message: "File Not Found", type: "not_found_error" } }, { status: 404 });
        } else if ("reasoning_effort" in body) {
          // The Boreal chat template's own refusal, as llama-server returns it.
          const message = `raise_exception('Unexpected reasoning effort ${String(body["reasoning_effort"])}')`;
          res = Response.json({ error: { code: 500, message, type: "server_error" } }, { status: 500 });
        } else {
          const size = [...text.matchAll(/SIZE:(\d+)/g)].at(-1)?.[1];
          res = completion(model, body["stream"] === true, size === undefined ? PROMPT_TOKENS : Number(size));
        }
        appendFileSync(log, JSON.stringify({ path, status: res.status, body }) + "\n");
        return res;
      },
    });
    console.log(JSON.stringify({ port: server.port }));
  },

  answer(argv) {
    const [stdout] = argv;
    check(stdout, "usage: answer <stdout>");
    const text = readFileSync(stdout, "utf8");
    console.log(JSON.stringify(text));
    check(text.trim() === ANSWER, `stdout is not the answer alone: ${JSON.stringify(text.slice(0, 400))}`);
  },

  served(argv) {
    const [log, model, from] = argv;
    check(log && model && from, "usage: served <log> <model> <from>");
    const turns = logged(log, Number(from));
    for (const t of turns) {
      const keys = Object.keys(t.body).sort().join(",");
      console.log(`${t.status} model=${String(t.body["model"])} max_tokens=${String(t.body["max_tokens"] ?? t.body["max_completion_tokens"])} keys=${keys}`);
    }
    check(turns.length > 0, "no chat request reached the runtime");
    for (const t of turns) {
      check(t.body["model"] === model, `the runtime was asked for ${String(t.body["model"])}, not ${model}`);
      const foreign = ANTHROPIC_ONLY.filter((k) => k in t.body);
      check(foreign.length === 0, `the runtime was sent ${foreign.join(", ")}, which it does not speak`);
      check(t.status === 200, `the runtime answered ${t.status}`);
    }
  },
};

if (import.meta.main) await runVerb("runtime_head.ts", verbs);
