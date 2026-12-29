// Only digests, byte and token counts, times, and finite classifications enter this local store.
import { Database } from "bun:sqlite";
import type { Generation, Last } from "./agy-generation";

const help = {
  agy_interval_events_total: "Adjacent generation intervals containing each event. Categories overlap.",
  agy_interval_fresh_tokens_total: "Fresh tokens following each event. Categories overlap.",
  agy_mcp_disconnects_total: "Unexpected MCP disconnect notices by server and category.",
  agy_origin_tokens_total: "Input by most recent observed request origin and bucket.",
  agy_generations_total: "Local planner generations by transport and observed cache read.",
  agy_output_tokens_total: "Observed generated tokens by transport and request origin.",
  agy_warm_drops_total: "Same-model calls within four minutes losing all cache reads or over half and 50k tokens.",
  agy_warm_drop_fresh_tokens_total: "Fresh input on warm drops, including new material.",
  agy_input_tokens_total: "Input tokens reported by agy, split by fresh and cached.",
  agy_checkpoint_calls_total: "Adjacent same-model generations across a summary checkpoint at any input size.",
  agy_checkpoint_fresh_tokens_total: "Fresh input on generations following a summary checkpoint.",
  agy_pairs_total: "Adjacent comparable large calls by boundary, gap and observed cache read.",
  agy_zero_read_input_tokens_total: "Fresh tokens on comparable zero-read calls, including new material.",
  agy_pair_fingerprints_total: "Comparable pairs by fingerprint coverage and cache outcome.",
  agy_input_changes_total: "Changed regions of adjacent retained prompts. One pair can change multiple regions.",
  agy_task_payload_bytes_total: "Serialized bytes of intervening task completions.",
  agy_observer_events_total: "Collector events including unrecognized records and retries.",
  splice_agy_door_turns_total: "Completed Desktop Gemini prompts by observed cache read.",
  splice_agy_door_tokens_total: "Splice Desktop Gemini observed counters. Input includes cache reads and writes.",
  splice_agy_door_sessions_total: "Splice Desktop Gemini sessions by native continuity.",
  splice_observer_turns_total: "All-provider Splice performance rows and cache observation coverage.",
  splice_observer_input_tokens_total: "Reported Splice input and observed cache reads (overlapping buckets).",
};
type Metric = keyof typeof help;
type Labels = Record<string, string>;

function boundary(before?: string, after?: string) {
  if (!before || !after) return "unknown";
  return before === after ? "same" : "changed";
}

type Recorded = Generation & { chat: string; drop?: string };

// A retained prompt may disappear on compaction. Neither its digest, a late cache
// measurement nor the collector's PID is part of the identity of the model call.
function identity(chat: string, row: Generation) {
  return JSON.stringify([chat, row.step, row.at, row.model, row.fresh]);
}

function warmDrop(previous: Last | undefined, row: Generation) {
  if (!previous?.cached || row.cached === undefined || row.model !== previous.model ||
      row.index !== previous.index + 1 || row.step <= previous.step ||
      row.at < previous.at || row.at - previous.at > 240 ||
      row.trigger === "checkpoint" || row.events?.includes("checkpoint")) return;
  if (row.cached === 0) return "zero";
  if (row.cached * 2 < previous.cached && previous.cached - row.cached > 50_000) return "partial";
}

export class Measures {
  private db: Database;
  private totals = new Map<string, number>();
  /** What the open transaction counted: published once it commits, dropped if it rolls back. */
  private staged?: Map<string, number>;

