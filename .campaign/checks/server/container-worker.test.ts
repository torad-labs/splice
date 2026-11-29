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
function holdDiscovery(upstream: Upstream) {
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
      return fetch(new Request(`http://127.0.0.1:${upstream.port}${path}`, req));
    },
  });
  return { asked: asked.promise, release: proceed.resolve, server, url: `http://127.0.0.1:${server.port}/v1` };
}

function requestBody(stream: boolean): string {
  return JSON.stringify({ model, stream, max_tokens: 16, messages: [{ role: "user", content: "hello" }] });
}

test.skipIf(process.platform !== "linux")("named socket owner rejects a broken replacement and hands a live stream to a clean successor", async () => {
  const s = await Splice.create("");
  const releases = join(s.home, "releases");
  mkdirSync(releases);
  const [team, head] = [await freePort(), await freePort()];
  const complete = Promise.withResolvers<void>();
  const chunks = (word: string, finish: string | null) => `data: ${JSON.stringify({
    id: "mock", object: "chat.completion.chunk", model, created: 1,
    choices: [{ index: 0, delta: { role: "assistant", content: word }, finish_reason: finish }],
  })}\n\n`;
  const old = Bun.serve({
    hostname: "127.0.0.1", port: 0, idleTimeout: 0,
    fetch: (req) => {
      if (new URL(req.url).pathname.endsWith("/models")) return Response.json({ data: [{ id: model }] });
      return new Response(new ReadableStream({
        async start(out) {
          const encoder = new TextEncoder();
          out.enqueue(encoder.encode(chunks("old-prefix", null)));
          await complete.promise;
          out.enqueue(encoder.encode(chunks("old-tail", "stop") + "data: [DONE]\n\n"));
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
    const turnPath = `/${command}/v1/messages`;
    const held = await fetch(`http://127.0.0.1:${team}${turnPath}`, {
      method: "POST", headers: { "x-api-key": key, "content-type": "application/json" }, body: requestBody(true),
    });
    expect(held.status).toBe(200);
    const stream = held.body!.getReader();
    const decoder = new TextDecoder();
    let prefix = "";
    while (!prefix.includes("old-prefix")) {
      const started = await stream.read();
      if (started.done) throw new Error("the old worker closed before its first word");
      prefix += decoder.decode(started.value, { stream: true });
    }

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
    socket.write(`POST ${turnPath} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nx-api-key: ${key}\r\n` +
      `Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n${body}`);
    queuedBoot.release();
    expect(await fresh).toContain("from-new-worker");
    const b = await servingPid(s);
    expect(b).not.toBe(a);
    await until("owner names ready release B", () => s.logTail().includes("container release B is ready"));
    expect(owner.exitCode).toBeNull();
    expect(s.cli(["server", "key", "revoke-person", person]).code).toBe(0);
    const nextKey = json<{ key: string }>(s.cli(["server", "key", "create", "--person", person, "--json"])).key;

    select(releases, "loses-startup");
    owner.kill("SIGHUP");
    await lostBoot.asked;
    const failed = s.logTail().match(/starting container release loses-startup \(pid (\d+)\)/)?.[1];
    if (failed === undefined) throw new Error("owner did not name the candidate it started");
    process.kill(Number(failed), "SIGTERM");
    await until("the owner rolls back by restarting release B", () => {
      const history = readFileSync(s.log, "utf8");
      return history.includes("starting the last ready release") && history.split("container release B is ready").length === 3;
    });
    expect(await servingPid(s)).not.toBe(b);
    expect(owner.exitCode).toBeNull();

    complete.resolve();
    let tail = "";
    for (;;) {
      const part = await stream.read();
      if (part.done) break;
      tail += decoder.decode(part.value, { stream: true });
    }
    expect(tail).toContain("old-tail");
    expect(tail).toContain('"message_stop"');
    await until("the original worker exits", () => !existsSync(`/proc/${a}`));
    const profile = `http://127.0.0.1:${team}/server/profile`;
    expect((await fetch(profile, { headers: { "x-api-key": key } })).status).toBe(401);
    expect((await fetch(profile, { headers: { "x-api-key": nextKey } })).status).toBe(200);
  } finally {
    complete.resolve();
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
