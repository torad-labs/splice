import { readFileSync } from "node:fs";
import { join } from "node:path";
import { isErrno, recordHandledError } from "../../../../gate/src/lib/handled-error.ts";
import { note, type Report } from "./context.ts";

// ── the perf oracle ──────────────────────────────────────────────────────────
/**
 * The tier-2 oracle over the head's perf JSONL. Three assertions on the drive window:
 *   · at least `want` rows with outcome=ok landed          — a turn happened
 *   · no UNRECOVERED non-ok row landed                     — …and nothing stayed broken alongside it.
 *     Filtering to outcome=="ok" (as this once did) made a failed turn's row structurally
 *     unreadable, so a head that was alive but WRONG could not be failed by anything here.
 *   · the retry counters on every ok row are clean         — …without fighting to get there
 *
 * WHY "unrecovered" and not "any non-ok". The window is per-head WALL-CLOCK and a perf row carries
 * no session/PID discriminator, so it cannot be narrowed to the harness's own turns — a plain
 * "any non-ok row fails" reds on traffic the harness never sent. Two classes, both real here:
 *   · client_abort is recorded when the CLIENT went away — TurnDriver.kt:227 and :247, and
 *     TurnPipeline.kt:52 (TurnOutcome.ClientAbandoned). Never a head defect; an operator pressing
 *     Esc in another TUI during tier 2's multi-minute window would red the head. Live census:
 *     136 on claude-kimi, 71 on claudex. It is EXCLUDED from the fail set and reported as info.
 *   · a transient upstream 5xx that Claude Code retried successfully writes one non-ok row AND a
 *     following ok row. User-visible outcome is success, so failing it is a false red.
 * A non-ok row therefore counts as RECOVERED iff the next row OF THE SAME MODEL in the window is
 * outcome=ok — precisely "the retry worked". Measured over the live JSONLs, that adjacency is the
 * dominant shape of a blip (claudex: 63% of failure runs are a single row, p50 1735ms from the
 * failure to the next ok) while a genuinely sick head produces RUNS (claude-kimi's bad period:
 * runs of 12, 44, 83, 149 consecutive failures).
 * SAME MODEL is load-bearing (DR-49b): whole-file adjacency paired unrelated turns, and a healthy
 * model's interleaved oks pardoned EVERY failure of a broken one (fail-A, ok-B, fail-A, ok-B read
 * as zero unrecovered — proven red by the selftest fixture). `model` is the only relatedness key a
 * perf row carries (PerfStats.kt: no session/PID), so same-model concurrent traffic still
 * adjacency-pairs — the residual is stated, not solved. Lane-scoping only ever moves rows toward
 * unrecovered (live claudex window: 93 -> 89 recovered, 256 -> 260 unrecovered), so it cannot
 * newly pardon anything. Teeth check against the very window that first proved this assertion
 * (claudex ts>=1786930524162; the snapshot measured here was 107 rows, 91 ok / 16 non-ok across
 * THREE models, run lengths 1,1,1,1,5,7): whole-file pairing scored it 11 unrecovered / 5
 * pardoned, and lane-scoping reds HARDER on the same rows — 16 unrecovered / 0 pardoned, because
 * every one of those 5 pardons was itself a cross-model adjacency, the exact lie this fix closes.
 * A trailing failure with nothing after it in its lane is unrecovered by construction, so a head
 * that dies at the end of the window still reds.
 *
 * Counter semantics are verified against TurnPerf and ~200k live rows, because the obvious
 * assertions are wrong in two different ways:
 *   · TurnPerf.add() DROPS a zero delta (core/perf/TurnPerf.kt, pinned by TurnPerfTest's
 *     `RETRIES !in snap.counters`), so retries/refreshes are ABSENT on a clean turn, never 0.
 *   · `attempts` is written by UpstreamClient.kt:229, which the WebSocket runner bypasses entirely
 *     — live census: present on 99% of claude-kimi/claude-grok rows but only 4% of claudex's.
 *     So assert the VALUE where the field exists; requiring its PRESENCE would red every ws head.
 *   Hence `row[name] ?? clean` — absent reads as compliant, a written value must be right.
 *   · `search_rounds` is legitimately 1-3 on a healthy responses head (tool_search deferral, 493
 *     live claudex rows) — it is REPORTED, never asserted.
 */
