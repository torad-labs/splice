// The conformance run judges what reached the upstream and what came back. A stream that broke, an error that only
// mentions the right word and an extra upstream turn are failures, and a daemon that never starts must not hang the run.
import { expect, test } from "bun:test";
import { RIGS, sourceModes } from "../../src/commands/conformance.ts";
import { Scene, type Outcome } from "./scene.ts";

const CLASS = "reasoning-blocks";
const CELLS = Object.keys(RIGS).length * sourceModes().length;
const SUFFIXES = Object.fromEntries(Object.entries(RIGS).map(([dialect, rig]) => [dialect, rig.suffix]));

type Fault = "none" | "answers-an-error" | "asks-another-upstream-too" | "breaks-off";

/** `java`: every configured head sends the turn on to its upstream as it came and answers a short stream. */
const gateway = (fault: Fault) => String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import net from "node:net";
import { join } from "node:path";
const fault = ${JSON.stringify(fault)};
const suffixes = ${JSON.stringify(SUFFIXES)};
const toml = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG, "utf8"));
writeFileSync(join(process.env.CLAUDEX_STATE_DIR, "mgmt-key"), "synthetic");
const answer = fault === "answers-an-error" ? [{ type: "error", message: "missing message_stop" }] : [{ type: "message_start" }, { type: "message_stop" }];
for (const head of Object.values(toml.heads)) {
  const { base_url, dialect } = toml.providers[head.provider];
  if (fault === "breaks-off") {
    net.createServer((socket) => socket.once("data", (asked) => socket.end(String(asked).startsWith("GET")
      ? "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
      : "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 1000\r\n\r\ndata: "))).listen(head.port, "127.0.0.1");
    continue;
  }
  Bun.serve({ hostname: "127.0.0.1", port: head.port, async fetch(req) {
    if (req.method === "GET") return new Response("ok");
    appendFileSync(join(import.meta.dir, "turns.log"), dialect + "\n");
    const body = await req.text();
    const other = Object.keys(suffixes).find((name) => name !== dialect);
    for (const wire of fault === "asks-another-upstream-too" ? [dialect, other] : [dialect]) {
      await (await fetch(base_url + suffixes[wire], { method: "POST", body })).text();
    }
    return new Response(answer.map((event) => "data: " + JSON.stringify(event) + "\n\n").join(""));
  } });
}
Bun.serve({ hostname: "127.0.0.1", port: toml.daemon.control_port, fetch: () => Response.json({ ok: true, pid: process.pid }) });
`;

function judge(scene: Scene, fault: Fault): Promise<Outcome> {
  scene.program("java", gateway(fault));
  return scene.run(["conformance", "--artifact", scene.write("splice.jar", ""), "--class", CLASS]);
}

const count = (text: string, part: string) => text.split(part).length - 1;

test("one class drives only its own cells, and the summary names what was graded", async () => {
  using scene = new Scene();
  const run = await judge(scene, "none");
  expect(run.text).toContain(`/${CELLS} cells pass (class ${CLASS} x `);
  expect(run.text).not.toContain("system seam");
  expect(count(scene.read("turns.log"), "\n")).toBe(CELLS);
  expect(run.text).not.toContain("did not end cleanly");
  expect(run.text).not.toContain("expected exactly one upstream turn");
});

test("an error whose text mentions message_stop, and a second upstream turn on another wire, fail every cell", async () => {
  for (const [fault, why] of [
    ["answers-an-error", "the client stream did not end cleanly in message_stop: error"],
    ["asks-another-upstream-too", "expected exactly one upstream turn"],
  ] as const) {
    using scene = new Scene();
    const run = await judge(scene, fault);
    expect(run.code).toBe(1);
    expect(count(run.text, why)).toBe(CELLS);
  }
});

test("an answer that breaks off, or a daemon that cannot start, ends the run and says so", async () => {
  using broken = new Scene();
  const cut = await judge(broken, "breaks-off");
  expect(cut.code).toBe(2);
  expect(cut.text).toContain("broke off after");

  using bare = new Scene();
  const absent = await bare.run(["conformance", "--artifact", bare.write("splice.jar", "")], { PATH: bare.bin });
  expect(absent.code).toBe(2);
  expect(absent.text).toContain("could not start java");
});
