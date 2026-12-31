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
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, run: () => void) => queueMicrotask(run) },
    tool: { list: async () => [] },
    prompt: {
      submit: async ({ text, asUser }: { text: string; asUser?: true }) =>
        outcome.resolve(asUser === undefined ? `entered the chat: ${text}` : "unexpected asUser for peer mail"),
    },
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
    await run("turn.start", { turnId: "one", text: "" });
    await run("turn.complete", {});
    await run("turn.start", { turnId: "two", text: "" });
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

test("a late Stop cannot cut the next turn", async () => {
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const first = Promise.withResolvers<Response>();
  const second = Promise.withResolvers<Response>();
  const waiting = Promise.withResolvers<void>();
  const ended = Promise.withResolvers<string>();
  const stopped: string[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const { pathname, searchParams } = new URL(request.url);
      if (pathname === "/next" && searchParams.get("controls") === "1") {
        if (searchParams.get("turn") === "one") {
          waiting.resolve();
          return first.promise;
        }
        return second.promise;
      }
      if (pathname === "/project") {
        const body = await request.json() as { turn: string; event: string };
        if (body.event === "abort") ended.resolve(body.turn);
      }
      return new Response(null, { status: 204 });
    },
  });
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/child.jsonl" }) },
    fs: { read: async () => "authorization: Bearer test" },
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, run: () => void) => queueMicrotask(run) },
    tool: { list: async () => [] },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const res = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: res.ok, status: res.status, text: await res.text() };
      },
    },
    turn: {
      abort: async ({ turnId }: { turnId: string }) => {
        stopped.push(turnId);
        await run("turn.complete", { turnId, isAborted: true });
      },
    },
  };
  const run = (event: string, input: unknown): Promise<unknown> => hooks.get(event)!(engine, input, async e => e);
  try {
    await run("turn.start", { turnId: "one", text: "" });
    await waiting.promise;
    await run("turn.complete", { turnId: "one" });
    await run("turn.start", { turnId: "two", text: "" });
    first.resolve(Response.json({ stopTurn: "one" }));
    second.resolve(Response.json({ stopTurn: "two" }));
    expect(await ended.promise).toBe("two");
    expect(stopped).toEqual(["two"]);
  } finally {
    server.stop(true);
  }
});

test("if the CLI rejects Stop the mod reports that turn, then continues taking mail", async () => {
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const idle = Promise.withResolvers<Response>();
  const refusal = Promise.withResolvers<unknown>();
  const delivered = Promise.withResolvers<unknown>();
  const inbox = [
    Response.json({ stopTurn: "busy" }),
    Response.json({ id: "signed", text: "still here", asUser: true }),
  ];
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const path = new URL(request.url).pathname;
      if (path === "/next") return inbox.shift() ?? idle.promise;
      if (path === "/project") {
        const report = await request.json() as { event: string };
        if (report.event === "stop_failed") refusal.resolve(report);
      }
      if (path === "/idle") idle.resolve(new Response(null, { status: 204 }));
      return new Response(null, { status: 204 });
    },
  });
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/main.jsonl" }) },
    fs: { read: async () => "authorization: Bearer test" },
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, run: () => void) => queueMicrotask(run) },
    tool: { list: async () => [] },
    turn: { abort: async () => { throw new Error("not the current turn"); } },
    prompt: { submit: async (message: unknown) => delivered.resolve(message) },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const res = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: res.ok, status: res.status, text: await res.text() };
      },
    },
  };
  const run = (event: string, next: () => Promise<unknown> = async () => undefined) =>
    hooks.get(event)!(engine, { turnId: "busy", text: "" }, next);
  try {
    await run("turn.start");
    expect(await refusal.promise).toEqual({ session: "main", turn: "busy", event: "stop_failed" });
    await run("tool.call", () => delivered.promise);
    expect(await delivered.promise).toEqual({ text: "still here", asUser: true, wait: false });
    await run("turn.complete");
  } finally {
    idle.resolve(new Response(null, { status: 204 }));
    server.stop(true);
  }
});

