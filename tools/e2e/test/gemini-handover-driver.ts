// In-cell driver for H4a.gemini: holds a Desktop Door Gemini SSE turn across a real `splice restart`,
// verifies an unrelated turn on the successor, releases the tail, and resumes the chat on the successor.
import assert from "node:assert/strict";
import { existsSync, mkdirSync, readdirSync, readFileSync, readlinkSync, writeFileSync } from "node:fs";
import { traceIn } from "./gemini-handover-trace.ts";
import { servingDaemon } from "./recut-rehearsal.ts";

interface TraceEvent {
  ms: number;
  event: string;
  [key: string]: unknown;
}

const out = process.env.OUT!;
const state = process.env.STATE!;
const expectedFingerprint = process.env.FP_A!;
const desktopKey = process.env.DESKTOP_KEY!;
const model = "claude-antigravity--gem-4-neon";
const doorBase = "http://127.0.0.1:3096/door/v1/";
const doorHeaders = {
  authorization: `Bearer ${desktopKey}`,
  "anthropic-version": "2023-06-01",
  "content-type": "application/json",
};

const mark = traceIn(out);

function events(): TraceEvent[] {
  const path = `${out}/gemini-events.jsonl`;
  if (!existsSync(path)) return [];
  return readFileSync(path, "utf8")
    .trim()
    .split("\n")
    .filter(Boolean)
    .map((line) => JSON.parse(line) as TraceEvent);
}

async function runCommand(args: string[]): Promise<string> {
  const proc = Bun.spawn(args, { stdin: "ignore", stdout: "pipe", stderr: "pipe" });
  const [code, stdout, stderr] = await Promise.all([
    proc.exited,
    new Response(proc.stdout).text(),
    new Response(proc.stderr).text(),
  ]);
  if (code !== 0) throw new Error(`${args.join(" ")} failed (${code}): ${(stdout + stderr).slice(-700)}`);
  return stdout.trim();
}

function socketsOf(pid: number): Set<string> {
  const set = new Set<string>();
  for (const fd of readdirSync(`/proc/${pid}/fd`)) {
    try {
      set.add(readlinkSync(`/proc/${pid}/fd/${fd}`));
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    }
  }
  return set;
}

async function generation(label: string) {
  const { pid, version, fingerprint, bootId } = await servingDaemon(3096, state);
  assert.equal(fingerprint, expectedFingerprint);
  const supervisor = Number(await runCommand(["systemctl", "--user", "show", "-p", "MainPID", "--value", "splice.service"]));
  const ppid = Number(readFileSync(`/proc/${pid}/status`, "utf8").match(/^PPid:\s+(\d+)/m)![1]);
  assert.equal(ppid, supervisor);
  const tcp = ["/proc/net/tcp", "/proc/net/tcp6"].flatMap((path) =>
    readFileSync(path, "utf8").trim().split("\n").map((line) => line.trim().split(/\s+/)),
  );
  const owned = socketsOf(pid);
  const inherited = socketsOf(supervisor);
  const inodes = [3096, 3104, 3105].map((port) => {
    const listeners = tcp.filter((row) => row[3] === "0A" && Number.parseInt(row[1]!.split(":")[1]!, 16) === port);
    assert.equal(listeners.length, 1, `listener count for ${port}`);
    const ino = listeners[0]![9]!;
    assert(owned.has(`socket:[${ino}]`) && inherited.has(`socket:[${ino}]`), `not inherited: ${port}`);
    return ino;
  });
  const id = { pid, bootId, supervisor, inodes };
  mark(label, { ...id, version, fingerprint });
  return id;
}

async function waitForExit(pid: number): Promise<void> {
  const deadline = Date.now() + 15_000;
  while (existsSync(`/proc/${pid}`) && Date.now() < deadline) {
    await Bun.sleep(50);
  }
  assert(!existsSync(`/proc/${pid}`), `process did not exit: ${pid}`);
}

