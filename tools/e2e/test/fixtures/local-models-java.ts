// Stands in for `java ... -jar app-all.jar <verb>` in local-models.test.ts: a daemon with one good head, `check-config`
// and `doctor --json`. It resolves its state folder as Splice does, so a harness that reads another folder finds no key.
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const home = process.env.HOME!;
const args = process.argv.slice(2);
const verb = args[args.indexOf("-jar") + 2];
const config = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG!, "utf8")) as {
  daemon: { control_port: number; state_dir?: string };
};

if (verb === "check-config") {
  console.log("heads.ghosted: the runtime refuses ghost");
  process.exit(3);
}
if (verb === "doctor") {
  // Doctor names a row by its provider and the bare model id.
  console.log(JSON.stringify({ checks: [
    { id: "local/local:served", status: "ok", detail: "Ollama 1.2.3 lists 1 model" },
    { id: "local/local:served/model-b", status: "ok", detail: "4096 of 4096" },
    { id: "local/local:unlisted/ghost", status: "fail", detail: "not listed" },
  ] }));
  process.exit(1);
}
if (existsSync(join(home, "kill-daemon"))) process.kill(process.pid, "SIGKILL");

const declared = config.daemon.state_dir;
const state = declared?.startsWith("~/") ? join(home, declared.slice(2)) : declared ?? process.env.SPLICE_STATE_DIR!;
mkdirSync(state, { recursive: true });
writeFileSync(join(state, "mgmt-key"), "standin-key\n");

const frame = (type: string, fields = {}): string => `event: ${type}\ndata: ${JSON.stringify({ type, ...fields })}\n\n`;
const start = frame("message_start", { message: { usage: {} } });
const ending = (reason: string): string => frame("message_delta", { delta: { stop_reason: reason } }) + frame("message_stop");
const block = (index: string, content: object, deltas: string): string =>
  frame("content_block_start", { index: 0, content_block: content }).replace('"index":0', `"index":${index}`) + deltas +
  frame("content_block_stop", { index: 0 }).replace('"index":0', `"index":${index}`);
const text = (words: string[]): string => block("0", { type: "text", text: "" },
  words.map((word) => frame("content_block_delta", { index: 0, delta: { type: "text_delta", text: word } })).join(""));

/** Two parallel tool calls whose block indexes differ only past 2^53. */
const toolCalls = (): string => {
  const input = frame("content_block_delta", { index: 0, delta: { type: "input_json_delta", partial_json: '{"city":"Évora"}' } });
  return start +
    block("9007199254740992", { type: "tool_use", id: "t1", name: "get_weather" }, input.replace('"index":0', '"index":9007199254740992')) +
    block("9007199254740993", { type: "tool_use", id: "t2", name: "other_tool" }, "") + ending("tool_use");
};

/** The answer cut in two reads, inside the first multibyte character when it has one. */
function halves(answer: string): Uint8Array[] {
  const bytes = Buffer.from(answer);
  const accent = bytes.indexOf(0xc3);
  const at = accent < 0 ? bytes.indexOf("content_block_delta", bytes.indexOf("content_block_delta") + 60) : accent + 1;
  return [bytes.subarray(0, at), bytes.subarray(at)];
}

const head = Bun.serve({
  hostname: "127.0.0.1", port: 0,
  async fetch(req) {
    if (req.headers.get("authorization") !== "Bearer standin-key") return new Response("no", { status: 401 });
    if (new URL(req.url).pathname === "/v1/models") return Response.json({ data: [{ id: "claude-main--model-b" }] });
    const body = await req.text();
    const isEssay = body.includes("500 word essay");
    if (isEssay) {
      req.signal.addEventListener("abort", () => appendFileSync(join(state, "main-perf.jsonl"), '{"outcome":"client_abort"}\n'));
    }
    const answer = isEssay ? start + text(["Rivers"]).split("event: content_block_stop")[0]!
      : body.includes("tool_result") ? start + text(["It is ", "22 degrees"]) + ending("end_turn")
      : body.includes("get_weather") ? toolCalls()
      : start + text(["1, ", "2, ", "3 ", "END"]) + ending("end_turn");
    return new Response(new ReadableStream({
      async start(c) {
        for (const part of isEssay ? [Buffer.from(answer)] : halves(answer)) {
          c.enqueue(part);
          await Bun.sleep(30);
        }
        // The essay goes on until its reader leaves.
        if (!isEssay) c.close();
      },
    }), { headers: { "content-type": "text/event-stream" } });
  },
});
Bun.serve({
  hostname: "127.0.0.1", port: config.daemon.control_port,
  fetch: () => Response.json({ heads: [{ key: "main", port: head.port, healthy: true, authKind: "api-key" }] }),
});
console.log("[daemon] up");
