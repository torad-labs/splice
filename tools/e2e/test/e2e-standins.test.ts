// The stand-ins the e2e journeys rest on, each driven the way its journey drives it. A stand-in that accepts what the
// real peer refuses, or a reader that accepts the wrong answer, turns a broken product green.
import { afterAll, expect, test } from "bun:test";
import { randomUUID } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { waitForDaemonHealth } from "../src/lib/private-daemon.ts";
import { connectReviews } from "../src/lib/reviews-client.ts";
import { PROFILES, startStandIn } from "../src/lib/signin-standin.ts";
import { FolderMcp } from "../src/mods/folder-fixtures.ts";
import { ModRun } from "../src/mods/run.ts";

const e2e = join(import.meta.dir, "..");
const dir = mkdtempSync(join(tmpdir(), "e2e-standins-"));
afterAll(() => rmSync(dir, { recursive: true, force: true }));

const bun = (args: string[], env: Record<string, string> = {}, stdin: "ignore" | Blob = "ignore") =>
  Bun.spawn([process.execPath, ...args], { cwd: dir, env: { HOME: dir, ...env }, stdin, stdout: "pipe", stderr: "pipe" });
async function finished(child: ReturnType<typeof bun>) {
  const [code, stdout, stderr] = await Promise.all([
    child.exited, new Response(child.stdout).text(), new Response(child.stderr).text(),
  ]);
  return { code, stdout, stderr };
}
const loopback = (fetch: (req: Request) => Response | Promise<Response>) => Bun.serve({ hostname: "127.0.0.1", port: 0, fetch });

test("an inherited property name is not an e2e verb", async () => {
  const { code, stderr } = await finished(bun([join(e2e, "index.ts"), "constructor"]));
  expect(code).toBe(2);
  expect(stderr).toContain('no such verb "constructor"');
});

test("the loopback head answers messages and token counts to POST alone", async () => {
  const ready = join(dir, "ready");
  const child = bun([join(e2e, "fixtures/loopback_control.ts"), "--record", join(dir, "record"), "--ready-file", ready]);
  try {
    await child.stdout.getReader().read();
    const head = `http://127.0.0.1:${/HEAD=(\d+)/.exec(readFileSync(ready, "utf8"))![1]}`;
    const status = async (method: string, path: string) => (await fetch(head + path, { method, body: "{}" })).status;
    for (const path of ["/v1/messages", "/v1/messages/count_tokens"]) {
      expect(await status("POST", path)).toBe(200);
      expect(await status("PUT", path)).toBe(404);
      expect(await status("DELETE", path)).toBe(404);
    }
  } finally {
    child.kill();
    await child.exited;
  }
});

test("the over-long-tool server answers no notification and quotes a refused name as it was sent", async () => {
  const log = join(dir, "mcp.jsonl");
  const lines = [
    { method: "ping" }, { method: "tools/list" }, { id: 0, method: "ping" },
    { id: 1, method: "tools/call", params: { name: 'a"b' } },
  ].map(message => JSON.stringify({ jsonrpc: "2.0", ...message }) + "\n").join("");
  const { code, stdout } = await finished(
    bun([join(e2e, "fixtures/mcp_overlong_tool_server.ts")], { SPLICE_E2E_MCP_LOG: log }, new Blob([lines])));
  expect(code).toBe(0);
  const replies = stdout.trim().split("\n").map(line => JSON.parse(line));
  expect(replies.map(reply => reply.id)).toEqual([0, 1]);
  expect(replies[1].error.message).toBe(`no such tool: 'a"b'`);
  const served = readFileSync(log, "utf8").trim().split("\n").map(line => JSON.parse(line).method);
  expect(served).toEqual(["ping", "tools/list", "ping", "tools/call"]);
});

test("a daemon whose health says ok in any way but true is not healthy", async () => {
  const daemon = loopback(() => Response.json({ ok: "false", pid: process.pid }));
  try {
    const started = waitForDaemonHealth({ pid: process.pid, exitCode: null, signalCode: null }, daemon.port!, 400);
    await expect(started).rejects.toThrow("did not become healthy");
  } finally {
    daemon.stop(true);
  }
});

test("a health answer that never ends is asked again", async () => {
  let asked = 0;
  const daemon = loopback(() => ++asked === 1
    ? new Response(new ReadableStream({ start(c) { c.enqueue(Buffer.from("{")); } }))
    : Response.json({ ok: true, readyHeads: 0, pid: 7 }));
  const run = new ModRun(daemon.port!);
  try {
    expect((await run.health()).pid).toBe(7);
  } finally {
    daemon.stop(true);
    rmSync(run.home.root, { recursive: true, force: true });
  }
}, 15_000);

const BOARD = { uri: "ui://reviews/board", mimeType: "text/html;profile=mcp-app" };
type Rpc = { id?: number; method: string };
/** A hosted MCP server; [read] answers resources/read. */
function mcp(read: () => object | Promise<object>) {
  mkdirSync(join(dir, "mcp-hub"), { recursive: true });
  writeFileSync(join(dir, "mcp-hub/access-key"), "standin-key\n");
  const server = loopback(async req => {
    const { id, method } = await req.json() as Rpc;
    if (id === undefined) return new Response(null, { status: 202 });
    const result = method === "initialize" ? { protocolVersion: "2025-11-25", serverInfo: { name: "reviews" } }
      : method === "tools/list" ? { tools: [{ name: "probe" }] }
      : method === "tools/call" ? { content: [{ type: "resource_link", ...BOARD }] }
      : method === "resources/list" ? { resources: [BOARD] }
      : await read();
    return Response.json({ jsonrpc: "2.0", id, result }, { headers: { "mcp-session-id": "standin" } });
  });
  const run = { home: { state: dir }, daemon: { url: server.url.origin } } as unknown as ModRun;
  return { server, run };
}

