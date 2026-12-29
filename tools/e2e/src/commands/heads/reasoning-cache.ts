import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { recordHandledError } from "../../../../gate/src/lib/handled-error.ts";
import { layout } from "../../../../gate/src/lib/repo.ts";
import { DaemonStartError, startDaemon as launchDaemon, type StartedDaemon } from "../../../../lib/daemon.ts";
import { readMgmtKey } from "../../../../lib/state.ts";
import { daemonEnv } from "../../daemon-env.ts";
import { portInUse } from "../../lib/port-in-use.ts";
import { bootFailure, DAEMON_READY_SECONDS, readBootLog } from "../../daemon-startup.ts";
import { HARNESS_EXIT, FatalError, note, sleep } from "./context.ts";

// =============================================================================================
// REASONING-CACHE PROBE — RC-6: live proof of the gateway-held reasoning cache.
//
// The 2026-07-23 single-shot probe validated one tool call and missed the amnesia class entirely.
// This probe drives LIVE multi-tool agentic turns through a real daemon built from this tree and
// asserts at the level that failed us: the UPSTREAM REQUEST BYTES. A local recording mock stands in
// for chatgpt.com (the item's sanctioned "local echo probe" — the daemon has no request-bytes tap),
// so every body the head sends upstream is captured and assertable, deterministically, with no
// credentials and no provider bill.
//
// Passes (fresh isolated daemon each — ports/state/config never touch the operator's live daemon):
//   ON   reasoning_cache = true (default)
//     A  3-tool task, 2 fan-out rounds: round 1 answers with ONE reasoning envelope + TWO parallel
//        function_calls; the follow-up request must carry that envelope exactly once, immediately
//        before the FIRST function_call (INJECT-ONCE-PER-TURN), and round 3 must carry both turns'
//        envelopes each in-position, none duplicated.
//   B    staleness recovery: the follow-up carrying the envelope is answered 400
//        invalid_encrypted_content; the daemon must retry ONCE with reasoning stripped and the
//        client must still see a clean successful turn (NEVER-BELOW-STATUS-QUO).
//   OFF  reasoning_cache = false: the follow-up request must carry ZERO reasoning items — the
//        status-quo amnesia wire state, recorded as the "before" of the comparison.
//
// Env:  RCP_JAR=<path>       the daemon jar (default: app/build/libs/app-all.jar). AN INPUT, NEVER
//                            BUILT FROM HERE — the shell fell back to a nested `:app:shadowJar`,
//                            and inside the gate the gradle slot is already held, so a nested
//                            gradle deadlocks or double-builds. A missing jar REFUSES, naming its
//                            producer (HARNESS_EXIT), exactly as `e2e oracle` and `e2e code-mode`.
//       RCP_CONTROL_PORT / RCP_HEAD_PORT / RCP_MOCK_PORT   defaults 3496 / 3499 / 3497
//       RCP_KEEP=1           keep the scratch dir (configs, daemon logs, recorded requests)
// =============================================================================================

export interface UpstreamRow {
  seq: number;
  scenario: string;
  outputs: number;
  status: number;
  include: string[] | null;
  input: Array<Record<string, unknown>>;
}

const COMPLETED = {
  type: "response.completed",
  response: { usage: { input_tokens: 10, output_tokens: 5, output_tokens_details: { reasoning_tokens: 3 } } },
};

const reasoningEvents = (rid: string, env: string): unknown[] => [
  { type: "response.reasoning_summary_text.delta", output_index: 0, delta: `plan ${rid} ` },
  { type: "response.output_item.done", output_index: 0, item: { type: "reasoning", id: rid, encrypted_content: env } },
];

const fnCall = (idx: number, callId: string, name: string): unknown[] => [
  { type: "response.output_item.added", output_index: idx, item: { type: "function_call", call_id: callId, name } },
  { type: "response.function_call_arguments.delta", output_index: idx, delta: "{}" },
  { type: "response.function_call_arguments.done", output_index: idx },
];

const textEvents = (idx: number, s: string): unknown[] => [
  { type: "response.output_item.added", output_index: idx, item: { type: "message" } },
  { type: "response.output_text.delta", output_index: idx, delta: s },
];

/** The scripted upstream. Scenario comes from the user text; the round comes from how many
 *  function_call_output items the transcript carries. Exported so the arms are red/green provable
 *  without a daemon. */
