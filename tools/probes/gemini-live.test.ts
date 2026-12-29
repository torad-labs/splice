// The Gemini probe's judgement of a reply, as a command against a stand-in gateway of its own.
import { expect, test } from "bun:test";
import { join } from "node:path";

const text = (piece: string) => ({ type: "content_block_delta", index: 0, delta: { type: "text_delta", text: piece } });
const story = ["A cat ", "slept ", "by the ", "harbor."].map(text);
const end = [{ type: "message_delta", delta: { stop_reason: "end_turn" }, usage: { output_tokens: 10 } }, { type: "message_stop" }];
const error = { type: "error", error: { type: "api_error", message: "upstream went away" } };

/** Runs [scenario] against a gateway that sends [events], [gapMs] apart. */
async function probe(scenario: string, events: readonly object[], gapMs: number): Promise<{ code: number; out: string }> {
  using gateway = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: (request) => {
      if (new URL(request.url).pathname !== "/door/v1/messages" || request.headers.get("authorization") !== "Bearer stand-in-key") {
        return new Response(null, { status: 404 });
      }
      return new Response(new ReadableStream({
        async start(controller) {
          for (const event of events) {
            controller.enqueue(new TextEncoder().encode(`data: ${JSON.stringify(event)}\n\n`));
            if (gapMs) await Bun.sleep(gapMs);
          }
          controller.close();
        },
      }), { headers: { "content-type": "text/event-stream" } });
    },
  });
  const run = Bun.spawn([process.execPath, join(import.meta.dir, "gemini-live.ts"), "--only", scenario], {
    env: { PATH: process.env.PATH, SPLICE_GEMINI_PROBE_URL: `http://127.0.0.1:${gateway.port}`, SPLICE_GEMINI_PROBE_KEY: "stand-in-key" },
    stdout: "pipe",
    stderr: "inherit",
  });
  const [out, code] = await Promise.all([run.stdout.text(), run.exited]);
  return { code, out };
}

test("a finished reply that arrives in pieces passes", async () => {
  const { code, out } = await probe("stream", [...story, ...end], 60);
  expect(out).toContain("pass  stream");
  expect(code).toBe(0);
});

test.each([
  ["an error after its text", "stream", [...story, error], 60, "cut short"],
  ["an error and a clean ending after its text", "stream", [...story, error, ...end], 60, "cut short"],
  ["no ending", "stream", story, 60, "cut short"],
  ["every piece at once", "stream", [...story, ...end], 0, "complete, in 4 piece(s)"],
  ["the right word and no ending", "compact", [text("marigold")], 60, "cut short"],
])("a reply with %s fails", async (_, scenario, events, gapMs, said) => {
  const { code, out } = await probe(scenario, events, gapMs);
  expect(out).toContain(`FAIL  ${scenario}`);
  expect(out).toContain(said);
  expect(code).toBe(1);
});
