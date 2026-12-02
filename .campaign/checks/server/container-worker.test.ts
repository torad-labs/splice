// Credential-free Linux lifecycle proof: a shipped launcher and real JVMs inherit one owner-held listener set.
import { expect, test } from "bun:test";
import { spawn, type ChildProcess } from "node:child_process";
import { closeSync, constants, copyFileSync, existsSync, linkSync, mkdirSync, openSync, readFileSync, readdirSync, renameSync, writeFileSync } from "node:fs";
import { createConnection, type Socket } from "node:net";
import { join } from "node:path";
import { health, servingPid } from "./lib/handover.ts";
import { Splice, freePort, jar, json, mockHead, until } from "./lib/harness.ts";
import { Upstream } from "./lib/upstream.ts";

const command = "claude-container";
const model = "mock-model";
const person = "person@example.com";

function acquireSocket(port: number): Promise<Socket> {
  return new Promise((resolve, reject) => {
    const socket = createConnection(port, "127.0.0.1");
    socket.once("error", reject);
    socket.setTimeout(20_000, () => socket.destroy(new Error("HTTP socket did not finish")));
    socket.once("connect", () => resolve(socket));
  });
}

function responseOn(socket: Socket): Promise<string> {
  return new Promise((resolve, reject) => {
    let bytes = "";
    socket.setEncoding("utf8");
    socket.on("data", (chunk) => bytes += chunk);
    socket.once("end", () => resolve(bytes));
    socket.once("error", reject);
  });
}

function activate(s: Splice, releases: string, team: number, head: number): ChildProcess {
  const env = { ...s.env(), TMPDIR: s.home, SPLICE_HEAD: "splice", SPLICE_CONTAINER_RELEASES: releases, SPLICE_JVM_OPTS: "-Xmx1g" };
  const flags = Object.entries(env).filter(([k]) => /^(HOME$|TMPDIR$|SPLICE_|XDG_|MOCK_UPSTREAM_KEY$)/.test(k))
    .flatMap(([k, v]) => ["-E", `${k}=${v}`]);
  const log = openSync(s.log, "a");
  try {
    return spawn("systemd-socket-activate", [
      "-l", `127.0.0.1:${s.controlPort}`, "-l", `127.0.0.1:${team}`, "-l", `127.0.0.1:${head}`,
      "--fdname=control:server:head-mock", ...flags,
      join(s.home, ".local", "share", "splice", "splice-launch"), "daemon",
    ], { cwd: s.home, env, stdio: ["ignore", log, log] });
  } finally {
    closeSync(log);
  }
}

function stage(s: Splice, root: string, name: string, config: string, artifact = jar()): void {
  const path = join(root, name);
  mkdirSync(path);
  const installed = join(path, "splice.jar");
  try {
    linkSync(artifact, installed);
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "EXDEV") throw e;
    copyFileSync(artifact, installed, constants.COPYFILE_FICLONE);
  }
  writeFileSync(join(path, "splice.toml"), `[daemon]\ncontrol_port = ${s.controlPort}\nstate_dir = "${s.state}"\n${config}`);
}

function select(root: string, name: string): void {
  writeFileSync(join(root, "selection"), `${name}\n`);
  renameSync(join(root, "selection"), join(root, "selected"));
}

// The daemon discovers models before it starts its listeners. Hold that real upstream request to
// observe the gap without adding a timing hook to the executable.
function holdDiscovery(upstream: { port: number | undefined }) {
  const port = upstream.port;
  if (port === undefined) throw new Error("discovery fixture requires a TCP upstream");
  const asked = Promise.withResolvers<void>();
  const proceed = Promise.withResolvers<void>();
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0, idleTimeout: 0,
    async fetch(req) {
      const path = new URL(req.url).pathname;
      if (path.endsWith("/models")) {
        asked.resolve();
        await proceed.promise;
      }
      return fetch(new Request(`http://127.0.0.1:${port}${path}`, req));
    },
  });
  return { asked: asked.promise, release: proceed.resolve, server, url: `http://127.0.0.1:${server.port}/v1` };
}

function requestBody(stream: boolean, content = "hello"): string {
  return JSON.stringify({ model, stream, max_tokens: 16, messages: [{ role: "user", content }] });
}

async function readUntil(stream: Pick<ReadableStreamDefaultReader<Uint8Array>, "read">, phrase?: string): Promise<string> {
  const decoder = new TextDecoder();
  let reply = "";
  for (;;) {
    const frame = await stream.read();
    if (frame.done) {
      if (phrase) throw new Error(`stream ended before ${phrase}`);
      return reply;
    }
    reply += decoder.decode(frame.value, { stream: true });
    if (phrase && reply.includes(phrase)) return reply;
  }
}