export function plan(scenario: string, outputs: number, hasReasoning: boolean): { status: number; payload: unknown } {
  if (scenario === "A") {
    if (outputs === 0) {
      return {
        status: 200,
        payload: [
          ...reasoningEvents("rs_a1", "env_a1"),
          ...fnCall(1, "call_a1a", "lookup_alpha"),
          ...fnCall(2, "call_a1b", "lookup_beta"),
          COMPLETED,
        ],
      };
    }
    if (outputs === 2) {
      return { status: 200, payload: [...reasoningEvents("rs_a2", "env_a2"), ...fnCall(1, "call_a2", "lookup_gamma"), COMPLETED] };
    }
    return { status: 200, payload: [...textEvents(0, "FINAL"), COMPLETED] };
  }
  if (scenario === "B") {
    if (outputs === 0) {
      return { status: 200, payload: [...reasoningEvents("rs_b1", "env_b1"), ...fnCall(1, "call_b1", "lookup_alpha"), COMPLETED] };
    }
    if (hasReasoning) {
      return {
        status: 400,
        payload: {
          error: { type: "invalid_request_error", message: "invalid_encrypted_content: could not decrypt reasoning item" },
        },
      };
    }
    return { status: 200, payload: [...textEvents(0, "RECOVERED"), COMPLETED] };
  }
  if (scenario === "OFF") {
    if (outputs === 0) {
      return { status: 200, payload: [...reasoningEvents("rs_o1", "env_o1"), ...fnCall(1, "call_o1", "lookup_alpha"), COMPLETED] };
    }
    return { status: 200, payload: [...textEvents(0, "FINAL"), COMPLETED] };
  }
  return { status: 500, payload: { error: { message: `mock: no scenario tag in request (${JSON.stringify(scenario)})` } } };
}

/**
 * The acceptance: assert the reasoning items on the UPSTREAM WIRE — presence, identity, position
 * (immediately before the turn's FIRST function_call), inject-once, strip-on-400, and the
 * cache-off 'before' state. Returns the failures (empty = green) and the two summary lines.
 */
