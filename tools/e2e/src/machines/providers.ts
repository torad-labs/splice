// The providers a machine's Splice talks to. They are the repository's stand-ins, running on the host, each behind a
// recorder that keeps one line per request. No real account, login or key exists anywhere in a row, and the record
// is how a receipt shows that an upgrade sent nothing to a provider on the person's behalf.
import { join } from "node:path";
import type { Subprocess } from "bun";
import { layout } from "../../../gate/src/lib/repo.ts";

export interface Seen {
  readonly at: string;
  readonly provider: string;
  readonly method: string;
  readonly path: string;
  /** The model a turn named, when the request was a turn. */
  readonly model?: string;
  readonly status: number;
  /** What the request was signed with, where a stand-in knows a login: the login as it is now, one that has been replaced, something else, or nothing. */
  readonly auth?: "login" | "stale" | "other" | "none";
}

/** The key the chat stand-in accepts. It opens nothing but the stand-in. */
export const CHAT_KEY = "mock-chat-key";
export const CHAT_MODELS = ["mock-chat", "mock-chat-2"] as const;

async function announcedPort(child: Subprocess<"ignore", "pipe", "inherit">, what: string): Promise<number> {
  const reader = child.stdout.getReader();
  let text = "";
  for (;;) {
    const { value, done } = await reader.read();
    if (value) text += new TextDecoder().decode(value);
    const line = text.split("\n")[0];
    if (text.includes("\n") && line) {
      reader.releaseLock();
      return Number((JSON.parse(line) as { port: number }).port);
    }
    if (done) throw new Error(`machines: the ${what} stand-in exited before it said its port`);
  }
}

export class Providers {
  readonly seen: Seen[] = [];
  private readonly children: Subprocess[] = [];
  private readonly recorders: ReturnType<typeof Bun.serve>[] = [];

  private constructor(private readonly chatKey: string) {}

  /** The port of each provider's recorder, on the host's loopback. */
  readonly ports: Record<string, number> = {};

  /** `chatKey` is the key the machine holds for the chat provider; the recorder swaps it for the stand-in's own, so a machine never holds a key that is written in this repository. */
  static async start(chatKey: string = CHAT_KEY): Promise<Providers> {
    const providers = new Providers(chatKey);
    const { repoRoot } = layout();
    const chat = Bun.spawn([process.execPath, join(repoRoot, "tools/e2e/docker/mock_chat.ts"), "0"], {
      stdin: "ignore", stdout: "pipe", stderr: "inherit",
    });
    providers.children.push(chat);
    providers.record("chat", await announcedPort(chat, "chat"));
    return providers;
  }

  private record(provider: string, upstream: number): void {
    const recorder = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      idleTimeout: 0,
      fetch: async (request) => {
        const url = new URL(request.url);
        const body = request.method === "GET" ? undefined : await request.text();
        const headers = new Headers(request.headers);
        headers.delete("host");
        if (headers.get("authorization") === `Bearer ${this.chatKey}`) headers.set("authorization", `Bearer ${CHAT_KEY}`);
        else if (this.chatKey !== CHAT_KEY) headers.delete("authorization");
        const answer = await fetch(`http://127.0.0.1:${upstream}${url.pathname}${url.search}`, {
          method: request.method, headers, ...(body === undefined ? {} : { body }),
        });
        const model = body ? /"model"\s*:\s*"([^"]+)"/.exec(body)?.[1] : undefined;
        this.seen.push({
          at: new Date().toISOString(), provider, method: request.method, path: url.pathname,
          ...(model ? { model } : {}), status: answer.status,
        });
        return answer;
      },
    });
    this.recorders.push(recorder);
    this.ports[provider] = recorder.port!;
  }

  /** The requests that were turns: what a provider would have billed. */
  turns(from = 0): Seen[] {
    return this.seen.slice(from).filter((seen) => seen.method === "POST" && /\/(chat\/completions|responses|messages)$/.test(seen.path));
  }

  stop(): void {
    for (const recorder of this.recorders) recorder.stop(true);
    for (const child of this.children) child.kill();
  }
}