export function perfRowsOk(path: string, since: number, want: number): { ok: boolean; verdict: string } {
  type Row = Record<string, unknown>;
  const rows: Row[] = [];
  let text = "";
  try {
    text = readFileSync(path, "utf8");
  } catch (err) {
    if (isErrno(err, "ENOENT")) {
      text = "";
    } else {
      throw err;
    }
  }
  for (const line of text.split("\n")) {
    if (!line.trim()) continue;
    try {
      rows.push(JSON.parse(line) as Row);
    } catch (err) {
      if (!(err instanceof SyntaxError)) throw err;
      recordHandledError("e2e.heads.perf-row-json", err);
      continue;
    }
  }
  const inWindow = rows.filter((r) => Number(r["ts"] ?? 0) >= since);
  inWindow.sort((a, b) => Number(a["ts"] ?? 0) - Number(b["ts"] ?? 0));
  const ok = inWindow.filter((r) => r["outcome"] === "ok");
  const aborts = inWindow.filter((r) => r["outcome"] === "client_abort").length;

  const tally = (outcomes: string[]): string => {
    const seen = new Map<string, number>();
    for (const o of outcomes) seen.set(o, (seen.get(o) ?? 0) + 1);
    return [...seen.entries()].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)).map(([k, v]) => `${k}x${v}`).join(", ");
  };

  // DR-49b: pair within the MODEL lane, never across the whole file — see the SAME MODEL
  // paragraph above for why raw adjacency lied green under interleaved concurrent traffic.
  const lanes = new Map<string, Row[]>();
  for (const r of inWindow) {
    const lane = String(r["model"] ?? "");
    const bucket = lanes.get(lane);
    if (bucket) bucket.push(r);
    else lanes.set(lane, [r]);
  }
  const unrecovered: string[] = [];
  const recovered: string[] = [];
  for (const lane of lanes.values()) {
    lane.forEach((r, i) => {
      const o = String(r["outcome"] ?? "");
      if (o === "ok" || o === "client_abort") return;
      const nxt = i + 1 < lane.length ? lane[i + 1]!["outcome"] : null;
      (nxt === "ok" ? recovered : unrecovered).push(o);
    });
  }

  const problems: string[] = [];
  if (ok.length < want) problems.push(`only ${ok.length} ok perf rows since window start (want >= ${want})`);
  if (unrecovered.length) problems.push("unrecovered non-ok rows in window: " + tally(unrecovered));
  for (const [name, clean] of [["attempts", 1], ["retries", 0], ["refreshes", 0]] as const) {
    const off = ok.map((r) => r[name]).filter((v) => (v ?? clean) !== clean);
    if (off.length) {
      const distinct = [...new Set(off.map((v) => Number(v)))].sort((a, b) => a - b);
      problems.push(`${name}=[${distinct.join(", ")}] on ${off.length}/${ok.length} ok rows (want ${clean})`);
    }
  }
  if (problems.length) return { ok: false, verdict: problems.join("; ") };

  const worst = ok.reduce((m, r) => Math.max(m, Number(r["total"] ?? 0)), 0);
  const carried = ok.filter((r) => "attempts" in r).length;
  const rounds = [...new Set(ok.filter((r) => "search_rounds" in r).map((r) => Number(r["search_rounds"])))].sort(
    (a, b) => a - b,
  );
  return {
    ok: true,
    verdict:
      `${ok.length} ok rows / 0 unrecovered non-ok, slowest total=${worst}ms, ` +
      `attempts==1 on ${carried}/${ok.length} rows carrying it, retries=0, refreshes=0` +
      (rounds.length ? `, search_rounds=[${rounds.join(", ")}] (informational)` : "") +
      (recovered.length ? `, retried-then-ok: ${tally(recovered)} (informational)` : "") +
      (aborts ? `, client_abort x${aborts} (informational — client went away)` : ""),
  };
}

/** The pass/fail wrapper around perfRowsOk — shared by tier 2 and the perf-oracle tier so the
 *  selftest exercises the exact gate tier 2 runs, not a lookalike. */
export function perfGate(report: Report, stateDir: string, key: string, since: number, want: number): void {
  const { ok, verdict } = perfRowsOk(join(stateDir, `${key}-perf.jsonl`), since, want);
  if (ok) {
    note(`    perf: ${verdict}`);
    report.ok(`${key}/perf-rows`);
  } else {
    report.bad(`${key}/perf-rows`, verdict);
  }
}