export function assertWire(rows: UpstreamRow[]): { failures: string[]; summary: string[] } {
  const failures: string[] = [];
  const ok = (cond: boolean, msg: string): void => {
    if (!cond) failures.push(msg);
  };
  const pick = (scenario: string, outputs: number, status?: number): UpstreamRow[] => {
    const got = rows.filter(
      (r) => r.scenario === scenario && r.outputs === outputs && (status === undefined || r.status === status),
    );
    ok(got.length > 0, `no recorded request for scenario ${scenario} outputs=${outputs}${status === undefined ? "" : ` status=${status}`}`);
    return got;
  };
  const reasoningIds = (row: UpstreamRow): string[] =>
    row.input.filter((it) => it["type"] === "reasoning").map((it) => String(it["id"]));
  const idxOf = (row: UpstreamRow, type: string, field?: [string, string]): number | null => {
    const i = row.input.findIndex((it) => it["type"] === type && (!field || it[field[0]] === field[1]));
    return i < 0 ? null : i;
  };
  const inPosition = (row: UpstreamRow, rid: string, env: string, callId: string, label: string): void => {
    const ri = idxOf(row, "reasoning", ["id", rid]);
    const ci = idxOf(row, "function_call", ["call_id", callId]);
    ok(ri !== null, `${label}: reasoning ${rid} missing`);
    ok(ci !== null, `${label}: function_call ${callId} missing`);
    if (ri !== null && ci !== null) {
      ok(ci === ri + 1, `${label}: ${rid} at ${ri} not immediately before ${callId} at ${ci}`);
      ok(row.input[ri]!["encrypted_content"] === env, `${label}: ${rid} envelope mismatch`);
    }
  };

  // ON / A round 1: fresh turn — nothing to inject; include must request the envelopes back.
  for (const r of pick("A", 0)) {
    ok(reasoningIds(r).length === 0, `A r1 (seq ${r.seq}): fresh turn carries reasoning ${JSON.stringify(reasoningIds(r))}`);
    ok(
      (r.include ?? []).includes("reasoning.encrypted_content"),
      `A r1 (seq ${r.seq}): include lacks reasoning.encrypted_content — cache can never fill`,
    );
  }

  // ON / A round 2 (both parallel results in): ONE envelope, before the FIRST of the two calls.
  for (const r of pick("A", 2)) {
    ok(
      JSON.stringify(reasoningIds(r)) === JSON.stringify(["rs_a1"]),
      `A r2 (seq ${r.seq}): reasoning ids ${JSON.stringify(reasoningIds(r))}, wanted exactly ["rs_a1"]`,
    );
    inPosition(r, "rs_a1", "env_a1", "call_a1a", `A r2 (seq ${r.seq})`);
    const calls = r.input.flatMap((it, at) => (it["type"] === "function_call" ? [{ id: it["call_id"], at }] : []));
    const ids = JSON.stringify(calls.map((c) => c.id));
    ok(ids === '["call_a1a","call_a1b"]', `A r2 (seq ${r.seq}): function calls ${ids}, wanted both parallel calls once each, in order`);
    ok(calls.length === 2 && calls[1]!.at === calls[0]!.at + 1, `A r2 (seq ${r.seq}): second parallel call not adjacent — item between? (inject-once violated)`);
  }

  // ON / A round 3: both turns' envelopes, each in-position, none duplicated.
  for (const r of pick("A", 3)) {
    ok(
      JSON.stringify([...reasoningIds(r)].sort()) === JSON.stringify(["rs_a1", "rs_a2"]),
      `A r3 (seq ${r.seq}): reasoning ids ${JSON.stringify(reasoningIds(r))}, wanted [rs_a1, rs_a2]`,
    );
    inPosition(r, "rs_a1", "env_a1", "call_a1a", `A r3 (seq ${r.seq})`);
    inPosition(r, "rs_a2", "env_a2", "call_a2", `A r3 (seq ${r.seq})`);
  }

  // ON / B: the poisoned follow-up 400s, the retry is immediate, stripped, and otherwise intact.
  const bad = pick("B", 1, 400);
  const good = rows.filter((r) => r.scenario === "B" && r.outputs === 1 && r.status === 200);
  ok(bad.length === 1, `B: wanted exactly one 400'd request, got ${bad.length}`);
  ok(good.length === 1, `B: wanted exactly one stripped retry, got ${good.length}`);
  if (bad.length === 1 && good.length === 1) {
    const b0 = bad[0]!;
    const g0 = good[0]!;
    ok(JSON.stringify(reasoningIds(b0)) === JSON.stringify(["rs_b1"]), `B (seq ${b0.seq}): 400'd body should carry rs_b1`);
    ok(g0.seq === b0.seq + 1, "B: stripped retry was not the immediate next request");
    ok(reasoningIds(g0).length === 0, `B (seq ${g0.seq}): retry still carries reasoning`);
    ok(idxOf(g0, "function_call", ["call_id", "call_b1"]) !== null, `B (seq ${g0.seq}): retry lost the function_call`);
    const kept = b0.input.filter((it) => it["type"] !== "reasoning");
    ok(JSON.stringify(kept) === JSON.stringify(g0.input), `B (seq ${g0.seq}): retry differs beyond the stripped reasoning`);
  }

  // OFF: the status-quo 'before' — the follow-up is amnesiac on the wire.
  for (const r of pick("OFF", 1)) {
    ok(
      reasoningIds(r).length === 0,
      `OFF r2 (seq ${r.seq}): cache off must carry zero reasoning, got ${JSON.stringify(reasoningIds(r))}`,
    );
  }

  if (failures.length) return { failures, summary: [] };
  const onR2 = rows.filter((r) => r.scenario === "A" && r.outputs === 2)[0]!;
  return {
    failures,
    summary: [
      "  wire: before (cache off) round-2 carries 0 reasoning items — the model re-plans blind",
      `  wire: after (cache on) round-2 carries ${JSON.stringify(reasoningIds(onR2))} in-position before its ` +
        "function_call; 400 staleness strips-and-retries once; fresh turns untouched",
    ],
  };
}

/** A listening socket is not readiness: the model-list route must answer successfully. */
export async function reasoningCacheHeadReady(url: string, timeoutMs = 2000): Promise<boolean> {
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
    await response.body?.cancel();
    return response.ok;
  } catch (err) {
    recordHandledError("e2e.heads.reasoning-cache-ready", err);
    return false;
  }
}

/** Dummy ChatGPT auth: CodexAuthProvider reads the expiry from the access token's own `exp` JWT
 *  claim; a far-future claim means it never attempts a refresh, and the mock ignores the bearer. */