async function waitForGeminiModel(): Promise<void> {
  const deadline = Date.now() + 15_000;
  let last: string[] = [];
  for (let left = 15_000; left > 0; left = deadline - Date.now()) {
    try {
      const roster = await fetch(`${doorBase}models`, { headers: doorHeaders, keepalive: false, signal: AbortSignal.timeout(left) });
      assert.equal(roster.status, 200, "Desktop models");
      const body = (await roster.json()) as { data: Array<{ id: string }> };
      last = body.data.map((m) => m.id);
    } catch (error) {
      // The time is up in the middle of an answer: what the log says about it is below.
      if ((error as Error).name !== "TimeoutError") throw error;
      break;
    }
    if (last.includes(model)) return;
    await Bun.sleep(150);
  }
  const logPath = `${state}/logs/daemon.log`;
  const tail = existsSync(logPath)
    ? readFileSync(logPath, "utf8").split("\n").filter((l) => /antigravity|agy/i.test(l)).slice(-6).join(" | ")
    : "no daemon.log";
  assert(last.includes(model), `Gemini not available: ${last.join(",")} (log: ${tail})`);
}

async function sendDoorChat(session: string, messages: Array<{ role: string; content: string }>): Promise<Response> {
  await waitForGeminiModel();
  mark("desktop:request", { session, model, messages: messages.length });
  return fetch(`${doorBase}messages`, {
    method: "POST",
    keepalive: false,
    redirect: "error",
    headers: {
      ...doorHeaders,
      "x-claude-code-session-id": session,
      "user-agent": "claude-cli/2.1.326 (external, sdk-cli)",
    },
    body: JSON.stringify({ model, max_tokens: 128, stream: true, messages }),
  });
}

async function readSse(response: Response, label: string, onText: (text: string) => void): Promise<string> {
  mark(`${label}:http`, { status: response.status });
  if (!response.ok) {
    const error = await response.text();
    throw new Error(`Door HTTP ${response.status}: ${error.slice(0, 260)}`);
  }
  assert.match(response.headers.get("content-type") ?? "", /^text\/event-stream/);
  let phase = "start";
  let answer = "";
  let pending = "";
  const decoder = new TextDecoder("utf-8", { fatal: true });
  for await (const chunk of response.body!) {
    pending += decoder.decode(chunk, { stream: true });
    pending = pending.replaceAll("\r\n", "\n");
    let end: number;
    while ((end = pending.indexOf("\n\n")) !== -1) {
      const frame = pending.slice(0, end).split("\n");
      pending = pending.slice(end + 2);
      const data = frame.filter((line) => line.startsWith("data:")).map((line) => line.slice(5)).join("\n");
      if (!data) continue;
      const e = JSON.parse(data) as {
        type: string;
        index?: number;
        message?: { role?: string };
        content_block?: { type?: string; text?: string };
        delta?: { type?: string; text?: string; stop_reason?: string };
        error?: { type?: string };
      };
      const name = frame.find((line) => line.startsWith("event:"))?.slice(6).trim();
      if (name) assert.equal(name, e.type);
      if (e.type === "ping" && phase !== "stopped") continue;
      mark(`${label}:${e.type}`, { text: e.delta?.text, stop: e.delta?.stop_reason, error: e.error?.type });
      if (phase === "start" && e.type === "message_start" && e.message?.role === "assistant") {
        phase = "message";
      } else if (phase === "message" && e.type === "content_block_start" && e.index === 0 && e.content_block?.type === "text") {
        assert.equal(e.content_block.text, "");
        phase = "text";
      } else if (phase === "text" && e.type === "content_block_delta" && e.index === 0 && e.delta?.type === "text_delta") {
        answer += e.delta.text ?? "";
        onText(answer);
      } else if (phase === "text" && e.type === "content_block_stop" && e.index === 0) {
        phase = "closed";
      } else if (phase === "closed" && e.type === "message_delta" && e.delta?.stop_reason === "end_turn") {
        phase = "ending";
      } else if (phase === "ending" && e.type === "message_stop") {
        phase = "stopped";
      } else {
        throw new Error(`${label}: unexpected ${e.type} in ${phase}`);
      }
    }
  }
  mark(`${label}:eof`, { phase, answer });
  assert.equal((pending + decoder.decode()).trim(), "");
  assert.equal(phase, "stopped", "incomplete SSE stream");
  return answer;
}

const resumeDir = `${state}/agy-chat-resume`;
function resumeRecords(): string[] {
  if (!existsSync(resumeDir)) return [];
  return readdirSync(resumeDir)
    .filter((f) => f.endsWith(".session"))
    .map((f) => readFileSync(`${resumeDir}/${f}`, "utf8").trim());
}

