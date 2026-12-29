// The two live probes, run as their callers run them: stream_probe.ts against a stand-in head, and muse-curate.ts over a
// capture file. Each bad stream here is one the probe must refuse.
import { afterAll, expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const probes = join(import.meta.dir, "../probes");
const dir = mkdtempSync(join(tmpdir(), "live-probes-"));
afterAll(() => rmSync(dir, { recursive: true, force: true }));

async function script(name: string, ...args: string[]) {
  const child = Bun.spawn([process.execPath, join(probes, name), ...args], { env: {}, stdout: "pipe", stderr: "pipe" });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  return { code, stdout, stderr };
}

/** Runs the probe on an answer sent in these reads. */
async function probe(reads: (string | Uint8Array)[], ...args: string[]) {
  const head = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => new Response(new ReadableStream({
      async start(c) {
        for (const read of reads) {
          c.enqueue(Buffer.from(read));
          await Bun.sleep(50);
        }
        c.close();
      },
    }), { headers: { "content-type": "text/event-stream" } }),
  });
  try {
    const result = await script("stream_probe.ts", "--head", "h", "--port", String(head.port), "--model", "m", ...args);
    const violations = result.stdout ? (JSON.parse(result.stdout) as { violations: string[] }).violations : [];
    return { ...result, violations: violations.join("\n") };
  } finally {
    head.stop(true);
  }
}

const frame = (type: string, rest = ""): string => `event: ${type}\ndata: {"type":"${type}"${rest}}\n\n`;
const at = (index: string): string => index && `,"index":${index}`;
const opened = (index = "0") => frame("content_block_start", at(index));
const delta = (index = "0") => frame("content_block_delta", at(index));
const closed = (index = "0") => frame("content_block_stop", at(index));
const start = frame("message_start");
const end = frame("message_delta", ',"delta":{"stop_reason":"end_turn"}');
const stop = frame("message_stop");

test("a complete stream delivered as it is written passes", async () => {
  const { code, violations } = await probe([start + opened() + delta() + delta(), delta() + delta() + closed(), end + stop]);
  expect(violations).toBe("");
  expect(code).toBe(0);
});

test("a stream that breaks the contract is refused by name", async () => {
  const bad: [string, (string | Uint8Array)[]][] = [
    ["message_start event is not JSON", ["event: message_start\ndata: {\n\n" + opened() + delta(), closed() + end + stop]],
    ["content_block_start has no block index", [start + opened("") + delta(""), closed("") + end + stop]],
    ["content_block_start has no block index", [start + opened("-1") + delta("-1"), closed("-1") + end + stop]],
    ["delta for non-open block index 9007199254740993",
      [start + opened("9007199254740992") + delta("9007199254740993"), closed("9007199254740993") + end + stop]],
    ["content after the terminal message_delta", [start + end, opened() + delta() + closed() + stop]],
    ["proxy is buffering", [start, opened() + delta().repeat(4) + closed() + end + stop]],
  ];
  for (const [reason, reads] of bad) {
    const { code, violations } = await probe(reads);
    expect(violations).toContain(reason);
    expect(code, reason).toBe(1);
  }
}, 30_000);

test("an error split inside a character is reported whole", async () => {
  const bytes = Buffer.from(frame("error", ',"error":{"message":"café"}'));
  const split = bytes.indexOf(0xc3) + 1;
  const { violations } = await probe([bytes.subarray(0, split), bytes.subarray(split)]);
  expect(violations).toContain(String.raw`caf\u00e9`);
});

test("a number that is not one is a usage error, not a disabled check", async () => {
  for (const flag of ["--min-deltas", "--gap-ms"]) {
    const { code, stderr } = await probe([start + stop], flag, "garbage");
    expect(code).toBe(2);
    expect(stderr).toContain("every number is a whole number");
  }
});

test("a curated capture holds no credential, however the header was written", async () => {
  const capture = join(dir, "capture.json");
  writeFileSync(capture, JSON.stringify({
    user_id: "u-1", request: { headers: [
      { name: "Authorization", value: "Bearer demo" }, { name: "Accept", value: "text/plain" }, ["x-api-key", "demo-key"],
    ] },
    usage: { used_percent: 12 },
  }));
  const { code, stderr } = await script("muse-curate.ts", capture, dir);
  expect(code, stderr).toBe(0);
  expect(JSON.parse(readFileSync(join(dir, "mint-and-usage.json"), "utf8"))).toEqual({
    user_id: "REDACTED", request: { headers: [
      { name: "Authorization", value: "REDACTED" }, { name: "Accept", value: "text/plain" }, ["x-api-key", "REDACTED"],
    ] },
    usage: { used_percent: 12 },
  });
  expect((await script("muse-curate.ts", "--selftest")).code).toBe(0);
});