type UsedRow = {
  person: string; status: number; outcome: string; prompt_tokens: number; completion_tokens: number; cost_usd: number;
};

function journalUsage(journal: string, owner: string): UsedRow | undefined {
  if (!existsSync(journal)) return;
  return readFileSync(journal, "utf8").split("\n").slice(0, -1).map((line) => JSON.parse(line) as UsedRow)
    .find((row) => row.person === owner && row.prompt_tokens === 600 && row.completion_tokens === 12);
}
async function personRows(s: Splice, owner = person): Promise<UsedRow[]> {
  const response = await s.api(`/api/server/usage/rows?person=${encodeURIComponent(owner)}`);
  expect(response.status).toBe(200);
  return ((await response.json()) as { rows: UsedRow[] }).rows;
}

function completedUsage(rows: UsedRow[]): UsedRow[] {
  return rows.filter((row) => row.status === 200);
}

test.skipIf(process.platform !== "linux")("named socket owner rejects a broken replacement and hands a live stream to a clean successor", async () => {
  const s = await Splice.create("");
  const releases = join(s.home, "releases");
  mkdirSync(releases);
  const [team, head] = [await freePort(), await freePort()];
  const complete = Promise.withResolvers<void>();
  const releaseGuard = Promise.withResolvers<void>();
  const chunks = (word: string, finish: string | null) => `data: ${JSON.stringify({
    id: "mock", object: "chat.completion.chunk", model, created: 1,
    choices: [{ index: 0, delta: { role: "assistant", content: word }, finish_reason: finish }],
  })}\n\n`;
  const usage = `data: ${JSON.stringify({
    id: "mock", object: "chat.completion.chunk", model, created: 1, choices: [],
    usage: { prompt_tokens: 600, completion_tokens: 12, total_tokens: 612 },
  })}\n\n`;
  const old = Bun.serve({
    hostname: "127.0.0.1", port: 0, idleTimeout: 0,
    async fetch(req) {
      if (new URL(req.url).pathname.endsWith("/models")) return Response.json({ data: [{ id: model }] });
      const guard = (await req.text()).includes("rollback sentinel");
      return new Response(new ReadableStream({
        async start(out) {
          const encoder = new TextEncoder();
          out.enqueue(encoder.encode(chunks("old-prefix", null)));
          await (guard ? releaseGuard : complete).promise;
          out.enqueue(encoder.encode(chunks("old-tail", "stop") + usage + "data: [DONE]\n\n"));
          out.close();
        }
      }), { headers: { "content-type": "text/event-stream" } });
    },
  });
  const next = new Upstream("new-worker", model).start();
  const queuedBoot = holdDiscovery(next);
  const lostBoot = holdDiscovery(next);
  const config = (url: string) => `[server]\nlisten = "127.0.0.1:${team}"\ncommands = ["${command}"]\ndrain_seconds = 20\n` +
    mockHead({ key: "mock", port: head, command, url, model, provider: "local = false" });
  stage(s, releases, "A", config(`http://127.0.0.1:${old.port}/v1`));
  stage(s, releases, "B", config(queuedBoot.url));
  stage(s, releases, "loses-startup", config(lostBoot.url));
  stage(s, releases, "wrong-socket", config(next.url).replace(`127.0.0.1:${team}`, "127.0.0.1:1"));
  select(releases, "A");
  const owner = activate(s, releases, team, head);
  const sockets: Socket[] = [];
  try {
    const a = await servingPid(s);
    await until("owner names ready release A", () => s.logTail().includes("container release A is ready"));
    const key = json<{ key: string }>(s.cli(["server", "key", "create", "--person", person, "--json"])).key;
    const visitor = json<{ key: string }>(s.cli(["server", "key", "create", "--person", "visitor@example.com", "--json"])).key;
    expect(s.cli(["server", "person", "set", person, "--tpm", "100"]).code).toBe(0);
    expect(s.cli(["server", "budget", "set", "--person", person, "--daily-usd", "0.001", "--action", "warn"]).code).toBe(0);
    const turnPath = `/${command}/v1/messages`;
    const turn = (auth: string, body: string) => fetch(`http://127.0.0.1:${team}${turnPath}`, {
      method: "POST", headers: { "x-api-key": auth, "content-type": "application/json" }, body,
    });
    const held = await turn(key, requestBody(true));
    expect(held.status).toBe(200);
    const stream = held.body!.getReader();
    await readUntil(stream, "old-prefix");
    const guard = (await turn(visitor, requestBody(true, "rollback sentinel"))).body!.getReader();
    await readUntil(guard, "old-prefix");

    select(releases, "wrong-socket");
    owner.kill("SIGHUP");
    await until("invalid inherited endpoint leaves A serving", () => s.logTail().includes("candidate did not reach handover"));
    expect((await health(s))?.pid).toBe(a);

    const idle = await acquireSocket(team);
    sockets.push(idle);
    const oldClosed = responseOn(idle);
    const idleAnswered = new Promise<void>((resolve) => idle.once("data", () => resolve()));
    idle.write("GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n");
    await idleAnswered;
    select(releases, "B");
    owner.kill("SIGHUP");
    expect(await oldClosed).toContain("200 OK");
    await queuedBoot.asked;

    const body = requestBody(false);
    const socket = await acquireSocket(team);
    sockets.push(socket);
    const fresh = responseOn(socket);
    socket.write(`POST ${turnPath} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nx-api-key: ${visitor}\r\n` +
      `Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n${body}`);
    queuedBoot.release();
    expect(await fresh).toContain("from-new-worker");
    const b = await servingPid(s);
    expect(b).not.toBe(a);
    await until("owner names ready release B", () => s.logTail().includes("container release B is ready"));
    expect(owner.exitCode).toBeNull();
    expect(s.cli(["server", "key", "revoke-person", person]).code).toBe(0);
    const nextKey = json<{ key: string }>(s.cli(["server", "key", "create", "--person", person, "--json"])).key;

    complete.resolve();
    const tail = await readUntil(stream);
    expect(tail).toContain("old-tail");
    expect(tail).toContain('"message_stop"');
    const journal = join(s.state, "server", "ledger.jsonl");
    let late: UsedRow | undefined;
    await until("A appends its complete journal row", () => (late = journalUsage(journal, person)) !== undefined);
    expect(existsSync(`/proc/${a}`)).toBe(true);
    // No usage or budget read primes B's caches before it judges this turn.
    const capped = await turn(nextKey, requestBody(false));
    expect(capped.status).toBe(429);
    expect(await capped.text()).toContain("612 tokens");
    const committed = late!; // The wait above returns only after finding this complete row.
    const rows = await personRows(s);
    expect(rows).toContainEqual(committed);
    const counted = completedUsage(rows);
    expect(counted).toEqual([committed]);
    expect(counted[0]).toMatchObject({ person, outcome: "ok", prompt_tokens: 600, completion_tokens: 12 });
    expect(counted[0]?.cost_usd).toBeCloseTo(0.001296, 9);
    const budgetReply = await s.api("/api/server/budgets");
    expect(budgetReply.status).toBe(200);
    const budgets = (await budgetReply.json()) as { budgets: Array<{ name: string; spent_today_usd: number; state: string }> };
    const budget = budgets.budgets.find((row) => row.name === person);
    expect(budget?.state).toBe("over");
    expect(budget?.spent_today_usd).toBeCloseTo(0.001296, 9);
    const block = await s.api("/api/server/budgets", {
      method: "PUT", headers: { "content-type": "application/json" },
      body: JSON.stringify({ scope: "person", name: person, action: "block" }),
    });
    expect(block.status).toBe(200);
    const spent = await turn(nextKey, requestBody(false));
    expect(spent.status).toBe(400);
    expect(await spent.text()).toContain("budget");
    expect(completedUsage(await personRows(s))).toEqual(counted);
    expect((await health(s))?.pid).toBe(b);

    select(releases, "loses-startup");
    owner.kill("SIGHUP");
    await lostBoot.asked;
    const failed = s.logTail().match(/starting container release loses-startup \(pid (\d+)\)/)?.[1];
    if (failed === undefined) throw new Error("owner did not name the candidate it started");
    process.kill(Number(failed), "SIGTERM");
    await until("the owner rolls back by restarting release B", () => {
      const history = readFileSync(s.log, "utf8");
      return history.includes("starting the last ready release") && history.split("container release B is ready").length === 3;
    }, 60_000);
    expect(await servingPid(s)).not.toBe(b);
    expect(owner.exitCode).toBeNull();

    expect(completedUsage(await personRows(s))).toEqual(counted);
    const currentTurn = turn(visitor, requestBody(false));
    releaseGuard.resolve();
    expect(await readUntil(guard)).toContain('"message_stop"');
    expect((await currentTurn).status).toBe(200);
    await until("the original worker exits", () => !existsSync(`/proc/${a}`));
    await until("the recovered worker sees both of its replies and the late old reply", async () =>
      completedUsage(await personRows(s, "visitor@example.com")).length >= 3,
    );
    const visitorRows = completedUsage(await personRows(s, "visitor@example.com"));
    expect(visitorRows).toHaveLength(3);
    expect(visitorRows.filter((row) => row.prompt_tokens === 600 && row.completion_tokens === 12)).toHaveLength(1);
    expect(completedUsage(await personRows(s))).toEqual(counted);
    const profile = `http://127.0.0.1:${team}/server/profile`;
    expect((await fetch(profile, { headers: { "x-api-key": key } })).status).toBe(401);
    expect((await fetch(profile, { headers: { "x-api-key": nextKey } })).status).toBe(200);
  } catch (failure) {
    throw new Error(`${failure}\n${s.logTail(12_000)}`, { cause: failure });
  } finally {
    complete.resolve();
    releaseGuard.resolve();
    for (const socket of sockets) socket.destroy();
    owner.kill("SIGTERM");
    old.stop(true);
    queuedBoot.release();
    lostBoot.release();
    queuedBoot.server.stop(true);
    lostBoot.server.stop(true);
    next.stop();
    await s.dispose();
  }
}, 180_000);