test.each(["chosen", "desk", "late"])("a %s decision uses its own signed ticket and native tool", async scenario => {
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const author = Promise.withResolvers<unknown>();
  const idle = Promise.withResolvers<Response>();
  const ready = Promise.withResolvers<void>();
  const receipt = Promise.withResolvers<string>();
  const confirmation = {
    target: "local_chat", step: "toolu_splice_card_one",
    card: { id: "cmsg_exact", revision: "v1", kind: "choice", choice: 1 },
  };
  const ticket = "project:option:ticket";
  const inbox = [Response.json({ id: ticket, text: "Choose green", asUser: true, confirmation })];
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const path = new URL(request.url).pathname;
      if (path === "/next") return inbox.shift() ?? idle.promise;
      if (path === "/idle") idle.resolve(new Response(null, { status: 204 }));
      if (path === "/receipt") receipt.resolve(((await request.json()) as { status: string }).status);
      if (path === "/project") {
        const event = await request.json() as Record<string, unknown>;
        if (event.event === "ready") {
          expect(event).toEqual({ event: "ready", session: "cli", turn: "wake", token: ticket, confirmation });
          ready.resolve();
        }
        if (event.event === "confirm" && scenario !== "desk") return Response.json({ token: ticket });
      }
      return new Response(null, { status: 204 });
    },
  });
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/cli.jsonl" }) },
    fs: { read: async () => "authorization: Bearer test" },
    tool: { list: async () => [] },
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, run: () => void) => queueMicrotask(run) },
    prompt: { submit: async (input: unknown) => author.resolve(input) },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const res = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: res.ok, status: res.status, text: await res.text() };
      },
    },
  };
  const run = (event: string, input: unknown, next: () => Promise<unknown> = async () => undefined) =>
    hooks.get(event)!(engine, input, next);
  try {
    await run("turn.start", { turnId: "wake", text: "" });
    await ready.promise;
    const close = {
      tool: "mcp__session_info__close_decision", tool_use_id: "toolu_splice_card_one",
      message_id: "cmsg_exact", chose: 1,
    };
    await run("tool.call", { tool: "mcp__session_info__send_message", tool_use_id: "toolu_rearm" });
    const call = scenario === "late" ? { tool: "ToolSearch", tool_use_id: confirmation.step } : close;
    const outcome = await run("tool.call", call, async () => "native result");
    if (scenario === "desk") {
      expect(outcome).toHaveProperty("deny");
    } else {
      expect(outcome).toBe("native result");
      expect(await author.promise).toEqual({ text: "Choose green", asUser: true, wait: false });
    }
    await run("turn.complete", {});
    expect(await receipt.promise).toBe(scenario === "desk" ? "missed" : "entered");
  } finally {
    server.stop(true);
  }
});

test.each(["session.start", "turn.start"])("%s keeps signed prompts and idle thread mail separate", async start => {
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const inbox = [Response.json({ id: "signed", text: "my own words", asUser: true })];
  const idle = Promise.withResolvers<Response>();
  const entered = Promise.withResolvers<void>();
  const prompts: unknown[] = [];
  const delivered: unknown[] = [];
  const reports: unknown[] = [];
  const scheduled: Array<() => Promise<void>> = [];
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const path = new URL(request.url).pathname;
      if (path === "/next") return inbox.shift() ?? idle.promise;
      if (path === "/idle") idle.resolve(new Response(null, { status: 204 }));
      if (path === "/thread") {
        const body = await request.json() as { id?: string; session: string; refused?: boolean };
        if (!body.id && body.session === "main-cli") {
          return Response.json({ id: "ticket", thread: "local_thread", text: "from another session" });
        }
        reports.push({ id: body.id, session: body.session, refused: body.refused });
      }
      return new Response(null, { status: 204 });
    },
  });
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/main-cli.jsonl", state: { status: "busy" } }) },
    fs: { read: async () => "authorization: Bearer test" },
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, fn: () => Promise<void>) => scheduled.push(fn) },
    tool: { list: async () => [{ name: "mcp__session_info__send_message" }] },
    mcp: {
      call: async (server: string, name: string, args: unknown) => {
        delivered.push({ server, name, args });
        return { isError: false };
      },
    },
    prompt: {
      submit: async (options: unknown) => {
        prompts.push(options);
        entered.resolve();
      },
    },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const response = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: response.ok, status: response.status, text: await response.text() };
      },
    },
  };
  const run = (event: string, nextHook: () => Promise<unknown> = async () => undefined) =>
    hooks.get(event)!(engine, event === "turn.start" ? { turnId: "one", text: "" } : {}, nextHook);
  try {
    await run(start);
    await run("tool.call", () => entered.promise);
    await run("turn.complete");
    // The thread listener belongs to the warm coordinator, not the turn that just ended.
    await scheduled.shift()!();
    expect(prompts).toEqual([{ text: "my own words", asUser: true, wait: false }]);
    expect(delivered).toEqual([{
      server: "session_info", name: "send_message", args: { session_id: "local_thread", message: "from another session" },
    }]);
    expect(reports).toEqual([{ id: "ticket", session: "main-cli", refused: false }]);
  } finally {
    server.stop(true);
  }
});

