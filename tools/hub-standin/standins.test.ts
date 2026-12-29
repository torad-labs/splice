// What the two stdio stand-ins answer to a tool they do not have, asked over their real stdin and stdout. A stand-in that
// takes any name for its counter hides a front or holder that corrupted the name on the way.
import { afterEach, expect, test } from "bun:test";
import { type ChildProcessByStdio, spawn } from "node:child_process";
import { join } from "node:path";
import { createInterface } from "node:readline";
import type { Readable, Writable } from "node:stream";

interface Answer {
  readonly id?: number;
  readonly result?: { readonly tools?: { readonly name: string }[]; readonly content?: { readonly text: string }[] };
  readonly error?: { readonly code: number; readonly message: string };
}

let server: ChildProcessByStdio<Writable, Readable, null>;
afterEach(() => { server.kill(); });

function start(file: string): (id: number, method: string, params?: object) => Promise<Answer> {
  server = spawn(process.execPath, [join(import.meta.dir, file)], { stdio: ["pipe", "pipe", "inherit"] });
  const waiting = new Map<number, (answer: Answer) => void>();
  createInterface({ input: server.stdout }).on("line", (line) => {
    const answer = JSON.parse(line) as Answer;
    if (answer.id !== undefined) waiting.get(answer.id)?.(answer);
  });
  return (id, method, params) => new Promise((done) => {
    waiting.set(id, done);
    server.stdin.write(`${JSON.stringify({ jsonrpc: "2.0", id, method, params })}\n`);
  });
}

test("the counter refuses an unknown tool by naming every tool it lists", async () => {
  const ask = start("counter.ts");
  const tools = (await ask(1, "tools/list")).result?.tools?.map((tool) => tool.name);
  expect(tools).toEqual(["count", "capture", "rpc_error"]);
  expect((await ask(2, "tools/call", { name: "missing" })).error).toEqual({
    code: -32602, message: "The stand-in exposes only count, capture, rpc_error",
  });
});

test("the holding server counts only calls to count", async () => {
  const ask = start("holding.ts");
  expect((await ask(1, "tools/call", { name: "cout" })).error?.code).toBe(-32602);
  expect((await ask(2, "tools/call", { name: "count" })).result?.content?.[0]?.text).toBe("1");
});
