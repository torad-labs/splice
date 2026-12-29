// The code-mode harnesses judge a paid comparison and the packaged bridge, so a run that proves nothing must not read as
// a pass, and nothing may be sent to a process they did not start.
import { expect, test } from "bun:test";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import {
  Budget, CALLER_SYSTEM, compareSeams, EXEC_TOOL, GUIDANCE, mockHandler, OUTPUT_BUDGET, MAX_BODY, PROBE_CASES, probeSeams, proxyHandler,
  runCompare,
} from "../../src/commands/code-mode.ts";
import { threadingHTTPServer, type Methods } from "../../src/compat/python-http.ts";
import { Scene } from "./scene.ts";

// ── the programs that stand in ───────────────────────────────────────────────
// `java`: control health on the configured port, and two heads that hand each turn to [model].
const daemon = (health: string, model = "() => ({})") => String.raw`
import { appendFileSync, readFileSync } from "node:fs";
import { join } from "node:path";
const toml = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG, "utf8"));
const seen = (req) => appendFileSync(join(import.meta.dir, "seen.log"), new URL(req.url).pathname + " " + (req.headers.get("authorization") ?? "-") + "\n");
const model = ${model};
for (const head of Object.values(toml.heads)) Bun.serve({ hostname: "127.0.0.1", port: head.port, async fetch(req) {
  seen(req);
  return req.method === "GET" ? Response.json({ ok: true }) : Response.json(model(await req.json()));
} });
Bun.serve({ hostname: "127.0.0.1", port: toml.daemon.control_port, fetch(req) { seen(req); return Response.json(${health}); } });
`;
const OWN = "{ ok: true, readyHeads: 2, pid: process.pid }";
const STRANGER = "{ ok: true, readyHeads: 2, pid: 1 }";

/** An empty archive: the prompt-only comparison reads the artifact's names before it starts anything. */
const EMPTY_ZIP = Buffer.concat([Buffer.from("PK\x05\x06"), Buffer.alloc(18)]);

const keysSent = (log: string) => log.split("\n").filter((line) => line !== "" && !line.endsWith(" -"));

// ── who may be trusted with the bearer ───────────────────────────────────────
test("the mock run stops before it sends its key when another process answers on the control port", async () => {
  using scene = new Scene();
  scene.program("java", daemon(STRANGER));
  const run = await scene.run(["code-mode", "mock", "--artifact", scene.write("splice.jar", ""), "--receipt", scene.path("receipt.json")]);
  expect(run.code).not.toBe(0);
  expect(run.text).toContain("the control port belongs to a different process");
  expect(keysSent(scene.read("seen.log"))).toEqual([]);
});

test("the paid comparison stops before any case when another process answers on the control port", async () => {
  using scene = new Scene();
  scene.program("java", daemon(STRANGER));
  const receipt = scene.path("receipt.json");
  const run = await scene.run(["code-mode", "compare", "--artifact", scene.write("splice.jar", ""),
    "--auth-file", scene.write("auth.json", "{}"), "--receipt", receipt]);
  expect(run.code).not.toBe(0);
  expect(run.text).toContain("the control port belongs to a different process");
  expect(JSON.parse(readFileSync(receipt, "utf8"))).toMatchObject({ phase: "startup", category: "foreign_control_port", runs: [] });
  expect(keysSent(scene.read("seen.log"))).toEqual([]);
});

test("an arm named after an inherited object key is no arm", async () => {
  using scene = new Scene();
  const run = await scene.run(["code-mode", "constructor"]);
  expect(run.code).toBe(2);
  expect(run.text).toContain('no such arm "constructor"');
});

// ── what the comparison counts as a correct, proven run ──────────────────────
type Call = [name: string, input: Record<string, unknown>];
interface Script {
  calls: Call[];
  answer: string;
}
const RIGHT: Record<string, Script> = {
  "settings.json": {
    calls: [["Read", { file_path: "settings.json" }], ["Write", { file_path: "settings.json", content: '{"timeout":20,"enabled":true}' }]],
    answer: "UPDATED",
  },
  "b.txt": { calls: [["Read", { file_path: "a.txt" }], ["Read", { file_path: "b.txt" }], ["Read", { file_path: "c.txt" }]], answer: "The sum is 110." },
  release: { calls: [["mcp__release__lookup", {}]], answer: "The next release is v0.4.0." },
  Agent: { calls: [["Agent", { prompt: "7 times 8" }]], answer: "The answer is **56**." },
};

