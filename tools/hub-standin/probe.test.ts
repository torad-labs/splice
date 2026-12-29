// What the qualification's probe takes for a healthy front, against an HTTP front that answers wrongly on purpose.
import { afterEach, expect, test } from "bun:test";
import { Probe } from "./probe";

type Rpc = { id?: number; method: string };

let front: ReturnType<typeof Bun.serve>;
let probe: Probe;
afterEach(async () => {
  probe.stop();
  await front.stop(true);
});

/** Starts a front that opens session A, names [callSession] on every tool call and sends [stream] what it is given. */
async function start(callSession: string | undefined, stream?: ReadableStream<string>): Promise<void> {
  let count = 0;
  front = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      if (request.method === "GET") return new Response(stream, { headers: { "Content-Type": "text/event-stream" } });
      const { id, method } = await request.json() as Rpc;
      if (id === undefined) return new Response(null, { status: 202 });
      const answer = (result: object, session?: string) =>
        Response.json({ jsonrpc: "2.0", id, result }, session === undefined ? {} : { headers: { "Mcp-Session-Id": session } });
      if (method === "initialize") return answer({}, "A");
      if (method === "tools/list") return answer({ tools: [{ name: "count" }] });
      return answer({ content: [{ type: "text", text: JSON.stringify({ count: ++count, pid: 7, instance: "one" }) }] }, callSession);
    },
  });
  probe = new Probe(new URL("/mcp/counter", front.url), async () => "stand-in", {}, () => {});
  await probe.initialize();
}

test("a call answered under another session fails", async () => {
  await start("B");
  expect(await probe.once()).toMatchObject({ ok: false, error: "SESSION_CHANGED" });
});

test("a call answered under the same session, or without naming one, succeeds", async () => {
  for (const session of ["A", undefined]) {
    await start(session);
    expect(await probe.once()).toMatchObject({ ok: true, reading: { count: 1 } });
    probe.stop();
    await front.stop(true);
  }
});

test("only a complete counter notification is a stream event", async () => {
  let push!: ReadableStreamDefaultController<string>;
  await start("A", new ReadableStream({ start(controller) { push = controller; controller.enqueue(": open\n\n"); } }));
  await probe.openStream();
  const notification = `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/message", params: { data: "The stand-in counter advanced" } })}\n\n`;
  for (const part of [": keepalive\n\n", `data: ${JSON.stringify({ jsonrpc: "2.0", method: "notifications/tools/list_changed" })}\n\n`, notification.slice(0, 40)]) {
    push.enqueue(part);
    await Bun.sleep(50);
  }
  expect(probe.streamEvents).toBe(0);
  push.enqueue(notification.slice(40) + notification);
  const deadline = performance.now() + 2_000;
  while (probe.streamEvents < 2 && performance.now() < deadline) await Bun.sleep(5);
  expect(probe.streamEvents).toBe(2);
  expect(probe.streamFaults).toBe(0);
});
