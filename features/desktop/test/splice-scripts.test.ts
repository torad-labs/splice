// The mod that runs GPT's scripts inside a Claude Code session, driven by a stand-in for Claude Code and for Splice.
import { expect, test } from "bun:test";
import { AsyncLocalStorage } from "node:async_hooks";
import type { Register } from "claude-code";
import { register } from "../src/main/resources/splice-scripts/register.ts";

type On = Parameters<Register>[0];
type Call = { tool: string; input: Record<string, unknown> };
type Hook = (engine: unknown, event: unknown, next: unknown) => Promise<{ result: unknown }>;

const SCRIPT = "mcp__splice-scripts__run";
const runId = (level: number) => `00000000-0000-4000-8000-${String(level).padStart(12, "0")}`;

/** A Claude Code session with the mod loaded. Each script runs the skill one level down, whose agent answers with a
 *  script of its own; the deepest one reads a file. */
class Session {
  readonly #hooks: Hook[] = [];
  // Claude Code's rule for `$`: a call made inside a hook skips that hook and runs every other, the same mod's too.
  readonly #busy = new AsyncLocalStorage<readonly Hook[]>();
  readonly #results = new Map<string, PromiseWithResolvers<string>>();

  constructor(readonly levels: number) {
    const on = (event: string, matcher: unknown, hook?: Hook) => {
      if (event === "tool.run" && hook && (matcher as { tool: string }).tool === SCRIPT) this.#hooks.push(hook);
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
    clock: { sleep: async () => undefined },
    agent: { call: async ({ tool, input }: Call) => ({ text: tool === "Skill" ? await this.script(Number(input.args)) : "beta" }) },
    http: { fetch: async (url: string, init: { body: string }) => ({ ok: true, status: 200, text: await this.#step(url, init.body) }) },
  };

  /** Splice's side: a script's first request gets its one call, and the next one waits for that call's result. */
  async #step(url: string, body: string): Promise<string> {
    const run = url.slice(url.lastIndexOf("/") + 1);
    const { results } = JSON.parse(body) as { results?: { text: string }[] };
    const held = this.#results.get(run);
    if (results?.[0]) held?.resolve(results[0].text);
    if (held) return JSON.stringify({ done: `script(${await held.promise})` });
    this.#results.set(run, Promise.withResolvers());
    const level = Number(run.slice(-12));
    const call = level < this.levels
      ? { id: "a", name: "Skill", input: { skill: "code-review", args: String(level + 1) } }
      : { id: "a", name: "Read", input: { file_path: "two.txt" } };
    return JSON.stringify({ calls: [call] });
  }
}

test("a script's own call reaches the session", async () => {
  expect(await new Session(1).script(1)).toBe("script(beta)");
});

test("a skill that a script runs can run scripts of its own, and so can the skills under it", async () => {
  expect(await new Session(2).script(1)).toBe("script(script(beta))");
  expect(await new Session(5).script(1)).toBe("script(script(script(script(script(beta)))))");
});