test.skipIf(process.platform !== "linux")("an unrecorded transfer cannot start the replacement even after the predecessor stops", async () => {
  const s = await Splice.create("");
  const releases = join(s.home, "releases");
  mkdirSync(releases);
  const [team, head] = [await freePort(), await freePort()];
  const upstream = new Upstream("last-good", model).start();
  const candidate = holdDiscovery(upstream);
  let candidateBooted = false;
  void candidate.asked.then(() => { candidateBooted = true; });
  const config = (url: string) => `[server]\nlisten = "127.0.0.1:${team}"\ncommands = ["${command}"]\n` +
    mockHead({ key: "mock", port: head, command, url, model, provider: "local = false" });
  stage(s, releases, "good", config(upstream.url));
  stage(s, releases, "unproven", config(candidate.url));
  select(releases, "good");
  const owner = activate(s, releases, team, head);
  try {
    const predecessor = await servingPid(s);
    await until("the initial release is ready", () => s.logTail().includes("container release good is ready"));
    const run = readdirSync(s.home).map((name) => join(s.home, name)).find((path) => existsSync(join(path, "1.ready")));
    if (run === undefined) throw new Error("could not find the socket owner's state directory");
    // Make the predecessor's atomic receipt write fail without touching its daemon lock.
    mkdirSync(join(run, "1.transferred"));
    select(releases, "unproven");
    owner.kill("SIGHUP");
    await until("only the last ready release boots after the rejected transfer", () => {
      if (candidateBooted) throw new Error("the replacement started without a completed transfer");
      if (owner.exitCode !== null) throw new Error("the socket owner exited without recovering the last release");
      const history = readFileSync(s.log, "utf8");
      return history.includes("container handover was not completed by the predecessor") &&
        history.split("container release good is ready").length === 3;
    }, 60_000);
    expect(await servingPid(s)).not.toBe(predecessor);
    expect(existsSync(`/proc/${predecessor}`)).toBe(false);
  } catch (failure) {
    throw new Error(`${failure}\n${s.logTail(12_000)}`, { cause: failure });
  } finally {
    owner.kill("SIGTERM");
    candidate.release();
    candidate.server.stop(true);
    upstream.stop();
    await s.dispose();
  }
}, 180_000);

