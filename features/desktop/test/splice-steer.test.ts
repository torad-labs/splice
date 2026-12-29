// The mod that brings a peer's message into a running project chat, driven by a stand-in for Claude Code against a
// mailbox over HTTP that keeps one waiter for a session, as Splice's does: a newer request sends the older one away.
import { expect, test } from "bun:test";
import type { Register } from "claude-code";
import { register } from "../src/main/resources/splice-steer/register.ts";

type On = Parameters<Register>[0];
type Hook = (engine: unknown, event: unknown, next: (event: unknown) => Promise<unknown>) => Promise<unknown>;

test("a request that a finished turn was still preparing does not take the next turn's message", async () => {
  const secondTurnWaits = Promise.withResolvers<void>();
  const oldRequestArrived = Promise.withResolvers<void>();
  const outcome = Promise.withResolvers<string>();
  const waiters: ((response: Response) => void)[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const path = new URL(request.url).pathname;
      if (path === "/receipt") {
        const { status } = await request.json() as { status: string };
        outcome.resolve(status);
      }
      if (path !== "/next") return new Response(null, { status: 204 });
      const older = waiters.at(-1);
      const answer = new Promise<Response>(resolve => {
        waiters.push(resolve);
      });
      if (older) oldRequestArrived.resolve();
      else secondTurnWaits.resolve();
      older?.(new Response(null, { status: 204 }));
      return answer;
    },
  });
  const firstRead = Promise.withResolvers<void>();
  let reads = 0;
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/session-1.jsonl" }) },
    fs: {
      read: async () => {
        if (++reads === 1) await firstRead.promise;
        return "authorization: Bearer test";
      },
    },
    clock: { sleep: (ms: number) => Bun.sleep(ms) },
    prompt: { submit: async ({ text }: { text: string }) => outcome.resolve(`entered the chat: ${text}`) },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const response = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: response.ok, status: response.status, text: await response.text() };
      },
    },
  };
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const run = (event: string, input: object, next: () => Promise<unknown> = async () => undefined) =>
    hooks.get(event)!(engine, input, next);
  try {
    await run("turn.start", { turnId: "one" });
    await run("turn.complete", {});
    await run("turn.start", { turnId: "two" });
    await secondTurnWaits.promise;
    const tool = run("tool.call", {}, () => outcome.promise);
    firstRead.resolve();
    // Long enough for the finished turn's request to come, if it sends one.
    await Promise.race([oldRequestArrived.promise, Bun.sleep(200)]);
    waiters.at(-1)!(Response.json({ id: "message-1", text: "hello" }));
    expect(await outcome.promise).toBe("entered the chat: hello");
    await tool;
  } finally {
    await run("turn.complete", {});
    server.stop(true);
  }
});
