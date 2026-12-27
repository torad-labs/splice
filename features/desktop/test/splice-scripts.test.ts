// The mod that runs GPT's scripts inside a Claude Code session, driven by a stand-in for Claude Code and for Splice.
import { expect, setSystemTime, test } from "bun:test";
import { AsyncLocalStorage } from "node:async_hooks";
import { appendFileSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { Register } from "claude-code";
import { register } from "../src/main/resources/splice-scripts/register.ts";

type On = Parameters<Register>[0];
type Call = { tool: string; input: Record<string, unknown> };
type Hook = (engine: unknown, event: unknown, next: unknown) => Promise<{ result: unknown }>;

const SCRIPT = "mcp__splice-scripts__run";
const runId = (level: number) => `00000000-0000-4000-8000-${String(level).padStart(12, "0")}`;

/** A Claude Code session with the mod loaded. Each script starts the agent one level down, which works in a script of
 *  its own; the deepest one reads a file. */
class Session {
  readonly #hooks: Hook[] = [];
  #readHook: Hook | undefined;
  // Claude Code's rule for `$`: a call made inside a hook skips that hook and runs every other, the same mod's too.
  readonly #busy = new AsyncLocalStorage<readonly Hook[]>();
  readonly #results = new Map<string, PromiseWithResolvers<string>>();

  /** What the script's own calls handed Splice. */
  readonly sent: unknown[] = [];

  /** Runs before each request reaches Splice; one that throws never gets there. */
  reaches: (requests: number) => void = () => undefined;
  requests = 0;
  sleptMs = 0;

  constructor(readonly levels: number, readonly read: { text: string; result?: unknown } = { text: "beta" }) {
    const on = (event: string, matcher: unknown, hook?: Hook) => {
      if (event !== "tool.run" || !hook) return;
      if ((matcher as { tool: string }).tool === SCRIPT) this.#hooks.push(hook);
      if ((matcher as { tool: string }).tool === "Read") this.#readHook = hook;
    };
    register(on as unknown as On);
  }

  async script(level: number): Promise<string> {
    const busy = this.#busy.getStore() ?? [];
    const hook = this.#hooks.find(each => !busy.includes(each));
    if (!hook) return `level ${level}: no hook answered this call`;
    const event = { run: runId(level), tool_use_id: `row-${level}` };
    const next = { signal: new AbortController().signal };
    return String((await this.#busy.run([...busy, hook], () => hook(this.#engine, event, next))).result);
  }

  readonly #engine = {
    fs: { read: async () => "authorization: Bearer test" },
    ui: { invalidate: () => undefined },
    clock: { sleep: async (ms: number) => void (this.sleptMs += ms) },
    agent: { call: async ({ tool, input }: Call) => tool === "Agent" ? { text: await this.script(Number(input.prompt)) } : this.#read() },
    http: {
      fetch: async (url: string, init: { body: string }) => {
        this.reaches(++this.requests);
        return { ok: true, status: 200, text: await this.#step(url, init.body) };
      },
    },
  };

  /** As Claude Code answers a plugin's Read: a hook around the call sees a PDF's page images, the answer does not. */
  async #read(): Promise<object> {
    const result = this.read.result as { pages?: unknown } | undefined;
    const next = Object.assign(async () => this.read, { origin: { plugin: "splice-scripts" } });
    await this.#readHook?.(this.#engine, { tool: "Read" }, next);
    if (!result?.pages) return this.read;
    const { pages: _, ...kept } = result;
    return { ...this.read, result: kept };
  }

  /** Splice's side: a script's first request gets its one call, and the next one waits for that call's result. */
  async #step(url: string, body: string): Promise<string> {
    const run = url.slice(url.lastIndexOf("/") + 1);
    const { results } = JSON.parse(body) as { results?: { text: string }[] };
    const held = this.#results.get(run);
    if (results?.[0]) {
      this.sent.push(results[0]);
      held?.resolve(results[0].text);
    }
    if (held) return JSON.stringify({ done: `script(${await held.promise})` });
    this.#results.set(run, Promise.withResolvers());
    const level = Number(run.slice(-12));
    const call = level < this.levels
      ? { id: "a", name: "Agent", input: { description: "review", prompt: String(level + 1) } }
      : { id: "a", name: "Read", input: { file_path: "two.txt" } };
    return JSON.stringify({ calls: [call] });
  }
}

test("a script's own call reaches the session", async () => {
  expect(await new Session(1).script(1)).toBe("script(beta)");
});

test("an agent that a script starts can run scripts of its own, and so can the agents under it", async () => {
  expect(await new Session(2).script(1)).toBe("script(script(beta))");
  expect(await new Session(5).script(1)).toBe("script(script(script(script(script(beta)))))");
});

/** The one answer Splice gets for a script whose call Claude Code answers with [result]. */
const answerOf = async (result: unknown) => {
  const session = new Session(1, { text: "PDF file read: a.pdf", result });
  await session.script(1);
  return session.sent[0];
};
const source = (media_type: string, data: string) => ({ type: "base64", media_type, data });

test("a whole PDF that a script reads goes to Splice as a document", async () => {
  expect(await answerOf({ type: "pdf", file: { filePath: "a.pdf", base64: "JVBERi0=", originalSize: 5 } })).toEqual({
    id: "a",
    text: "PDF file read: a.pdf",
    images: [{ type: "document", source: source("application/pdf", "JVBERi0=") }],
  });
});

test("the pages of a PDF go to Splice as images, without a page Claude Code could not render", async () => {
  const pages = [{ base64: "one", mediaType: "image/jpeg" }, { base64: "", mediaType: "image/jpeg", error: "too big" }];
  expect(await answerOf({ type: "parts", file: { outputDir: "/tmp/pdf-1", count: 2 }, firstPage: 1, pages })).toEqual({
    id: "a",
    text: "PDF file read: a.pdf",
    images: [{ type: "image", source: source("image/jpeg", "one") }],
  });
});

test("a PDF too large for a script to carry is named as left out", async () => {
  const base64 = "A".repeat(3_600_000);
  expect(await answerOf({ type: "pdf", file: { filePath: "a.pdf", base64, originalSize: 2_700_000 } })).toEqual({
    id: "a",
    text: "PDF file read: a.pdf\n[documents left out: too large for a script to carry]",
  });
});

test("images too large for a script to carry are named as left out", async () => {
  const data = "A".repeat(3_600_000);
  expect(await answerOf({ type: "image", file: { type: "image/png", base64: data } })).toEqual({
    id: "a",
    text: "PDF file read: a.pdf\n[images left out: too large for a script to carry]",
  });
});

test("multi-byte text too large in UTF-8 bytes is truncated cleanly within the byte cap", async () => {
  const cjk = "界".repeat(1_300_000);
  const session = new Session(1, { text: cjk });
  await session.script(1);
  const delivered = session.sent[0] as { id: string; text: string };
  expect(delivered.id).toBe("a");
  expect(delivered.text.endsWith("\n[output truncated: too large for a script to carry]")).toBe(true);
  expect(new TextEncoder().encode(JSON.stringify({ results: [delivered] })).byteLength).toBeLessThanOrEqual(3_500_000);
});

test("a long wait for the next step that is cut off is asked again", async () => {
  const session = new Session(1);
  const began = Date.now();
  session.reaches = requests => {
    if (requests !== 2) return;
    setSystemTime(began + 3 * 60_000);
    throw new Error("the connection dropped");
  };
  try {
    expect(await session.script(1)).toBe("script(beta)");
  } finally {
    setSystemTime();
  }
});

test("a script whose Splice stays away for a minute says so", async () => {
  const session = new Session(1);
  session.reaches = () => {
    throw new Error("connection refused");
  };
  expect(await session.script(1)).toStartWith("Script failed\nSplice could not be reached for a minute.");
  expect(session.sleptMs).toBeGreaterThanOrEqual(60_000);
  expect(session.sleptMs).toBeLessThan(63_000);
});

test("lost result, lost acknowledgement and rejected fallback each leave one edit on disk", async () => {
  for (const loss of ["result", "acknowledgement", "fallback"]) {
    const dir = mkdtempSync(join(tmpdir(), "splice-delivery-"));
    const file = join(dir, "notes.txt");
    const call = { id: "edit-1", name: "Edit", input: { file_path: file } };
    let offered = false;
    let repeated = false;
    let accepted: string | undefined;
    let recipient: string | undefined;
    // The poll still works throughout the outage. Only a missing id can cause a step to be repeated.
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(request) {
        const { results, have, delivery } = await request.json() as {
          results?: { text: string; is_error?: boolean }[]; have?: string[]; delivery?: string;
        };
        const result = results?.[0];
        if (result) {
          if (loss === "acknowledgement") {
            accepted ??= result.text;
            return new Response(null, { status: 503 });
          }
          if (loss === "fallback" && !result.is_error) return new Response(null, { status: 413 });
          if (!repeated) return new Response(null, { status: loss === "result" ? 503 : 422 });
          accepted = result.text;
          return Response.json({});
        }
        if (accepted !== undefined) return Response.json({ done: accepted });
        if (have?.includes(call.id)) return Response.json({});
        if (offered) repeated = true;
        offered = true;
        recipient ??= delivery;
        if (!recipient || recipient !== delivery) return Response.json({ done: "lost delivery identity" });
        return Response.json({ calls: [call] });
      },
    });
    try {
      let script: Hook | undefined;
      register(((event: string, matcher: { tool: string }, hook: Hook) => {
        if (event === "tool.run" && matcher.tool === SCRIPT) script ??= hook;
      }) as unknown as On);
      if (!script) throw new Error("missing script hook");
      const engine = {
        fs: { read: async () => "authorization: Bearer test" },
        ui: { invalidate: () => undefined },
        clock: { sleep: async () => undefined },
        agent: {
          call: async ({ input }: Call) => {
            appendFileSync(String(input.file_path), "edited\n");
            return { text: "saved" };
          },
        },
        http: {
          fetch: async (_url: string, init: RequestInit) => {
            const response = await fetch(server.url, init);
            return { ok: response.ok, status: response.status, text: await response.text() };
          },
        },
      };
      const done = await script(engine, { run: runId(1), tool_use_id: "row-1" }, { signal: new AbortController().signal });
      if (loss === "fallback") expect(done.result).toContain("HTTP 413");
      else expect(done.result).toBe("saved");
      expect(readFileSync(file, "utf8")).toBe("edited\n");
    } finally {
      server.stop(true);
      rmSync(dir, { recursive: true, force: true });
    }
  }
});