/** One turn of a model that makes its script's calls in order, then answers. */
function play(scripts: Record<string, Script>, body: { messages: { role: string; content: unknown }[] }): unknown {
  const prompt = String(body.messages[0]!.content);
  const { calls, answer } = scripts[Object.keys(scripts).find((word) => prompt.includes(word))!]!;
  const call = calls[(body.messages.length - 1) / 2];
  return call
    ? { stop_reason: "tool_use", content: [{ type: "tool_use", id: `toolu_${body.messages.length}`, name: call[0], input: call[1] }] }
    : { stop_reason: "end_turn", content: [{ type: "text", text: answer }] };
}

interface Counters {
  baseline: Record<string, number>;
  code_mode: Record<string, number>;
}
const PROVEN: Counters = {
  baseline: { requests: 1, request_bytes: 100 },
  code_mode: { requests: 1, request_bytes: 100, code_tool_requests: 1 },
};

/** `code-mode probe` against two heads and a budget proxy: what the model does, and what the proxy says it saw. */
async function probe(scene: Scene, changed: Record<string, Script> = {}, counted: Counters = PROVEN) {
  const metrics: Record<string, number> = { requests: 0, request_bytes: 0, input_tokens: 0, output_tokens: 0, code_tool_requests: 0, guidance_requests: 0 };
  const head = (variant: keyof Counters) => Bun.serve({ hostname: "127.0.0.1", port: 0, async fetch(req) {
    for (const [name, by] of Object.entries(counted[variant])) metrics[name]! += by;
    return Response.json(play({ ...RIGHT, ...changed }, await req.json() as never));
  } });
  const proxy = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: () => Response.json({ ...metrics, error: null }) });
  const heads = [head("baseline"), head("code_mode")] as const;
  const receipt = scene.path("receipt.json");
  try {
    const run = await scene.run(["code-mode", "probe", "--baseline-port", String(heads[0].port), "--code-mode-port", String(heads[1].port),
      "--metrics-port", String(proxy.port), "--artifact", scene.write("splice.jar", ""), "--receipt", receipt]);
    return { ...run, receipt: JSON.parse(readFileSync(receipt, "utf8")) as { failure: string | null; runs: Record<string, unknown>[] } };
  } finally {
    await Promise.all([...heads, proxy].map((server) => server.stop(true)));
  }
}

test("a comparison whose sixteen runs are right, and which the proxy saw in the right mode, passes", async () => {
  using scene = new Scene();
  const { code, text, receipt } = await probe(scene);
  expect(code, text).toBe(0);
  expect(receipt.runs.map((row) => [row.passed, row.accounting_complete])).toEqual(Array(16).fill([true, true]));
});

const WRONG: [string, Record<string, Script>, string][] = [
  ["settings written without reading them first",
    { "settings.json": { ...RIGHT["settings.json"]!, calls: [["Read", { file_path: "a.txt" }], RIGHT["settings.json"]!.calls[1]!] } }, "lookup-edit"],
  ["a true field turned into the number 1",
    { "settings.json": { ...RIGHT["settings.json"]!, calls: [RIGHT["settings.json"]!.calls[0]!, ["Write", { file_path: "settings.json", content: '{"timeout":20,"enabled":1}' }]] } }, "lookup-edit"],
  ["a longer version that starts with the right one", { release: { ...RIGHT.release!, answer: "The next release is 0.4.01." } }, "optional-discovery"],
  ["a longer number that starts with the right one", { Agent: { ...RIGHT.Agent!, answer: "The answer is 560." } }, "background-result"],
];
test.each(WRONG)("%s is a wrong answer", async (_, changed, at) => {
  using scene = new Scene();
  const { code, receipt } = await probe(scene, changed);
  expect(code).not.toBe(0);
  expect(receipt.runs.at(-1)).toMatchObject({ case: at, passed: false });
});

