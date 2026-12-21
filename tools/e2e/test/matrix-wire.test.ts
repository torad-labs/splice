import { afterEach, beforeEach, expect, test } from "bun:test";
import { createHash, randomUUID } from "node:crypto";
import { existsSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { stageReleaseDigests, startInCellMocks, type InCellMockManifest } from "../src/matrix/in-cell-mocks.ts";

let home: string;
let manifest: InCellMockManifest;
let mocks: Awaited<ReturnType<typeof startInCellMocks>> | undefined;

beforeEach(() => {
  home = realpathSync(mkdtempSync(join(tmpdir(), "matrix-wire-")));
  function asset(name: string, value: string) {
    const path = join(home, name);
    writeFileSync(path, value);
    return path;
  }
  manifest = {
    jarPath: asset("splice.jar", "latest bytes"),
    shimFile: asset("splice-launch", 'SPLICE_GATEWAY_VERSION="2.0.0"'),
    installerPath: asset("install.sh", "install"),
    gatewayVersion: "2.0.0",
    previousVersion: "1.0.0",
    seatdAssets: {},
    holdDir: home,
    readyFile: join(home, "ready.json"),
    requestsFile: join(home, "requests.log"),
  };
});

afterEach(() => {
  mocks?.stop();
  mocks = undefined;
  rmSync(home, { recursive: true, force: true });
});

function client(base: string, ...args: string[]) {
  return Bun.spawn([process.execPath, join(import.meta.dir, "../src/matrix/real-wire-claude.ts"), ...args], {
    cwd: home,
    env: { HOME: home, ANTHROPIC_BASE_URL: base, SPLICE_E2E_HOLD_DIR: home },
    stdout: "pipe",
    stderr: "pipe",
  });
}

async function output(proc: ReturnType<typeof client>) {
  const [code, text, error] = await Promise.all([
    proc.exited, new Response(proc.stdout).text(), new Response(proc.stderr).text(),
  ]);
  return { code, text, error };
}

test("resume sends the selected saved conversation; an identical fresh prompt knows nothing", async () => {
  mocks = await startInCellMocks(manifest);
  const base = mocks.ready.anthropicBaseUrl;
  const sid = randomUUID();
  const nonce = randomUUID();
  const turn = async (...args: string[]) => {
    const result = await output(client(base, ...args));
    expect(result.code, result.error).toBe(0);
    return result.text.trim();
  };
  expect(await turn("--session-id", sid, "-p", "SCENARIO:remember:" + nonce)).toBe("Remembered. END");
  expect(await turn("--session-id", randomUUID(), "-p", "SCENARIO:remember:other")).toBe("Remembered. END");
  expect(await turn("--resume", sid, "-p", "SCENARIO:recall")).toBe("Recall:" + nonce + ". END");
  expect(await turn("-p", "SCENARIO:recall")).toBe("No history. END");
  const slug = home.replace(/[^A-Za-z0-9]/g, "-");
  const path = join(home, ".claude", "projects", slug, sid + ".jsonl");
  const transcript = readFileSync(path, "utf8");
  writeFileSync(path, transcript.replace(nonce, "edited"));
  expect(await turn("-r", sid, "-p", "SCENARIO:recall")).toBe("Recall:edited. END");
  expect((await output(client(base, "-r", randomUUID(), "-p", "SCENARIO:recall"))).code).not.toBe(0);
});

test("chat recall recognizes only previous user content, not a marker in a reply or metadata", async () => {
  mocks = await startInCellMocks(manifest);
  const url = mocks.ready.chatBaseUrl + "/v1/chat/completions";
  async function recall(role: string) {
    const res = await fetch(url, {
      method: "POST",
      body: JSON.stringify({ messages: [
        { role, content: [
          { type: "text", text: "SCENARIO:remember:unique" },
          { type: "text", text: "additional gateway context" },
        ] },
        { role: "user", content: "SCENARIO:recall", name: "SCENARIO:remember:spoof" },
      ] }),
    });
    const data = await res.json() as { choices: [{ message: { content: string } }] };
    return data.choices[0].message.content;
  }
  expect(await recall("assistant")).toBe("No history. END");
  expect(await recall("user")).toBe("Recall:unique. END");
});

test("the client sees a visible chunk before release, then the completed turn", async () => {
  mocks = await startInCellMocks(manifest);
  const proc = client(mocks.ready.anthropicBaseUrl, "-p", "SCENARIO:stream-hold:live");
  const visible = join(home, "live.visible");
  try {
    const until = Date.now() + 3000;
    while (!existsSync(visible) && Date.now() < until && proc.exitCode === null) await Bun.sleep(10);
    expect(existsSync(join(home, "live.started"))).toBe(true);
    expect(existsSync(visible)).toBe(true);
    expect(proc.exitCode).toBeNull();
  } finally {
    writeFileSync(join(home, "live.release"), "");
    const result = await output(proc);
    expect(result.code, result.error).toBe(0);
    expect(result.text.trim()).toBe("Passthrough-1 Stream survived handover (live). END");
  }
});

test("expiry without release fails the held turn instead of fabricating the tail", async () => {
  mocks = await startInCellMocks({ ...manifest, holdTimeoutMs: 80 });
  const result = await output(client(mocks.ready.anthropicBaseUrl, "-p", "SCENARIO:stream-hold:expired"));
  expect(existsSync(join(home, "expired.visible"))).toBe(true);
  expect(result.code).not.toBe(0);
  expect(result.text).not.toContain("survived");
  expect(existsSync(join(home, ".claude", "projects"))).toBe(false);
});

test("both translated dialects signal an expired hold without issuing a success terminal", async () => {
  mocks = await startInCellMocks({ ...manifest, holdTimeoutMs: 40 });
  const { chatBaseUrl, responsesBaseUrl } = mocks.ready;
  for (const [url, field, terminal] of [
    [chatBaseUrl + "/v1/chat/completions", "messages", "[DONE]"],
    [responsesBaseUrl + "/v1/responses", "input", "response.completed"],
  ] as const) {
    const res = await fetch(url, {
      method: "POST",
      body: JSON.stringify({ stream: true, [field]: [{ role: "user", content: "SCENARIO:stream-hold:" + field }] }),
    });
    const body = await res.text();
    expect(body).toContain("mock stream hold expired");
    expect(body).not.toContain(terminal);
    expect(body).not.toContain("survived");
  }
});

test("a split UTF-8 message succeeds only with one complete, clean terminal", async () => {
  const frame = (type: string, fields = {}) =>
    "event: " + type + "\r\ndata: " + JSON.stringify({ type, ...fields }) + "\r\n\r\n";
  const prefix = frame("message_start", { message: { role: "assistant" } }) +
    frame("ping") + frame("content_block_start", { index: 0, content_block: { type: "text", text: "" } }) +
    frame("content_block_delta", { index: 0, delta: { type: "text_delta", text: "café" } });
  const stop = frame("message_stop");
  const end = frame("content_block_stop", { index: 0 }) +
    frame("message_delta", { delta: { stop_reason: "end_turn" } }) + stop;
  let tail = end;
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch() {
      const bytes = Buffer.from(prefix + tail);
      const split = bytes.indexOf("é") + 1;
      return new Response(new ReadableStream({
        start(c) { c.enqueue(bytes.subarray(0, split)); },
        async pull(c) {
          await Bun.sleep(10);
          c.enqueue(bytes.subarray(split));
          c.close();
        },
      }), { headers: { "content-type": "text/event-stream" } });
    },
  });
  try {
    const run = () => output(client(server.url.origin, "-p", "hello"));
    expect(await run()).toMatchObject({ code: 0, text: "café\n" });
    for (tail of [
      "", stop, end.slice(0, -2), end + stop, frame("error") + end,
      "data: {bad}\n\n" + end, "event: error\ndata: {\"type\":\"ping\"}\n\n" + end,
      end + frame("ping"), end.replace("end_turn", "max_tokens"),
    ]) {
      expect((await run()).code, tail).not.toBe(0);
    }
  } finally {
    server.stop(true);
  }
});