test("a displaced submit and held card cannot be confirmed or block the successor's tool", async () => {
  const hooks = new Map<string, Hook>();
  register(((event: string, hook: Hook) => hooks.set(event, hook)) as unknown as On);
  const firstReady = Promise.withResolvers<void>();
  const nextReady = Promise.withResolvers<void>();
  const idle = Promise.withResolvers<Response>();
  const receipts = new Map<string, string[]>();
  const settled = Promise.withResolvers<void>();
  const events: string[] = [];
  const submitted: string[] = [];
  const pending = [
    { id: "native:first", text: "one" },
    { id: "project:card", text: "held", confirmation: { step: "reserved", card: { id: "choice" } } },
  ];
  let second = true;
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const { pathname, searchParams } = new URL(request.url);
      if (pathname === "/next") {
        if (searchParams.get("turn") === "A") {
          const item = pending.shift();
          if (item) return Response.json(item);
          firstReady.resolve();
        } else if (second) {
          second = false;
          return Response.json({ id: "native:second", text: "two" });
        } else nextReady.resolve();
        return idle.promise;
      }
      if (pathname === "/project") {
        const report = await request.json() as { event: string; turn: string };
        events.push(report.turn + ":" + report.event);
      }
      if (pathname === "/receipt") {
        const { id, status } = await request.json() as { id: string; status: string };
        receipts.set(id, [...(receipts.get(id) ?? []), status]);
        if (receipts.size === 3) settled.resolve();
      }
      return new Response(null, { status: 204 });
    },
  });
  const engine = {
    session: { info: async () => ({ transcriptPath: "/chats/main.jsonl" }) },
    fs: { read: async () => "authorization: Bearer test" },
    clock: { sleep: (ms: number) => Bun.sleep(ms), after: (_ms: number, run: () => void) => queueMicrotask(run) },
    tool: { list: async () => [] },
    prompt: { submit: async ({ text }: { text: string }) => { submitted.push(text); } },
    http: {
      fetch: async (url: string, init: RequestInit) => {
        const res = await fetch(url.replace("@mailbox@", server.url.origin), init);
        return { ok: res.ok, status: res.status, text: await res.text() };
      },
    },
  };
  const run = (event: string, turnId: string, isAborted = false) =>
    hooks.get(event)!(engine, { turnId, text: "", tool: "Read", tool_use_id: "ordinary", isAborted }, async e => e);
  try {
    await run("turn.start", "A");
    await firstReady.promise;
    await run("tool.call", "A");
    expect(submitted).toEqual(["one"]);
    await run("turn.start", "B");
    await nextReady.promise;
    await run("turn.complete", "A", true);
    await run("tool.call", "B");
    await run("turn.complete", "B");
    await settled.promise;
    expect(submitted).toEqual(["one", "two"]);
    expect(receipts.get("native:first")).toEqual(["unknown"]);
    expect(receipts.get("project:card")).toEqual(["missed"]);
    expect(receipts.get("native:second")).toEqual(["entered"]);
    expect(events).toContain("A:abort");
    expect(events).toContain("B:finish");
  } finally {
    idle.resolve(new Response(null, { status: 204 }));
    server.stop(true);
  }
});