  constructor(path: string) {
    this.db = new Database(path, { create: true });
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS last(chat TEXT PRIMARY KEY, summary TEXT);
      CREATE TABLE IF NOT EXISTS observations(id INTEGER PRIMARY KEY, summary TEXT);
      CREATE TABLE IF NOT EXISTS counters(metric TEXT PRIMARY KEY, value INTEGER);
    `);
    this.migrate();
    for (const row of this.db.query<{ metric: string; value: number }, []>("SELECT * FROM counters").all()) {
      this.totals.set(row.metric, row.value);
    }
  }

  // A cursor is expendable. Counted generation identities survive a cursor eviction
  // and a rewind. Keep this service interval plus the retained inspection window.
  private claim(chat: string, row: Generation) {
    return this.db.query("INSERT OR IGNORE INTO counted(call,at) VALUES(?,?)")
      .run(identity(chat, row), row.at).changes === 1;
  }

  private migrate() {
    this.db.transaction(() => {
      if (this.db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='counted'").get()) return;
      this.db.exec("CREATE TABLE counted(call TEXT PRIMARY KEY, at INTEGER NOT NULL)");
      const receipts = this.db.query<{id: number; summary: string}, []>(
        "SELECT id,summary FROM observations ORDER BY id",
      ).all();
      // When all observations are available, rebuild only the counters derived from
      // those observations. Preserve independent Splice, MCP and observer events.
      const rebuild = receipts[0]?.id === 1;
      if (rebuild) {
        this.db.exec("DELETE FROM counters WHERE metric GLOB 'agy_*' AND metric NOT GLOB 'agy_mcp_*' AND metric NOT GLOB 'agy_observer_*'");
      }
      const cursors = new Map<string, Generation>();
      for (const item of receipts) {
        const row = JSON.parse(item.summary) as Recorded;
        const previous = cursors.get(row.chat);
        if (this.claim(row.chat, row)) {
          if (rebuild) this.count(previous, row);
          row.drop = warmDrop(previous, row);
          this.db.query("UPDATE observations SET summary=? WHERE id=?").run(JSON.stringify(row), item.id);
        } else {
          this.db.query("DELETE FROM observations WHERE id=?").run(item.id);
        }
        cursors.set(row.chat, row);
      }
    }).immediate();
  }

  private add(metric: Metric, labels: Labels, count = 1) {
    const name = metric + "{" + Object.entries(labels).map(([k, v]) => k + "=" + JSON.stringify(v)).join(",") + "}";
    this.db.query("INSERT INTO counters VALUES(?,?) ON CONFLICT(metric) DO UPDATE SET value=value+excluded.value")
      .run(name, count);
    const counts = this.staged ?? this.totals;
    counts.set(name, (counts.get(name) ?? 0) + count);
  }

  event(reason: string) { this.add("agy_observer_events_total", { reason }); }

  door(line: string) {
    const session = /\[antigravity\] door session resumed=(true|false) matched=(true|false)/.exec(line);
    if (session) {
      const kind = session[1] === "true" ? "resumed" : session[2] === "true" ? "fallback" : "new";
      this.add("splice_agy_door_sessions_total", { kind });
    }
    const usage = /\[antigravity\] door usage input=(\d+|null) output=(\d+|null) read=(\d+|null) write=(\d+|null)/.exec(line);
    if (!usage) return;
    const result = usage[3] === "null" ? "unknown" : usage[3] === "0" ? "zero" : "positive";
    this.add("splice_agy_door_turns_total", { result });
    for (const [i, bucket] of ["input", "output", "read", "write"].entries()) {
      const n = Number(usage[i + 1]);
      if (Number.isSafeInteger(n)) this.add("splice_agy_door_tokens_total", { bucket }, n);
    }
  }

  splice(row: Record<string, unknown>) {
    const input = row.usage_observed_input === 1 ? row.in_tokens : undefined;
    const read = row.usage_observed_cache_read === 1 ? row.cached_tokens : undefined;
    const observed = (v: unknown): v is number => typeof v === "number" && Number.isSafeInteger(v) && v >= 0;
    const result = !observed(read) ? "unknown" : read === 0 ? "zero" : "positive";
    this.add("splice_observer_turns_total", { result });
    if (observed(input)) this.add("splice_observer_input_tokens_total", { bucket: "input" }, input);
    if (observed(read)) this.add("splice_observer_input_tokens_total", { bucket: "read" }, read);
  }

  connection(line: string) {
    const server = /MCP server connection closed unexpectedly for (exa|eli-brain):/.exec(line)?.[1];
    if (!server) return;
    const reason = line.includes("mismatching session IDs") ? "session_id" : "other";
    this.add("agy_mcp_disconnects_total", { server, reason });
  }

  previous(chat: string): Last | undefined {
    const row = this.db.query<{ summary: string }, [string]>("SELECT summary FROM last WHERE chat=?").get(chat);
    return row && JSON.parse(row.summary) || undefined;
  }

  private pair(previous: Last, next: Generation, result: string) {
    const gap = next.at - previous.at;
    if (previous.index + 1 !== next.index || previous.step >= next.step || previous.model !== next.model || gap < 0) return;
    // Summaries can shrink a large chat far below the normal large-pair cutoff.
    const events = next.events ?? (next.trigger === "other" ? [] : [next.trigger]);
    for (const event of events) {
      this.add("agy_interval_events_total", { event, result });
      this.add("agy_interval_fresh_tokens_total", { event, result }, next.fresh);
    }
    if (next.resultBytes) this.add("agy_task_payload_bytes_total", { transport: next.transport, result }, next.resultBytes);
    if (events.includes("checkpoint")) {
      this.add("agy_checkpoint_calls_total", { result });
      this.add("agy_checkpoint_fresh_tokens_total", { result }, next.fresh);
    }
    if (previous.input < 100_000 || next.input < 100_000) return;
    const execution = boundary(previous.execution, next.execution);
    const owner = boundary(previous.owner, next.owner);
    const time = gap <= 240 ? "short" : gap <= 600 ? "medium" : "long";
    const { trigger, transport } = next;
    this.add("agy_pairs_total", { transport, execution, owner, trigger, time, result });
    if (result === "zero") {
      this.add("agy_zero_read_input_tokens_total", { transport, trigger, time }, next.fresh);
    }
    const coverage = previous.snapshot?.inputOnly && next.snapshot?.inputOnly && next.changes ? "both" : "partial";
    this.add("agy_pair_fingerprints_total", { coverage, result });
    if (coverage !== "both") return;
    const changes = next.changes ?? [];
    for (const field of changes.length ? changes : ["unchanged"]) {
      this.add("agy_input_changes_total", { field, result });
    }
    if (next.instructions) this.add("agy_input_changes_total", { field: "appended_instructions", result });
  }

  private count(previous: Last | undefined, row: Generation) {
    const result = row.cached === undefined ? "unknown" : row.cached === 0 ? "zero" : "positive";
    const origin = row.origin ?? "unknown";
    this.add("agy_origin_tokens_total", { origin, bucket: "fresh" }, row.fresh);
    if (row.cached !== undefined) this.add("agy_origin_tokens_total", { origin, bucket: "read" }, row.cached);
    this.add("agy_generations_total", { transport: row.transport, result });
    this.add("agy_input_tokens_total", { transport: row.transport, bucket: "fresh" }, row.fresh);
    if (row.cached !== undefined) this.add("agy_input_tokens_total", { transport: row.transport, bucket: "read" }, row.cached);
    if (previous) this.pair(previous, row, result);
    if (row.output !== undefined) this.add("agy_output_tokens_total", { transport: row.transport, origin }, row.output);
    const drop = warmDrop(previous, row);
    if (drop && previous) {
      const labels = { drop, transport: row.transport, execution: boundary(previous.execution, row.execution) };
      this.add("agy_warm_drops_total", labels);
      this.add("agy_warm_drop_fresh_tokens_total", labels, row.fresh);
    }
  }

  record(chat: string, rows: (Generation | { index: number })[], since: number, reset: boolean) {
    this.staged = new Map();
    try {
      this.store(chat, rows, since, reset);
      for (const [name, count] of this.staged) this.totals.set(name, (this.totals.get(name) ?? 0) + count);
    } finally {
      this.staged = undefined;
    }
  }

  private store(chat: string, rows: (Generation | { index: number })[], since: number, reset: boolean) {
    this.db.transaction(() => {
      let previous = reset ? undefined : this.previous(chat);
      if (reset) this.event("index_reset");
      for (const row of rows) {
        if (!("at" in row)) {
          previous = undefined;
          this.event("unrecognized");
          this.db.query("INSERT OR REPLACE INTO last VALUES(?,?)")
            .run(chat, JSON.stringify({ index: row.index, step: -1, at: 0, model: 0, input: 0 }));
          continue;
        }
        if (row.at >= since && this.claim(chat, row)) {
          this.count(previous, row);
          const snapshot = row.snapshot && { ...row.snapshot, inputs: undefined };
          const receipt = { chat, ...row, snapshot, drop: warmDrop(previous, row), gap: previous?.at ? row.at - previous.at : undefined,
            ownerBoundary: boundary(previous?.owner, row.owner), executionBoundary: boundary(previous?.execution, row.execution) };
          const { lastInsertRowid } = this.db.query("INSERT INTO observations(summary) VALUES(?)").run(JSON.stringify(receipt));
          if (Number(lastInsertRowid) % 128 === 0) {
            this.db.query("DELETE FROM observations WHERE id<=?").run(Number(lastInsertRowid) - 12000);
            this.db.exec("DELETE FROM last WHERE rowid IN (SELECT rowid FROM last ORDER BY rowid DESC LIMIT -1 OFFSET 4096)");
            this.db.query("DELETE FROM counted WHERE at < ? AND at < (SELECT min(json_extract(summary,'$.at')) FROM observations)").run(since);
          }
        }
        previous = row;
        this.db.query("INSERT OR REPLACE INTO last VALUES(?,?)").run(chat, JSON.stringify(row));
      }
    })();
  }

  metrics() {
    const lines = ["# HELP agy_observer_up Local generation collector is serving.", "# TYPE agy_observer_up gauge", "agy_observer_up 1"];
    for (const [name, description] of Object.entries(help)) {
      lines.push("# HELP " + name + " " + description, "# TYPE " + name + " counter");
      for (const [key, count] of this.totals) {
        if (key.startsWith(name + "{")) lines.push(key + " " + count);
      }
    }
    return lines.join("\n") + "\n";
  }

  disconnects() {
    const counts = { exa: 0, brain: 0 };
    for (const [key, count] of this.totals) {
      if (!key.startsWith("agy_mcp_disconnects_total{")) continue;
      if (key.includes('server="exa"')) counts.exa += count;
      if (key.includes('server="eli-brain"')) counts.brain += count;
    }
    return counts;
  }

  spliceTotal() {
    let count = 0;
    for (const [key, value] of this.totals) if (key.startsWith("splice_observer_turns_total{")) count += value;
    return count;
  }

  report() {
    return this.db.query<{ summary: string }, []>("SELECT summary FROM observations ORDER BY json_extract(summary,'$.at') DESC, id DESC LIMIT 50")
      .all().map(row => JSON.parse(row.summary) as Generation);
  }
}