function probeAuthJson(): string {
  const b64url = (d: unknown): string => Buffer.from(JSON.stringify(d)).toString("base64url");
  const jwt = `${b64url({ alg: "none" })}.${b64url({ exp: 4102444800 })}.probe`;
  return JSON.stringify({
    tokens: { access_token: jwt, refresh_token: "rt_probe", account_id: "acct_probe" },
    last_refresh: "2026-01-01T00:00:00Z",
  });
}

function probeConfig(opts: { controlPort: number; headPort: number; mockPort: number; authFile: string; cache: boolean }): string {
  return `[daemon]
control_port = ${opts.controlPort}
show_reasoning = "text"
summary = "detailed"
replay_reasoning = false

[providers.codex]
dialect = "openai-responses"
base_url = "http://127.0.0.1:${opts.mockPort}"
auth = { kind = "chatgpt-oauth", file = "${opts.authFile}" }
quirks = { store = false, account_id_header = true, cache_key = "first-message-hash", effort_ceiling = "max", summary_field = true, reasoning_cache = ${opts.cache} }
[[providers.codex.models]]
id = "gpt-5.6-sol"
label = "Codex 5.6 Sol"
context_window = 400000

[heads.claudex]
provider = "codex"
port = ${opts.headPort}
discovery_prefix = "claude-codex--"
pinned_model = "gpt-5.6-sol"
[heads.claudex.claude]
command = "claudex"
`;
}

/** Anthropic-dialect client for one scripted agentic turn chain: POST /v1/messages, execute every
 *  tool_use with a scripted result, loop until end_turn. Asserts the CLIENT-side contract (no error
 *  events, expected final text, expected tool count); the wire truth is asserted from the recorder. */
async function probeClient(port: number, scenario: string, expectFinal: string, expectTools: number, mgmt: string): Promise<void> {
  const TOOLS = ["lookup_alpha", "lookup_beta", "lookup_gamma"].map((name) => ({
    name,
    description: "probe tool",
    input_schema: { type: "object", properties: {} },
  }));
  const messages: Array<Record<string, unknown>> = [
    { role: "user", content: `SCENARIO-${scenario} run the scripted task` },
  ];
  const toolsSeen: string[] = [];
  let finalText: string | null = null;

  for (let round = 0; round < 6; round++) {
    const res = await fetch(`http://127.0.0.1:${port}/v1/messages`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "anthropic-version": "2023-06-01", "x-api-key": mgmt },
      body: JSON.stringify({ model: "gpt-5.6-sol", max_tokens: 512, stream: true, messages, tools: TOOLS }),
      signal: AbortSignal.timeout(90_000),
    });
    const payload = await res.text();
    if (res.status !== 200) throw new FatalError(`head returned ${res.status}: ${payload.slice(0, 400)}`);
    interface Block {
      type?: string;
      name?: string;
      id?: string;
      text?: string;
      _text: string;
      _json: string;
    }
    const blocks = new Map<number, Block>();
    let stopReason: string | null = null;
    let stopped = false;
    for (const frame of payload.split("\n\n")) {
      for (const line of frame.split("\n")) {
        if (!line.startsWith("data:")) continue;
        const ev = JSON.parse(line.slice(5).trim()) as Record<string, unknown>;
        const t = ev["type"];
        if (t === "error") throw new FatalError(`CLIENT-FAIL[${scenario}]: error event on the wire: ${JSON.stringify(ev).slice(0, 400)}`);
        if (t === "content_block_start") {
          blocks.set(Number(ev["index"]), { ...(ev["content_block"] as object), _text: "", _json: "" } as Block);
        } else if (t === "content_block_delta") {
          const d = ev["delta"] as Record<string, unknown>;
          const b = blocks.get(Number(ev["index"]));
          if (!b) continue;
          if (d["type"] === "text_delta") b._text += String(d["text"]);
          else if (d["type"] === "input_json_delta") b._json += String(d["partial_json"]);
        } else if (t === "message_delta") {
          stopReason = String((ev["delta"] as Record<string, unknown>)["stop_reason"] ?? "") || stopReason;
        } else if (t === "message_stop") {
          stopped = true;
        }
      }
    }
    const content: Array<Record<string, unknown>> = [];
    const results: Array<Record<string, unknown>> = [];
    for (const [, b] of [...blocks.entries()].sort(([a], [c]) => a - c)) {
      if (b.type === "text" && b._text) content.push({ type: "text", text: b._text });
      else if (b.type === "tool_use") {
        toolsSeen.push(String(b.name));
        content.push({ type: "tool_use", id: b.id, name: b.name, input: JSON.parse(b._json || "{}") });
        results.push({ type: "tool_result", tool_use_id: b.id, content: "ok" });
      }
    }
    if (stopReason === "tool_use") {
      messages.push({ role: "assistant", content });
      messages.push({ role: "user", content: results });
      continue;
    }
    if (stopReason !== "end_turn" || !stopped) {
      throw new FatalError(
        `CLIENT-FAIL[${scenario}]: the final round ended with stop_reason ${JSON.stringify(stopReason)} and ${stopped ? "a" : "no"} message_stop, wanted end_turn and a message_stop`,
      );
    }
    finalText = content.filter((c) => c["type"] === "text").map((c) => String(c["text"])).join("");
    break;
  }

  if (finalText === null) throw new FatalError(`CLIENT-FAIL[${scenario}]: turn chain never reached end_turn`);
  if (!finalText.includes(expectFinal)) {
    throw new FatalError(`CLIENT-FAIL[${scenario}]: final text ${JSON.stringify(finalText)} missing ${JSON.stringify(expectFinal)}`);
  }
  if (toolsSeen.length !== expectTools) {
    throw new FatalError(`CLIENT-FAIL[${scenario}]: ${toolsSeen.length} tool calls, wanted ${expectTools}: ${JSON.stringify(toolsSeen)}`);
  }
  note(`  client[${scenario}]: ${expectTools} tool(s) executed, final ${JSON.stringify(expectFinal)} — ok`);
}