const release = Promise.withResolvers<void>();
const holding = Promise.withResolvers<void>();
const gate = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 0,
  async fetch() {
    holding.resolve();
    await release.promise;
    return new Response("go");
  },
});

try {
  const opening = `First question ${crypto.randomUUID()}`;
  const next = `Next question ${crypto.randomUUID()}`;
  const sid = crypto.randomUUID();
  mkdirSync(out, { recursive: true });
  writeFileSync(`${out}/gemini-plan.json`, JSON.stringify({ opening, next, gate: gate.url.href }));

  const old = await generation("original");
  const visible = Promise.withResolvers<void>();
  let received = "";
  let ended = false;
  const first = sendDoorChat(sid, [{ role: "user", content: opening }])
    .then((response) =>
      readSse(response, "first", (text) => {
        received = text;
        if (text === "α") visible.resolve();
      }),
    )
    .then(
      (answer) => ({ answer, error: "" }),
      (err: unknown) => {
        const message = err instanceof Error ? err.message : String(err);
        mark("first:failure", { message: message.slice(0, 180) });
        return { answer: received, error: message };
      },
    )
    .finally(() => {
      ended = true;
    });

  await Promise.race([
    Promise.all([visible.promise, holding.promise]),
    first.then((result) => {
      if (!events().some((e) => e.event === "restart")) {
        throw new Error(`stream ended before restart: ${JSON.stringify(result)}`);
      }
    }),
  ]);

  const prompts = () => events().filter((e) => e.event === "acp:prompt");
  assert.equal(prompts().length, 1);
  const child = prompts()[0]!;
  assert.equal(child.opening, 1);
  assert.equal(child.next, 0);
  assert(!ended && received === "α" && child.parent === old.pid);

  mark("restart", { visible: received, child: child.pid });
  await runCommand(["splice", "restart"]);

  const replacement = await generation("successor");
  assert.notEqual(replacement.pid, old.pid);
  assert.notEqual(replacement.bootId, old.bootId);
  assert.equal(replacement.supervisor, old.supervisor);
  assert.deepEqual(replacement.inodes, old.inodes);

  const other = await runCommand([
    "claude-splice",
    "--model",
    "claude-mockchat--mock-chat",
    "-p",
    `separate-${crypto.randomUUID()}`,
  ]);
  assert.equal(other, "Chunk-1 Hello from the matrix mock. END");
  assert.deepEqual(await generation("after-unrelated"), replacement);

  const alive = (pid: number) =>
    existsSync(`/proc/${pid}`) && !/^State:\s+Z/m.test(readFileSync(`/proc/${pid}/status`, "utf8"));
  const childPid = Number(child.pid);
  const nativeId = String(child.native);
  const overlap = {
    other,
    received,
    ended,
    oldAlive: alive(old.pid),
    childAlive: alive(childPid),
    published: resumeRecords().includes(nativeId),
  };
  mark("overlap", overlap);

  mark("release");
  release.resolve();
  const result = await first;
  mark("first:result", result);
  assert(!result.error && result.answer === "αβ", `original stream failed: ${JSON.stringify(result)}`);
  assert(
    !overlap.ended && overlap.oldAlive && overlap.childAlive && !overlap.published && overlap.received === "α",
    `no live single-owner overlap: ${JSON.stringify(overlap)}`,
  );

  await waitForExit(old.pid);
  await waitForExit(childPid);
  const saved = resumeRecords();
  mark("retired", { old: old.pid, child: childPid, saved });
  assert.deepEqual(saved, [nativeId]);

  const reply = await readSse(
    await sendDoorChat(sid, [
      { role: "user", content: opening },
      { role: "assistant", content: result.answer },
      { role: "user", content: next },
    ]),
    "continued",
    () => {},
  );
  const later = prompts();
  assert.equal(later.length, 2);
  const resumed = later[1]!;
  assert.equal(resumed.parent, replacement.pid);
  assert.notEqual(resumed.pid, childPid);
  assert.equal(resumed.native, nativeId);
  assert.equal(resumed.resumed, true);
  assert.equal(resumed.opening, 0);
  assert.equal(resumed.next, 1);
  assert.equal(resumed.history, false);
  assert.equal(reply, `continued:${nativeId}`);
  assert(!resumeRecords().includes(nativeId), "resume record was not claimed");
  assert.deepEqual(await generation("final"), replacement);
  mark("passed");
} finally {
  release.resolve();
  gate.stop(true);
}