test("release aliases share pinned sums; previous, invalid and distinct candidate assets stay separate", async () => {
  const previousJarPath = join(home, "previous.jar");
  const candidateJarPath = join(home, "candidate.jar");
  const candidateShimFile = join(home, "candidate-launch");
  writeFileSync(previousJarPath, "previous bytes");
  writeFileSync(candidateJarPath, "candidate bytes");
  writeFileSync(candidateShimFile, 'SPLICE_GATEWAY_VERSION="3.0.0"');
  stageReleaseDigests(manifest.jarPath, manifest.shimFile, manifest.installerPath);
  stageReleaseDigests(candidateJarPath, candidateShimFile, manifest.installerPath);
  await expect(startInCellMocks({
    ...manifest, candidateJarPath, candidateShimFile, candidateVersion: manifest.gatewayVersion,
  })).rejects.toThrow("distinct");
  mocks = await startInCellMocks({
    ...manifest, previousJarPath, candidateJarPath, candidateShimFile, candidateVersion: "3.0.0",
  });
  const { origin, latestUrl, versionUrl, previousUrl, brokenUrl } = mocks.ready;
  const read = async (path: string) => {
    const res = await fetch(path);
    expect(res.status, path).toBe(200);
    return res.text();
  };
  const sha = (text: string) => createHash("sha256").update(text).digest("hex");
  for (const [base, bytes] of [
    [latestUrl, "latest bytes"], [versionUrl, "latest bytes"], [previousUrl, "previous bytes"],
    [origin + "/v3.0.0", "candidate bytes"], [brokenUrl, "NOT_A_VALID_ZIP_POISON_CANDIDATE_JAR\n"],
  ] as const) {
    const sums = await read(base + "/sha256sums.txt");
    expect(await read(base + "/splice.jar")).toBe(bytes);
    expect(sums).toContain(sha(bytes) + "  splice.jar\n");
    expect(sums).toContain(sha(await read(base + "/splice-launch")) + "  splice-launch\n");
  }
  expect((await fetch(origin + "/sha256sums.txt")).status).toBe(404);
  mocks.stop();
  // A second guest must not bless changed bytes by computing new sums from them.
  writeFileSync(manifest.jarPath, "tampered");
  mocks = await startInCellMocks(manifest);
  expect(await read(mocks.ready.latestUrl + "/sha256sums.txt")).toContain(sha("latest bytes"));
  expect(await read(mocks.ready.latestUrl + "/splice.jar")).toBe("tampered");
});
