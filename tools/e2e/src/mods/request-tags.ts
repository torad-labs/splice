// Real scratch daemon, launch recipes, client and control routes, Bun mods. Only the upstream is a stand-in.
import assert from "node:assert/strict";
import { closeSync, constants, cpSync, existsSync, openSync, readFileSync, readSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { freePort } from "../../../console-own/splice.ts";
import type { RequestTagged } from "../../../../mods/contract/index.ts";
import { ModRun, SECRET_HEADERS, until } from "./run.ts";

const source = join(import.meta.dir, "../../../../mods/requesttags");
const session = crypto.randomUUID();
const episode = crypto.randomUUID();
const tags = { session_id: session, episode_id: episode, task: "code", phase: "implement", role: "worker" };
const proof = "x-splice-mod-proof";
const tagPath = (name: string, pid = process.pid) => `/api/mods/${name}/request-tags/${pid}`;
const path = tagPath("requesttags");
const run = new ModRun(await freePort());
const api = run.daemon.api.bind(run.daemon);
type Row = RequestTagged & { source: "splice" };

function reader(name: string) {
  const fifo = join(run.data(name), "events.fifo");
  assert.equal(Bun.spawnSync(["mkfifo", "-m", "600", fifo]).exitCode, 0);
  const fd = openSync(fifo, constants.O_RDWR | constants.O_NONBLOCK);
  const rows: Row[] = [];
  const bytes = Buffer.alloc(16384);
  function read() {
    try {
      const n = readSync(fd, bytes, 0, bytes.length, null);
      for (const line of bytes.toString("utf8", 0, n).split("\n").filter(Boolean)) rows.push(JSON.parse(line));
    } catch (e) {
      if ((e as NodeJS.ErrnoException).code !== "EAGAIN") throw e;
    }
    return rows;
  }
  return { read, close: () => closeSync(fd) };
}

async function consoleKey() {
  const code = await api("/api/console/code", { method: "POST", body: "{}" });
  assert.equal(code.status, 200);
  const exchange = await fetch(run.daemon.url + "/api/console/key", {
    method: "POST", headers: { "content-type": "application/json" }, body: await code.text(),
  });
  assert.equal(exchange.status, 200);
  const { key } = await exchange.json() as { key: string };
  assert.ok(key);
  return key;
}

async function launch(modsOff?: string, browserKey?: string) {
  const route = "/launch/claude-acme";
  const init = {
    method: "POST", body: JSON.stringify({ launch: String(process.pid), cwd: run.home.work,
      args: ["--session-id", session], labels: { CONSENT: "true", EPISODE_ID: "spoof", TASK: "private-label" }, modsOff }),
  };
  const response = browserKey
    ? await fetch(run.daemon.url + route, {
      ...init, headers: { authorization: "Bearer " + browserKey, "content-type": "application/json" },
    })
    : await api(route, init);
  assert.equal(response.status, 200);
  const { env } = await response.json() as { env: Record<string, string> };
  const url = new URL(env.ANTHROPIC_BASE_URL! + "/v1/messages");
  assert.equal(url.hostname, "127.0.0.1");
  const headers = new Headers({ authorization: "Bearer " + env.ANTHROPIC_AUTH_TOKEN, "content-type": "application/json" });
  for (const line of env.ANTHROPIC_CUSTOM_HEADERS!.split("\n")) {
    const index = line.indexOf(":");
    if (index > 0) headers.set(line.slice(0, index), line.slice(index + 1).trim());
  }
  assert.ok(headers.has("x-splice-launch-owner"));
  const turn = async (id: string, extra: Record<string, string> = {}) => {
    const response = await fetch(url, {
      method: "POST", headers: { ...Object.fromEntries(headers), "x-claude-code-session-id": id, ...extra },
      body: JSON.stringify({
        model: env.ANTHROPIC_MODEL, max_tokens: 256, stream: true,
        metadata: { user_id: JSON.stringify({ session_id: id }), consent: true, episode_id: "spoof" },
        tools: [{ name: "Bash", description: "private-description", input_schema: { type: "object" } }],
        messages: [{ role: "user", content: "private-prompt" }],
      }),
    });
    assert.equal(response.status, 200);
    const answer = await response.text();
    assert.match(answer, /message_stop/);
  };
  return { turn, headers };
}

const seen: string[] = [];
const providerBodies = new Set<string>();
let retry = false;
let revoke = false;
const upstream = Bun.serve({ hostname: "127.0.0.1", port: 0, async fetch(req) {
  if (!req.url.endsWith("/chat/completions")) return new Response(null, { status: 404 });
  const text = await req.text();
  providerBodies.add(text);
  seen.push(JSON.stringify(Object.fromEntries(req.headers)) + text);
  if (retry) {
    retry = false;
    if (revoke) assert.equal((await api(path, { method: "DELETE" })).status, 200);
    return Response.json({ error: { message: "private-failure", type: "server_error" } }, { status: 503 });
  }
  const withTool = text.includes("private-description");
  const chunks = withTool ? [
    { role: "assistant", content: "private-answer" },
    { tool_calls: [{ index: 0, id: "private-id", type: "function", function: { name: "Bash", arguments: "" } }] },
    { tool_calls: [{ index: 0, function: { arguments: JSON.stringify({ command: "private-command" }) } }] },
    {},
  ] : [{ role: "assistant", content: "private-answer" }, {}];
  const output = chunks.map((delta, i) => "data: " + JSON.stringify({
    id: "chatcmpl-mock", object: "chat.completion.chunk", model: "mock-chat",
    choices: [{ index: 0, delta, finish_reason: i === chunks.length - 1 ? (withTool ? "tool_calls" : "stop") : null }],
    usage: i === chunks.length - 1 ? { prompt_tokens: 123, completion_tokens: 12, total_tokens: 135 } : null,
  }) + "\n\n").join("");
  return new Response(output + "data: [DONE]\n\n", { headers: { "Content-Type": "text/event-stream" } });
} });

async function ownerLaunch(output: ReturnType<typeof reader>) {
  // The documented shell path: the PID that was authorized survives both execs. The real shim runs a fake client.
  const id = crypto.randomUUID();
  const joinId = crypto.randomUUID();
  const script = 'splice mod tags requesttags "$$" on "$1" "$2" test verify reviewer >&2; ' +
    'exec claude-acme --session-id "$1"';
  const client = Bun.spawn(["/bin/sh", "-ec", script, "sh", id, joinId], {
    cwd: run.home.work,
    env: { ...run.env, MOD_E2E_PROMPTS: JSON.stringify(["private-prompt"]) },
    stdin: "pipe", stdout: "pipe", stderr: "pipe",
  });
  const errors = new Response(client.stderr).text();
  try {
    const answer = await client.stdout.getReader().read();
    if (answer.done) throw new Error(await errors);
    const completed = await until("shell launch tagged", () => output.read().find(
      row => row.episode_id === joinId && row.kind === "turn_complete",
    ));
    assert.equal(completed.phase, "verify");
    assert.equal(completed.role, "reviewer");
  } finally {
    client.stdin.end();
    assert.equal(await client.exited, 0, await errors);
  }
  const resumed = run.client(id, ["private-prompt"], { quiet: true, resume: true });
  await resumed.report;
  await run.stop();
  assert.equal(output.read().filter(row => row.episode_id === joinId && row.kind === "turn_complete").length, 1);
}

// A second real subscription holds its first event in the host before the supplied FIFO writer runs.
async function concurrentDisable(output: ReturnType<typeof reader>) {
  const route = tagPath("another");
  assert.equal((await api(route, { method: "POST", body: JSON.stringify(tags) })).status, 200);
  const active = await launch();
  await active.turn(session);
  await until("handler has the first event", () => existsSync(join(run.data("another"), "entered")) || undefined);
  const disable = async () => {
    const response = await api(route, { method: "DELETE" });
    assert.equal(response.status, 200);
    assert.equal(output.read().length, 1, "disable replied before the released event reached the FIFO");
  };
  await Promise.all([disable(), disable()]);
  await active.turn(session);
}

async function exercise() {
  await run.prepare(join(import.meta.dir, "../../../../app/build/libs/app-all.jar"));
  const config = readFileSync(run.home.config, "utf8").replaceAll(/base_url = "[^"]+"/g,
    'base_url = "http://127.0.0.1:' + upstream.port + '/v1"');
  writeFileSync(run.home.config, config);
  await run.start();
  assert.match(await run.command("mod", "install", source), /Request tags are off/);
  const other = join(run.home.root, "another");
  cpSync(source, other, { recursive: true });
  const manifest = join(other, ".splice-mod/mod.json");
  writeFileSync(manifest, JSON.stringify({ ...JSON.parse(readFileSync(manifest, "utf8")), name: "another" }));
  writeFileSync(join(other, "hooks/hooks.json"), JSON.stringify({ modules: ["./hold.ts", "./register.ts"] }));
  writeFileSync(join(other, "hooks/hold.ts"), `
    import { writeFileSync } from "node:fs";
    export function register(on) {
      on("request.tagged", async (_, event, next) => {
        writeFileSync(process.env.SPLICE_MOD_DATA + "/entered", "");
        await Bun.sleep(1000);
        await next(event);
      });
    }
  `);
  await run.command("mod", "install", other);
  await run.install("recorder");
  const readerA = reader("requesttags");
  const readerB = reader("another");
  try {
    await concurrentDisable(readerB);
    const arm = (body: unknown = tags) => api(path, { method: "POST", body: JSON.stringify(body) });
    const old = await launch();
    assert.ok(!old.headers.has(proof));
    await old.turn(session, { [proof]: crypto.randomUUID() });
    const spoof = await fetch(run.daemon.url + path, { method: "POST", headers: SECRET_HEADERS, body: JSON.stringify(tags) });
    assert.equal(spoof.status, 401);
    for (const invalid of [{ ...tags, consent: true }, { ...tags, phase: "/private/path" },
      { ...tags, episode_id: "private-name" }, { ...tags, role: false }, { ...tags, task: "free text" }]) {
      assert.equal((await arm(invalid)).status, 400);
    }
    await run.command("mod", "tags", "requesttags", String(process.pid), "on",
      session, episode, tags.task, tags.phase, tags.role);
    const browser = await consoleKey();
    assert.ok(!(await launch(undefined, browser)).headers.has(proof));
    const active = await launch();
    const token = active.headers.get(proof);
    assert.ok(token && token !== episode, "browser launch consumed the owner's pending grant");
    assert.ok(!(await launch(undefined, browser)).headers.has(proof));
    assert.equal((await api(tagPath("another"), { method: "DELETE" })).status, 404);
    assert.notEqual((await run.cli("mod", "tags", "requesttag", String(process.pid), "off")).code, 0);
    await old.turn(session);
    await old.turn(session, { [proof]: token });
    await active.turn(crypto.randomUUID());
    await active.turn(session, { [proof]: crypto.randomUUID() });
    await active.turn(session, { "x-claude-code-agent-id": "child" });
    await active.turn(session, { "x-claude-code-parent-agent-id": "parent" });
    await active.turn(session, { "x-claude-code-session-id": crypto.randomUUID() });
    assert.deepEqual(readerA.read(), []);
    retry = true;
    await active.turn(session);
    await until("tagged completion", () => readerA.read().some(row => row.kind === "turn_complete") || undefined);
    const rows = readerA.read().slice();
    assert.deepEqual(rows.map(row => row.kind),
      ["request", "attempt", "response", "attempt", "response", "tool_requested", "turn_complete"]);
    assert.equal(new Set(rows.map(row => row.event_id)).size, rows.length);
    assert.equal(new Set(rows.map(row => row.turn_id)).size, 1);
    assert.equal(new Set(rows.map(row => row.session_id)).size, 1);
    assert.deepEqual(rows.filter(r => r.kind === "response").map(r => [r.attempt, r.status]), [[1, 503], [2, 200]]);
    assert.equal(rows.find(r => r.kind === "tool_requested")?.tool, "shell");
    const end = rows.find(r => r.kind === "turn_complete");
    assert.equal(end?.outcome, "ok");
    assert.equal(end?.usage.output, 12);
    for (const row of rows) {
      assert.ok(row.timestamp_ms > 0 && row.source === "splice" && row.episode_id === episode);
      assert.ok(row.task === "code" && row.phase === "implement" && row.role === "worker");
      if (row.kind !== "turn_complete") {
        assert.equal(row.round, 1);
        assert.ok(rows[0]?.kind === "request" && row.request_id === rows[0].request_id);
        assert.equal(row.model, "other");
      }
    }
    const encoded = JSON.stringify(rows);
    for (const privateValue of ["private-", "spoof", "mock-chat", session, token, run.home.root, "Bearer ", "labels"]) {
      assert.ok(!encoded.includes(privateValue), "private value in the tagged stream");
    }
    await active.turn(session);
    await until("a second independent request", () => readerA.read().filter(row => row.kind === "turn_complete").length === 2 || undefined);
    const second = readerA.read().slice(rows.length);
    assert.ok(second[0]?.kind === "request" && rows[0]?.kind === "request");
    assert.equal(second[0].session_id, rows[0].session_id);
    assert.notEqual(second[0].turn_id, rows[0].turn_id);
    assert.notEqual(second[0].request_id, rows[0].request_id);
    retry = revoke = true;
    await active.turn(session);
    await active.turn(session);
    const next = await launch();
    assert.ok(!next.headers.has(proof));
    await next.turn(session, { [proof]: token });
    assert.equal((await arm()).status, 200);
    const suppressed = await launch("requesttags");
    assert.ok(!suppressed.headers.has(proof));
    await suppressed.turn(session);
    assert.equal((await arm()).status, 200);
    await run.command("mod", "tags", "requesttags", String(process.pid), "off");
    assert.equal((await api(tagPath("requesttags", 1), { method: "POST", body: JSON.stringify(tags) })).status, 400);
    assert.equal(providerBodies.size, 1, "provider body changed");
    await ownerLaunch(readerA);
    const after = readerA.read().slice(rows.length + second.length).filter(row => row.episode_id === episode);
    assert.ok(after.every(row => row.kind === "request" || (row.kind === "attempt" && row.attempt === 1)));
    assert.ok(after.length <= 2);
    assert.deepEqual(readerB.read().map(row => row.kind), ["request"]);
    const ordinary = run.events();
    assert.ok(ordinary.some(event => event.name === "request.send"));
    assert.ok(!ordinary.some(event => event.name === "request.tagged"));
    assert.ok(!JSON.stringify(ordinary).includes(episode) && !JSON.stringify(ordinary).includes(token));
    assert.deepEqual(run.dump("requesttags"), []);
    assert.equal(run.log("requesttags").includes(episode), false);
    assert.ok(seen.length > rows.length && seen.every(wire => !wire.includes(token) && !wire.includes(episode)));
    assert.ok(seen.every(wire => wire.includes("private-prompt") && !wire.includes(proof)));
    console.log("PASS: real CLI/launcher/Mods, consent isolation, two attempts, requested tool, usage, revoke, resume");
  } finally {
    readerA.close();
    readerB.close();
  }
}

try { await exercise(); }
finally { upstream.stop(true); await run.cleanup(); }