test("two reviews reads in flight each accept their own reply", async () => {
  let reads = 0;
  const { server, run } = mcp(async () => {
    const n = ++reads;
    if (n === 1) await Bun.sleep(100);
    return { contents: [{ ...BOARD, text: "view " + n }] };
  });
  try {
    const reviews = await connectReviews(run);
    expect((await Promise.all([reviews.read(), reviews.read()])).sort()).toEqual(["view 1", "view 2"]);
  } finally {
    server.stop(true);
  }
});

test("another resource's text is not the view that was asked for", async () => {
  let uri = BOARD.uri;
  const { server, run } = mcp(() => ({ contents: [{ ...BOARD, uri, text: "alpha view" }] }));
  try {
    const client = await FolderMcp.open(run, "reviews");
    expect(await client.view(BOARD.uri)).toBe("alpha view");
    uri = "ui://reviews/other";
    await expect(client.view(BOARD.uri)).rejects.toThrow("answered another resource");
  } finally {
    server.stop(true);
  }
});

const frame = (type: string, fields = {}, name = type) => `event: ${name}\ndata: ${JSON.stringify({ type, ...fields })}\n\n`;
const answer = (stopName?: string) => new Response(
  frame("message_start", { message: { id: "m", role: "assistant" } }) +
  frame("content_block_start", { index: 0, content_block: { type: "text", text: "" } }) +
  frame("content_block_delta", { index: 0, delta: { type: "text_delta", text: "hello" } }) +
  frame("content_block_stop", { index: 0 }) + frame("message_delta", { delta: { stop_reason: "end_turn" } }) +
  frame("message_stop", {}, stopName), { headers: { "content-type": "text/event-stream" } });

test("the fake Claude client fails on an event whose name is not its data's type", async () => {
  let stopName: string | undefined;
  const gateway = loopback(() => answer(stopName));
  const turn = () => finished(bun([join(e2e, "src/mods/fake-claude.ts"), "-p", "--session-id", randomUUID()], {
    ANTHROPIC_BASE_URL: gateway.url.origin, ANTHROPIC_MODEL: "m", ANTHROPIC_CUSTOM_HEADERS: "x-splice-launch-owner: test",
    MOD_E2E_PROMPTS: '["hi"]',
  }));
  try {
    const good = await turn();
    expect(good.code, good.stderr).toBe(0);
    expect(JSON.parse(good.stdout).answers[0].text).toBe("hello");
    stopName = "error";
    const bad = await turn();
    expect(bad.code).not.toBe(0);
    expect(bad.stderr).toContain("an SSE event's name differs from its data's type");
  } finally {
    gateway.stop(true);
  }
});

test("the wire client runs only the SessionStart hooks whose matcher is this start", async () => {
  const gateway = loopback(() => answer());
  const ran = join(dir, "hooks-ran");
  const group = (says: string, matcher?: string) =>
    ({ ...(matcher ? { matcher } : {}), hooks: [{ type: "command", command: `echo ${says} >> '${ran}'` }] });
  const settings = JSON.stringify({ hooks: { SessionStart: [group("startup", "startup"), group("resume", "resume"), group("any")] } });
  const sid = randomUUID();
  try {
    for (const [flag, expected] of [["--session-id", "startup\nany\n"], ["--resume", "resume\nany\n"]] as const) {
      const { code, stderr } = await finished(bun(
        [join(e2e, "src/matrix/real-wire-claude.ts"), flag, sid, "--settings", settings, "-p", "hi"],
        { ANTHROPIC_BASE_URL: gateway.url.origin }));
      expect(code, stderr).toBe(0);
      expect(readFileSync(ran, "utf8")).toBe(expected);
      rmSync(ran);
    }
  } finally {
    gateway.stop(true);
  }
});

test("the sign-in stand-in exchanges only the callback's code and answers only its own inference endpoint", async () => {
  const standIn = startStandIn(PROFILES["chatgpt-oauth"]!);
  try {
    const { accessToken, refreshToken } = standIn.mintNext("a");
    const token = async (form: Record<string, string>) => {
      const res = await fetch(standIn.baseUrl + "/oauth/token", { method: "POST", body: new URLSearchParams(form) });
      return { status: res.status, access: (await res.json() as { access_token?: string }).access_token };
    };
    expect(await token({ grant_type: "authorization_code", code: "wrong" })).toEqual({ status: 400, access: undefined });
    expect(await token({ grant_type: "authorization_code", code: "synthetic-auth-code" })).toEqual({ status: 200, access: accessToken });
    expect(await token({ grant_type: "refresh_token", refresh_token: refreshToken })).toEqual({ status: 200, access: accessToken });

    const infer = async (method: string, path: string) => (await fetch(standIn.baseUrl + path, {
      method, body: "{}", headers: { authorization: `Bearer ${accessToken}` },
    })).status;
    expect(await infer("PUT", "/v1/responses")).toBe(404);
    expect(await infer("POST", "/v1/messages")).toBe(404);
    expect(standIn.seenCredentials()).toEqual([]);
    expect(await infer("POST", "/backend-api/codex/responses")).toBe(200);
    expect(standIn.seenCredentials()).toEqual([accessToken]);
  } finally {
    standIn.stop();
  }
});
