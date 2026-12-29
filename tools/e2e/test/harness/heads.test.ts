// `e2e heads` spends real quota on real heads, so a slip on its command line must stop before a head is asked, and a
// reply that proves nothing must not read as a pass.
import { expect, test } from "bun:test";
import { mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { freePorts } from "../../../lib/testing/ports.ts";
import { Scene } from "./scene.ts";

/** A running Splice as the command finds it: `splice target` names a control server with one head, `codex`, that
 *  [head] answers for. Returns what the head was asked. */
function live(scene: Scene, head: (path: string) => Response = () => new Response(null, { status: 404 })) {
  const asked: string[] = [];
  const headServer = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch(req) {
      const path = new URL(req.url).pathname;
      asked.push(path);
      return head(path);
    },
  });
  const row = { key: "codex", label: "claudex", port: headServer.port, healthy: true, authKind: "api-key" };
  const control = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: (req) => Response.json(new URL(req.url).pathname === "/health" ? { version: "1.0.0" } : { heads: [row] }),
  });
  scene.write("mgmt-key", "synthetic");
  scene.program("splice", `console.log(${JSON.stringify(JSON.stringify({ stateDir: scene.dir, controlPort: control.port }))});`);
  return {
    asked,
    [Symbol.dispose]() {
      headServer.stop(true);
      control.stop(true);
    },
  };
}

const leftIn = (dir: string, prefix: string) => readdirSync(dir).filter((name) => name.startsWith(prefix));

// ── the command line ─────────────────────────────────────────────────────────
test("an option without its value stops the run before any head is asked", async () => {
  for (const args of [["--tier", "1", "--head"], ["--head", "--tier", "1"], ["--tier", "1", "--probe"], ["--tier"]]) {
    using scene = new Scene();
    using splice = live(scene);
    const run = await scene.run(["heads", ...args]);
    expect(run.code).toBe(2);
    expect(run.text).toContain("takes a value");
    expect(splice.asked).toEqual([]);
  }
});

test("a perf threshold that is no count is refused, not met by zero rows", async () => {
  for (const want of ["abc", "0", "1.5"]) {
    using scene = new Scene();
    using splice = live(scene);
    const run = await scene.run(["heads", "--tier", "perf-oracle"], { E2E_PERF_SINCE: "0", E2E_PERF_WANT: want });
    expect(run.code).toBe(1);
    expect(run.text).toContain("E2E_PERF_WANT must be a positive integer");
    expect(splice.asked).toEqual([]);
  }
});

// ── tier 1 ───────────────────────────────────────────────────────────────────
test("a head whose model list fails is not probed with a model from that reply", async () => {
  using scene = new Scene();
  using splice = live(scene, () => Response.json({ data: [{ id: "mini" }] }, { status: 503 }));
  const run = await scene.run(["heads", "--tier", "1"], { E2E_RECEIPT_DIR: scene.path("receipts") });
  expect(run.code).toBe(1);
  expect(run.text).toContain("/v1/models answered HTTP 503");
  expect(splice.asked).toEqual(["/v1/models"]);
});

test("count_tokens passes only on a successful reply with a count", async () => {
  for (const [status, tokens, mark] of [[200, 5, "✓"], [500, 5, "✗"], [200, -1, "✗"]] as const) {
    using scene = new Scene();
    using splice = live(scene, (path) => path.endsWith("/count_tokens")
      ? Response.json({ input_tokens: tokens }, { status })
      : new Response(null, { status: 404 }));
    const run = await scene.run(["heads", "--tier", "1"], { E2E_MODEL_CODEX: "synthetic", E2E_RECEIPT_DIR: scene.path("receipts") });
    expect(splice.asked).toContain("/v1/messages/count_tokens");
    expect(run.text).toContain(`${mark} codex/count_tokens`);
  }
});

// ── tier 2 ───────────────────────────────────────────────────────────────────
test("two runs of the same head use their own tmux server, and a head that is not signed in leaves nothing behind", async () => {
  using scene = new Scene();
  using splice = live(scene);
  scene.program("claudex", "");
  scene.program("tmux", String.raw`
import { appendFileSync } from "node:fs";
import { join } from "node:path";
const [, socket, command] = process.argv.slice(2);
appendFileSync(join(import.meta.dir, "tmux.log"), socket + " " + command + "\n");
if (command === "capture-pane") console.log("Please sign in");
if (command === "list-sessions") process.exit(1);
`);
  const runs = await Promise.all([scene.run(["heads", "--tier", "2"]), scene.run(["heads", "--tier", "2"])]);
  for (const run of runs) {
    expect(run.code).toBe(0);
    expect(run.text).toContain("SKIP codex/tui");
  }
  expect(splice.asked).toEqual([]);
  const calls = scene.read("tmux.log").trim().split("\n").map((line) => line.split(" "));
  const sockets = [...new Set(calls.map(([socket]) => socket))];
  expect(sockets).toHaveLength(2);
  for (const socket of sockets) {
    const commands = calls.filter(([of]) => of === socket).map(([, command]) => command);
    expect(commands[0]).toBe("new-session");
    expect(commands).toContain("kill-session");
  }
  expect(leftIn(scene.tmp, "splice-e2e-codex.")).toEqual([]);
  expect(readdirSync(scene.tmp).filter((name) => name.endsWith("-pane.txt"))).toHaveLength(2);
});