test.skipIf(process.platform !== "linux")("cold recovery waits past the ordinary lock window without cutting a held answer", async () => {
  const s = await Splice.create("");
  const releases = join(s.home, "releases");
  mkdirSync(releases);
  const [team, head] = [await freePort(), await freePort()];
  const finish = Promise.withResolvers<void>();
  let discoveries = 0;
  let fencedPredecessor: number | undefined;
  let recoveredBeforeExit = false;
  const upstream = Bun.serve({
    hostname: "127.0.0.1", port: 0, idleTimeout: 0,
    fetch(req) {
      if (new URL(req.url).pathname.endsWith("/models")) {
        discoveries++;
        if (fencedPredecessor !== undefined && existsSync(`/proc/${fencedPredecessor}`)) recoveredBeforeExit = true;
        return Response.json({ data: [{ id: model }] });
      }
      const chunk = (word: string, stop: string | null) =>
        `data: ${JSON.stringify({ id: "held", model, choices: [{ index: 0, delta: { content: word }, finish_reason: stop }] })}\n\n`;
      return new Response(new ReadableStream({
        async start(out) {
          const encoder = new TextEncoder();
          out.enqueue(encoder.encode(chunk("recovery-prefix", null)));
          await finish.promise;
          out.enqueue(encoder.encode(chunk("recovery-tail", "stop") + "data: [DONE]\n\n"));
          out.close();
        },
      }), { headers: { "content-type": "text/event-stream" } });
    },
  });
  const candidate = holdDiscovery(upstream);
  const config = (url: string) => `[server]\nlisten = "127.0.0.1:${team}"\ncommands = ["${command}"]\ndrain_seconds = 90\n` +
    mockHead({ key: "mock", port: head, command, url, model, provider: "local = false" });
  stage(s, releases, "good-held", config(`http://127.0.0.1:${upstream.port}/v1`));
  stage(s, releases, "unproven-held", config(candidate.url));
  select(releases, "good-held");
  const owner = activate(s, releases, team, head);
  try {
    const predecessor = await servingPid(s);
    await until("the initial release is ready", () => s.logTail().includes("container release good-held is ready"));
    const key = json<{ key: string }>(s.cli(["server", "key", "create", "--person", person, "--json"])).key;
    const held = await fetch(`http://127.0.0.1:${team}/${command}/v1/messages`, {
      method: "POST", headers: { "x-api-key": key, "content-type": "application/json" }, body: requestBody(true),
    });
    expect(held.status).toBe(200);
    const stream = held.body!.getReader();
    await readUntil(stream, "recovery-prefix");
    let ended = false;
    const tail = readUntil(stream).then(
      (body) => { ended = true; return body; },
      (failure) => { ended = true; return String(failure); },
    );

    const run = readdirSync(s.home).map((name) => join(s.home, name)).find((path) => existsSync(join(path, "1.ready")));
    if (run === undefined) throw new Error("could not find the socket owner's state directory");
    mkdirSync(join(run, "1.transferred"));
    const bootsBeforeHandover = discoveries;
    select(releases, "unproven-held");
    owner.kill("SIGHUP");
    await until("the predecessor has fenced its listeners", () => s.logTail().includes("retire: background work closed"));
    fencedPredecessor = predecessor;
    const abandoned = s.logTail().match(/starting container release unproven-held \(pid (\d+)\)/)?.[1];
    if (abandoned === undefined) throw new Error("owner did not name the replacement it started");
    // Force rollback now, so the test crosses one 57-second wait, not two.
    process.kill(Number(abandoned), "SIGTERM");
    await until("the rollback worker begins waiting on state", () => {
      if (ended) throw new Error("ordered stop cut the held answer before its upstream finished");
      return s.logTail().includes("waiting for the predecessor to release state for container recovery");
    });
    const beganWaiting = Date.now();
    await until("recovery waits longer than ordinary succession", () => {
      if (ended) throw new Error("ordered stop cut the held answer before its upstream finished");
      if (owner.exitCode !== null) throw new Error("socket owner gave up while its predecessor was alive");
      if (discoveries !== bootsBeforeHandover || existsSync(join(run, "3.ready"))) {
        throw new Error("recovery entered startup before the unrecorded predecessor exited");
      }
      return Date.now() - beganWaiting > 59_000;
    }, 70_000);
    expect(existsSync(`/proc/${predecessor}`)).toBe(true);
    finish.resolve();
    const answer = await tail;
    expect(answer).toContain("recovery-tail");
    expect(answer).toContain('"message_stop"');
    await until("the last ready release serves after the predecessor exits", () =>
      readFileSync(s.log, "utf8").split("container release good-held is ready").length === 3, 60_000);
    const recovered = await servingPid(s);
    expect(recovered).not.toBe(predecessor);
    expect(existsSync(`/proc/${predecessor}`)).toBe(false);
    expect(recoveredBeforeExit).toBe(false);
    // A retirement POST sent before the old listener detached can reach its successor after a timeout.
    const stale = await s.api(`/api/daemon/retire?predecessor=${predecessor}`, { method: "POST" });
    expect(stale.status).toBe(409);
    expect((await health(s))?.pid).toBe(recovered);
    expect((await fetch(`http://127.0.0.1:${team}/server/profile`, { headers: { "x-api-key": key } })).status).toBe(200);
  } catch (failure) {
    throw new Error(`${failure}\n${s.logTail(12_000)}`, { cause: failure });
  } finally {
    finish.resolve();
    owner.kill("SIGTERM");
    candidate.release();
    candidate.server.stop(true);
    upstream.stop(true);
    await s.dispose();
  }
}, 180_000);