const UNPROVEN: [string, Counters, string][] = [
  ["a proxy that saw no request", { baseline: {}, code_mode: {} }, "the proxy saw no model request"],
  ["a proxy that saw only model discovery", { baseline: { requests: 1 }, code_mode: { requests: 1 } }, "the proxy saw no model request"],
  ["a code-mode head that never declared the script tool", { ...PROVEN, code_mode: PROVEN.baseline }, "the proxy saw the wrong code-mode setting"],
];
test.each(UNPROVEN)("right answers do not pass with %s", async (_, counted, why) => {
  using scene = new Scene();
  const { code, text, receipt } = await probe(scene, {}, counted);
  expect(code).not.toBe(0);
  expect(text).toContain(why);
  expect(receipt.failure).toBe("ValueError");
  expect(receipt.runs.at(-1)).toMatchObject({ passed: true, accounting_complete: false });
});

test("the prompt-only comparison refuses citations of the wrong lines, and its receipt holds no prompt", async () => {
  using scene = new Scene();
  // Reads all three files whole, reports the right values, and cites each file's first line instead of the value's.
  const files = ["config/settings.toml", "config/worker.toml", "config/cache.toml"];
  scene.program("java", daemon(OWN, `(body) => {
    const file = ${JSON.stringify(files)}[(body.messages.length - 1) / 2];
    return file
      ? { stop_reason: "tool_use", content: [{ type: "tool_use", id: "toolu_" + file, name: "Read", input: { file_path: file } }] }
      : { stop_reason: "end_turn", content: [{ type: "text", text: ${JSON.stringify(JSON.stringify({
        timeout_seconds: 15, worker_concurrency: 4, cache_ttl_seconds: 60, citations: files.map((file) => `${file}:1`),
      }))} }] };
  }`));
  const receipt = scene.path("receipt.json");
  const run = await scene.run(["code-mode", "compare", "--prompt-guidance", "--artifact", scene.write("splice.jar", EMPTY_ZIP),
    "--auth-file", scene.write("auth.json", "{}"), "--receipt", receipt]);
  expect(run.code).not.toBe(0);
  const text = readFileSync(receipt, "utf8");
  const saved = JSON.parse(text);
  expect(saved.runs).toHaveLength(1);
  expect(saved.runs[0]).toMatchObject({
    passed: false, quality_checks: { checks: { timeout_seconds: true, valid_citations: true, source_evidence: true, required_sources_cited: false } },
  });
  expect(saved.experiment.kind).toBe("code-mode-prompt-guidance");
  for (const prompt of ["Investigate the supplied synthetic repository", "<code_mode_orchestration>"]) expect(text).not.toContain(prompt);
});

// ── the comparison's own clean-up ────────────────────────────────────────────
test.each([
  ["a receipt that is not an object", (path: string) => writeFileSync(path, "[]"), "object has no attribute"],
  ["a receipt that cannot be read", (path: string) => mkdirSync(path), "Is a directory"],
])("%s is reported as what it is, and the caller's bearer comes back", async (_, spoil, why) => {
  using scene = new Scene();
  scene.program("java", daemon(OWN));
  const { runComparison } = compareSeams;
  const { PATH, SPLICE_PROBE_BEARER } = process.env;
  process.env.PATH = scene.env.PATH;
  process.env.SPLICE_PROBE_BEARER = "the caller's own";
  compareSeams.runComparison = async ({ code_mode_port, receipt }) => {
    expect((await fetch(`http://127.0.0.1:${code_mode_port}/health`)).ok).toBe(true);
    spoil(receipt);
  };
  try {
    await expect(runCompare({ artifact: scene.write("splice.jar", ""), auth_file: scene.write("auth.json", "{}"), receipt: scene.path("receipt.json") }))
      .rejects.toThrow(why);
    expect(process.env.SPLICE_PROBE_BEARER).toBe("the caller's own");
  } finally {
    compareSeams.runComparison = runComparison;
    process.env.PATH = PATH;
    if (SPLICE_PROBE_BEARER === undefined) delete process.env.SPLICE_PROBE_BEARER;
    else process.env.SPLICE_PROBE_BEARER = SPLICE_PROBE_BEARER;
  }
});