test("the tool-surface gate needs a planted tool whose whole name is over the cap", async () => {
  using scene = new Scene();
  using splice = live(scene);
  const scratch = scene.path("scratch");
  mkdirSync(scratch);
  const gate = (tier: string) => scene.run(["heads", "--tier", tier], { E2E_MCP_SCRATCH: scratch });
  expect((await gate("plant-oracle")).code).toBe(0);
  writeFileSync(join(scratch, "mcp-handshake.jsonl"), [
    { method: "initialize" }, { method: "tools/list", tools: ["read_process_output"] },
  ].map((row) => `${JSON.stringify(row)}\n`).join(""));
  expect((await gate("mcp-oracle")).code).toBe(0);

  const config = join(scratch, ".mcp.json");
  const { mcpServers } = JSON.parse(readFileSync(config, "utf8")) as { mcpServers: Record<string, unknown> };
  writeFileSync(config, JSON.stringify({ mcpServers: { x: Object.values(mcpServers)[0] } }));
  const short = await gate("mcp-oracle");
  expect(short.code).toBe(1);
  expect(short.text).toContain("not over the 64-char cap");
  expect(splice.asked).toEqual([]);
});

// ── the reasoning-cache probe ────────────────────────────────────────────────
type Fault = "none" | "loses-a-parallel-call" | "ends-on-max-tokens" | "never-stops";

/** `java`: a small gateway between the probe's client and its recording upstream. It keeps each reasoning item and puts
 *  it back before the call it came with, and it takes a moment to stop. */
const gateway = (fault: Fault) => String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const fault = ${JSON.stringify(fault)};
const log = (line) => appendFileSync(join(import.meta.dir, "java.log"), line + "\n");
const toml = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG, "utf8"));
const { base_url, quirks } = toml.providers.codex;
const held = new Map();
const upstream = (input) => fetch(base_url + "/responses", { method: "POST", body: JSON.stringify({ input, include: ["reasoning.encrypted_content"] }) });
const items = ({ role, content }) => typeof content === "string" ? [{ type: "message", role, content }] : content.flatMap((block) =>
  block.type === "tool_use" ? [...(held.get(block.id) ?? []), { type: "function_call", call_id: block.id, name: block.name }]
  : block.type === "tool_result" ? [{ type: "function_call_output", call_id: block.tool_use_id }] : []);
async function turn({ messages }) {
  const input = messages.flatMap(items).filter((it) => fault !== "loses-a-parallel-call" || it.type !== "function_call" || it.call_id !== "call_a1b");
  let answer = await upstream(input);
  if (answer.status === 400) answer = await upstream(input.filter((it) => it.type !== "reasoning"));
  const events = (await answer.text()).split("\n").filter((line) => line.startsWith("data: ")).map((line) => JSON.parse(line.slice(6)));
  const calls = events.filter((e) => e.item?.type === "function_call").map((e) => e.item);
  if (quirks.reasoning_cache && calls.length) held.set(calls[0].call_id, events.filter((e) => e.item?.type === "reasoning").map((e) => e.item));
  const text = events.filter((e) => e.type === "response.output_text.delta").map((e) => e.delta).join("");
  const out = calls.map(({ call_id: id, name }, index) => ({ type: "content_block_start", index, content_block: { type: "tool_use", id, name } }));
  if (text) out.push({ type: "content_block_start", index: 9, content_block: { type: "text" } }, { type: "content_block_delta", index: 9, delta: { type: "text_delta", text } });
  out.push({ type: "message_delta", delta: { stop_reason: calls.length ? "tool_use" : fault === "ends-on-max-tokens" ? "max_tokens" : "end_turn" } });
  if (fault !== "never-stops") out.push({ type: "message_stop" });
  return new Response(out.map((e) => "data: " + JSON.stringify(e) + "\n\n").join(""));
}
writeFileSync(join(process.env.CLAUDEX_STATE_DIR, "mgmt-key"), "synthetic");
process.on("SIGTERM", () => setTimeout(() => { log("stopped"); process.exit(0); }, 300));
Bun.serve({ hostname: "127.0.0.1", port: toml.heads.claudex.port, fetch: async (req) => req.method === "GET" ? new Response("ok") : turn(await req.json()) });
log("started");
`;

async function probeReasoningCache(scene: Scene, fault: Fault) {
  scene.program("java", gateway(fault));
  const [control, head, mock] = await freePorts(3);
  return scene.run(["heads", "reasoning-cache"], {
    RCP_JAR: scene.write("splice.jar", ""), RCP_CONTROL_PORT: String(control), RCP_HEAD_PORT: String(head), RCP_MOCK_PORT: String(mock),
  });
}

test("the reasoning-cache probe passes a gateway that keeps every call and ends its turn", async () => {
  using scene = new Scene();
  const run = await probeReasoningCache(scene, "none");
  expect(run.text).toContain("reasoning-cache-probe: PASS");
  expect(run.code).toBe(0);
});

test("the reasoning-cache probe refuses a lost parallel call and a turn that never ended", async () => {
  for (const [fault, why] of [
    ["loses-a-parallel-call", "wanted both parallel calls"],
    ["ends-on-max-tokens", 'stop_reason "max_tokens"'],
    ["never-stops", "no message_stop"],
  ] as const) {
    using scene = new Scene();
    const run = await probeReasoningCache(scene, fault);
    expect(run.code).toBe(1);
    expect(run.text).toContain(why);
    // The gateway was asked to stop and had stopped before its directory went away.
    const lines = scene.read("java.log").trim().split("\n");
    expect(lines.filter((line) => line === "stopped")).toHaveLength(lines.filter((line) => line === "started").length);
    expect(leftIn(scene.tmp, "splice-rcache-probe.")).toEqual([]);
  }
});
