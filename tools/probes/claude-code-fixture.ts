// What claude-code-compaction.ts and claude-code-peer-note.ts share: the plumbing of their local Anthropic backend, the
// end of the client they start, and the sandbox each scenario runs in.
import { spawnSync, type ChildProcess } from "node:child_process";
import { realpathSync } from "node:fs";
import type { IncomingMessage, Server, ServerResponse } from "node:http";
import { recordHandledError } from "../gate/src/lib/handled-error";

const KILL_AFTER_MS = 5_000;

/** The request's body, or an empty one when it is not JSON, recorded under [tag]. */
export async function requestJson(request: IncomingMessage, tag: string): Promise<Record<string, unknown>> {
  const chunks: Buffer[] = [];
  for await (const chunk of request) chunks.push(Buffer.from(chunk));
  try {
    return JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch (err) {
    if (!(err instanceof SyntaxError)) throw err;
    recordHandledError(tag, err);
    return {};
  }
}

export function answer(response: ServerResponse, status: number, value: string, type = "application/json"): void {
  response.writeHead(status, { "Content-Type": type, "Content-Length": Buffer.byteLength(value) });
  response.end(value);
}

/** Answers [body]'s turn with [text], as a stream when it asked for one. */
export function answerMessage(response: ServerResponse, body: Record<string, unknown>, attempt: number, text: string): void {
  const usage = { input_tokens: 100, output_tokens: 10, cache_creation_input_tokens: 0, cache_read_input_tokens: 0 };
  const message = { type: "message", id: "msg_local_" + attempt, role: "assistant",
    model: body.model ?? "claude-sonnet-5", content: [{ type: "text", text }],
    stop_reason: "end_turn", stop_sequence: null, usage };
  if (!body.stream) {
    answer(response, 200, JSON.stringify(message));
    return;
  }
  const events: [string, object][] = [
    ["message_start", { type: "message_start", message: { ...message, content: [], stop_reason: null,
      usage: { ...usage, output_tokens: 0 } } }],
    ["content_block_start", { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } }],
    ["content_block_delta", { type: "content_block_delta", index: 0, delta: { type: "text_delta", text } }],
    ["content_block_stop", { type: "content_block_stop", index: 0 }],
    ["message_delta", { type: "message_delta", delta: { stop_reason: "end_turn", stop_sequence: null },
      usage: { output_tokens: 10 } }],
    ["message_stop", { type: "message_stop" }],
  ];
  const payload = events.map(([type, event]) => "event: " + type + "\ndata: " + JSON.stringify(event) + "\n\n").join("");
  answer(response, 200, payload, "text/event-stream");
}

/** Listens on a loopback port of the kernel's choice. The caller closes [server]. */
export async function listen(server: Server): Promise<number> {
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const address = server.address();
      if (address == null || typeof address === "string") throw new Error("loopback port unavailable");
      resolve(address.port);
    });
  });
}

/** Follows [child] from its spawn on, so that a close nobody waits for yet is not missed. */
export function follow(child: ChildProcess) {
  let ended = false;
  const closed = new Promise<number | null>((resolve) => child.once("close", (code) => {
    ended = true;
    resolve(code);
  }));
  return {
    ended: () => ended,
    /** Waits for the close: SIGTERM after [budgetMs], SIGKILL to a client that ignores it. */
    async end(budgetMs: number): Promise<{ exit: number | null; timedOut: boolean }> {
      let timedOut = false;
      const term = setTimeout(() => {
        timedOut = true;
        child.kill("SIGTERM");
      }, budgetMs);
      const kill = setTimeout(() => child.kill("SIGKILL"), budgetMs + KILL_AFTER_MS);
      const exit = await closed;
      clearTimeout(term);
      clearTimeout(kill);
      return { exit, timedOut };
    },
  };
}

/** The environment a client or a sandbox gets: nothing of the caller's but these. */
export function hostEnv(): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = {};
  for (const key of ["PATH", "LANG", "LC_ALL", "TERM"]) if (process.env[key]) env[key] = process.env[key];
  return env;
}

/** Runs `script client scenario --isolated budgetMs` with no network but its own loopback, and reads the JSON it prints. */
export function runIsolated<R>(script: string, client: string, scenario: string, budgetMs: number): R | { error: string } {
  const run = spawnSync("bwrap", [
    "--unshare-net", "--ro-bind", "/", "/", "--tmpfs", "/tmp", "--dev-bind", "/dev", "/dev",
    "--proc", "/proc", "--chdir", "/tmp", "--setenv", "HOME", "/tmp", "--",
    realpathSync(process.execPath), script, client, scenario, "--isolated", String(budgetMs),
  ], { env: hostEnv(), encoding: "utf8", timeout: budgetMs + 20_000 });
  if (run.status !== 0) return { error: String(run.stderr ?? run.error).slice(-300) };
  return JSON.parse(run.stdout) as R;
}