/** The reasoning-cache probe daemon's environment: its own splice.toml and state dir, and none of the
 *  caller's SPLICE_STATE_DIR family (V4-294, daemon-env.ts). */
export function reasoningCacheDaemonEnv(config: string, stateDir: string): Record<string, string> {
  return daemonEnv({ SPLICE_CONFIG: config, CLAUDEX_STATE_DIR: stateDir });
}

export async function reasoningCacheProbe(): Promise<number> {
  const controlPort = Number(process.env.RCP_CONTROL_PORT || 3496);
  const headPort = Number(process.env.RCP_HEAD_PORT || 3499);
  const mockPort = Number(process.env.RCP_MOCK_PORT || 3497);

  // THE JAR REFUSAL COMES FIRST, before a port is probed or a byte is written: the shell fell back
  // to a nested `./gradlew :app:shadowJar`, and inside the gate the gradle slot is already held, so
  // a nested gradle deadlocks or double-builds. Same contract, word for word, as oracle.ts and
  // code-mode.ts — name the producer, spawn nothing.
  const jar = process.env.RCP_JAR || join(layout().buildRoot, "app/build/libs/app-all.jar");
  if (!existsSync(jar)) {
    process.stderr.write(
      `HARNESS FAILURE: fat jar missing at ${jar} — build it first ` +
        "(bun tools/gate slot <label> -- :app:shadowJar) or pass RCP_JAR\n",
    );
    return HARNESS_EXIT;
  }

  for (const p of [controlPort, headPort, mockPort]) {
    if (await portInUse(p)) {
      note(`FATAL: port ${p} is in use — pick alternates via RCP_*_PORT (never the live daemon's 3096-3102)`);
      return 1;
    }
  }

  const scratch = mkdtempSync(join(tmpdir(), "splice-rcache-probe."));
  const record = join(scratch, "requests.jsonl");
  writeFileSync(record, "");
  const authFile = join(scratch, "auth.json");
  writeFileSync(authFile, probeAuthJson());
  mkdirSync(join(scratch, "state-on"), { recursive: true });
  mkdirSync(join(scratch, "state-off"), { recursive: true });
  const configOn = join(scratch, "splice-on.toml");
  const configOff = join(scratch, "splice-off.toml");
  writeFileSync(configOn, probeConfig({ controlPort, headPort, mockPort, authFile, cache: true }));
  writeFileSync(configOff, probeConfig({ controlPort, headPort, mockPort, authFile, cache: false }));

  // ── the recording mock upstream ────────────────────────────────────────────
  let seq = 0;
  const mock = Bun.serve({
    hostname: "127.0.0.1",
    port: mockPort,
    async fetch(req) {
      const raw = await req.text();
      const body = JSON.parse(raw || "{}") as { input?: unknown[]; include?: string[] };
      const scenario = ["OFF", "A", "B"].find((s) => raw.includes(`SCENARIO-${s}`)) ?? "?";
      const items = (body.input ?? []) as Array<Record<string, unknown>>;
      const outputs = items.filter((it) => it && it["type"] === "function_call_output").length;
      const hasReasoning = items.some((it) => it && it["type"] === "reasoning");
      const { status, payload } = plan(scenario, outputs, hasReasoning);
      seq += 1;
      appendFileSync(
        record,
        JSON.stringify({ seq, scenario, outputs, status, include: body.include ?? null, input: items }) + "\n",
      );
      if (status === 200) {
        const data = (payload as unknown[]).map((e) => `event: ${(e as { type: string }).type}\ndata: ${JSON.stringify(e)}\n\n`).join("");
        return new Response(data, { headers: { "Content-Type": "text/event-stream" } });
      }
      return new Response(JSON.stringify(payload), { status, headers: { "Content-Type": "application/json" } });
    },
  });

  let daemon: StartedDaemon | null = null;
  const startDaemon = async (config: string, stateDir: string, log: string): Promise<void> => {
    const opts = (process.env.SPLICE_JVM_OPTS || "-Xmx512m").split(/\s+/).filter(Boolean);
    const started = performance.now();
    try {
      daemon = await launchDaemon({
        jar,
        jvmArgs: opts,
        env: reasoningCacheDaemonEnv(config, stateDir),
        logFile: log,
        logMode: "w",
        isReady: () => reasoningCacheHeadReady(`http://127.0.0.1:${headPort}/v1/models`, 2000),
        timeoutMs: DAEMON_READY_SECONDS * 1000,
        pollIntervalMs: 250,
      });
    } catch (err) {
      if (err instanceof DaemonStartError) {
        const reason = err.reason === "early_exit"
          ? `daemon died on boot (exit ${err.exitCode}, signal ${err.signalCode})`
          : `head :${headPort} never became ready`;
        throw new FatalError(bootFailure(reason, (performance.now() - started) / 1000, readBootLog(log)));
      }
      throw err;
    }
  };
  const stopDaemon = async (): Promise<void> => {
    if (!daemon) return;
    await daemon.stop(10_000);
    daemon = null;
    for (let i = 0; i < 40; i++) {
      if (!(await portInUse(controlPort)) && !(await portInUse(headPort))) return;
      await sleep(250);
    }
    throw new FatalError("daemon ports never freed after kill");
  };

  try {
    note("== pass ON (reasoning_cache = true) — scenarios A (3-tool, parallel round) + B (400 strip-retry)");
    await startDaemon(configOn, join(scratch, "state-on"), join(scratch, "daemon-on.log"));
    let mgmt = readMgmtKey(join(scratch, "state-on"));
    await probeClient(headPort, "A", "FINAL", 3, mgmt);
    await probeClient(headPort, "B", "RECOVERED", 1, mgmt);
    await stopDaemon();

    note("== pass OFF (reasoning_cache = false) — status-quo wire state");
    await startDaemon(configOff, join(scratch, "state-off"), join(scratch, "daemon-off.log"));
    mgmt = readMgmtKey(join(scratch, "state-off"));
    await probeClient(headPort, "OFF", "FINAL", 1, mgmt);
    await stopDaemon();

    const rows = readFileSync(record, "utf8").split("\n").filter((l) => l.trim()).map((l) => JSON.parse(l) as UpstreamRow);
    note(`== wire assertions over ${rows.length} recorded upstream requests`);
    const { failures, summary } = assertWire(rows);
    if (failures.length) {
      note("WIRE ASSERTIONS FAILED:");
      for (const f of failures) note(`  ✗ ${f}`);
      return 1;
    }
    for (const line of summary) note(line);
    note("reasoning-cache-probe: PASS");
    return 0;
  } finally {
    const active = daemon as StartedDaemon | null;
    if (active) await active.stop(10_000);
    mock.stop(true);
    if (process.env.RCP_KEEP) note(`(kept scratch dir: ${scratch})`);
    else rmSync(scratch, { recursive: true, force: true });
  }
}