// ── the budget proxy ─────────────────────────────────────────────────────────
async function serving<T>(methods: Methods, version: "HTTP/1.0" | "HTTP/1.1", use: (url: string) => Promise<T>): Promise<T> {
  const server = await threadingHTTPServer("127.0.0.1", 0, methods, version);
  const loop = server.serveForever();
  try {
    return await use(`http://127.0.0.1:${server.serverPort}`);
  } finally {
    server.shutdown();
    await server.serverClose();
    await loop;
  }
}

/** The budget proxy over a vendor that answers every request with [chunks] as they are. */
async function proxied<T>(budget: Budget, chunks: string[], use: (url: string) => Promise<T>): Promise<T> {
  const { httpsConnection } = probeSeams;
  probeSeams.httpsConnection = () => {
    const queue = chunks.map((chunk) => Buffer.from(chunk));
    const read1 = async () => (await Bun.sleep(20), queue.shift() ?? Buffer.alloc(0));
    return {
      request() {}, close() {},
      getresponse: async () => ({ status: 200, getheader: () => "text/event-stream", read: read1, read1 }),
    } as never;
  };
  try {
    return await serving(proxyHandler(budget) as Methods, "HTTP/1.1", use);
  } finally {
    probeSeams.httpsConnection = httpsConnection;
  }
}
const completed = `data: ${JSON.stringify({ type: "response.completed", response: { output: [], usage: { input_tokens: 1, output_tokens: 1 } } })}\n\n`;
const turn = (url: string) => fetch(`${url}/responses`, {
  method: "POST", headers: { Authorization: "Bearer vendor", "Content-Type": "application/json" },
  body: JSON.stringify({ model: "gpt-6-astra", reasoning: { effort: "high" }, input: [] }),
});

test("two calls at once cannot both spend the last of the allowance", async () => {
  const budget = new Budget();
  budget.output_tokens = BigInt(OUTPUT_BUDGET - 1);
  const statuses = await proxied(budget, [completed], (url) =>
    Promise.all([turn(url), turn(url)].map(async (answer) => (await answer).status)));
  expect(statuses.sort()).toEqual([200, 429]);
  expect(budget.output_tokens).toBe(BigInt(OUTPUT_BUDGET));
});

test("a frame that passes the size limit in the chunk that ends it stops the probe", async () => {
  const budget = new Budget();
  await proxied(budget, ["x".repeat(MAX_BODY), "x\n", completed], async (url) => (await turn(url)).text().catch(() => ""));
  expect(budget.error).toBe("ValueError");
});

// ── the packaged mock's evidence ─────────────────────────────────────────────
test("a background job counts as finished only when its completion message reached the model", async () => {
  const round = (...after: unknown[]) => JSON.stringify({ input: [
    { type: "additional_tools", role: "developer", tools: [{ type: "custom", name: EXEC_TOOL }] },
    { role: "developer", content: `${CALLER_SYSTEM}\n\n${GUIDANCE}` },
    { role: "user", content: PROBE_CASES.find(([name]) => name === "background-result")![1] },
    ...after,
  ] });
  const queued = { type: "custom_tool_call_output", id: "item-56", call_id: "outer-background-result", output: "queued" };
  const finished = { type: "message", role: "user", content: [{ type: "input_text", text: "Background job probe-job completed: 7 times 8 = 56." }] };
  const second = (body: string) => serving(mockHandler(new Map()), "HTTP/1.0", async (url) => {
    const post = (text: string) => fetch(`${url}/responses`, {
      method: "POST", body: text, headers: { "ChatGPT-Account-Id": "code_mode", Authorization: "Bearer x.synthetic-code_mode" },
    });
    expect((await post(round())).status).toBe(200);
    return (await post(body)).status;
  });
  expect(await second(round(queued))).toBe(400);
  expect(await second(round(queued, finished))).toBe(200);
});
