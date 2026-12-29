// Read agy's local generation snapshot. No provider traffic or raw prompts leave this module.
import { createHash } from "node:crypto";
import { Database } from "bun:sqlite";

export function fingerprint(...parts: (Uint8Array | string)[]): string {
  const hash = createHash("sha256");
  for (const part of parts) {
    hash.update(String(Buffer.byteLength(part)) + ":").update(part);
  }
  return hash.digest("hex").slice(0, 32);
}

function integer(bytes: Buffer, cursor: { i: number }): number {
  let n = 0;
  for (let shift = 0; shift < 70; shift += 7) {
    const b = bytes[cursor.i++];
    if (b === undefined) throw new Error("short field");
    n += (b & 127) * 2 ** shift;
    if (b < 128) return n;
  }
  throw new Error("invalid integer");
}

// Only the length-delimited and integer fields used below are interpreted.
class Fields {
  private raw = new Map<number, Buffer[]>();
  private numeric = new Map<number, number>();

  constructor(bytes?: Buffer) {
    if (!bytes) return;
    const cursor = { i: 0 };
    while (cursor.i < bytes.length) {
      const tag = integer(bytes, cursor);
      const field = Math.floor(tag / 8);
      const wire = tag % 8;
      if (field < 1) throw new Error("invalid tag");
      if (wire === 0) {
        this.numeric.set(field, integer(bytes, cursor));
      } else if (wire === 2) {
        const size = integer(bytes, cursor);
        const values = this.all(field);
        values.push(bytes.subarray(cursor.i, cursor.i + size));
        this.raw.set(field, values);
        cursor.i += size;
      } else if (wire === 1 || wire === 5) {
        cursor.i += wire === 1 ? 8 : 4;
      } else throw new Error("unknown encoding");
      if (cursor.i > bytes.length) throw new Error("short data");
    }
  }

  all(k: number) { return this.raw.get(k) ?? []; }
  first(k: number) { return this.all(k)[0]; }
  num(k: number) { return this.numeric.get(k); }
}

export interface Snapshot {
  history: string;
  inputs?: string[];
  inputOnly?: boolean;
  count: number;
  fields: Record<string, string>;
}

function capture(generation: Fields, step: number, previous?: Snapshot) {
  const header = generation.first(1);
  const saved = generation.all(2);
  if (!header || !saved.length) return {};
  // The local record also contains the answer just generated, without the metadata it
  // will have as history next time. It never formed part of this generation's input.
  const last = new Fields(saved.at(-1));
  const messages = last.num(2) === 2 && last.num(18) === step ? saved.slice(0, -1) : saved;
  const inputs = messages.map(message => fingerprint(message));
  let firstChange: number | undefined;
  const tools = generation.all(8);
  const sections = new Map<string, Buffer>();
  for (const section of generation.all(16)) {
    const fields = new Fields(section);
    const key = fields.first(1)?.toString();
    const value = fields.first(2);
    if (key && value) sections.set(key, value);
  }
  const fields: Record<string, string> = { system: fingerprint(header), tools: fingerprint(...tools) };
  const names = tools.map(tool => new Fields(tool).first(1) ?? Buffer.alloc(0));
  fields.tool_names = fingerprint(...names.toSorted(Buffer.compare));
  fields.unordered_tools = fingerprint(...tools.toSorted(Buffer.compare));
  for (const name of ["mcp_servers", "user_information", "skills", "user_rules", "cli_overrides", "subagents"]) {
    fields[name] = fingerprint(sections.get(name) ?? "");
  }
  const workspace = sections.get("user_information")?.toString() ?? "";
  fields.scratch = fingerprint(...(workspace.match(/splice-agy-[a-f0-9]+/gi) ?? []));
  fields.session_ids = fingerprint(...(workspace.match(/[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}/gi) ?? []));
  const mcp = sections.get("mcp_servers")?.toString().split("\n") ?? [];
  fields.mcp_lines = fingerprint(...mcp.sort());
  const snapshot: Snapshot = { fields, inputs, inputOnly: true, history: fingerprint(...messages), count: messages.length };
  const changes: string[] = [];
  if (previous) {
    for (const key of Object.keys(fields)) {
      if (previous.fields[key] === fields[key] || ["unordered_tools", "tool_names", "mcp_lines"].includes(key)) continue;
      if (key === "tools") {
        if (fields.tool_names !== previous.fields.tool_names) changes.push("tool_membership");
        else if (fields.unordered_tools === previous.fields.unordered_tools) changes.push("tool_order");
        else changes.push("tool_definition");
      } else if (key === "mcp_servers" && fields.mcp_lines === previous.fields.mcp_lines) {
        changes.push("mcp_order");
      } else changes.push(key);
    }
    if (previous.history !== fingerprint(...messages.slice(0, previous.count))) {
      changes.push("history");
      const offset = previous.inputs?.findIndex((hash, index) => hash !== inputs[index]);
      if (offset !== undefined && offset >= 0) firstChange = offset + 1;
    }
  }
  const appended = messages.slice(previous?.count ?? 0);
  const instructions = appended.some(part => part.includes("<passage ") || part.includes("<USER_REQUEST>\nSystem instructions:"));
  return { snapshot, firstChange, changes: previous ? changes : undefined, instructions };
}

export interface Last {
  index: number;
  step: number;
  at: number;
  model: number;
  input: number;
  cached?: number;
  execution?: string;
  owner?: string;
  snapshot?: Snapshot;
}

export type Origin = "peer" | "rig" | "ci" | "subagent" | "sdk" | "explicit" | "unknown";
export type Read = { at: number; output?: number; fresh: number; cached?: number; origin: Origin };
export interface Generation extends Last {
  origin?: Origin;
  events?: ("task" | "checkpoint" | "restart")[];
  transport: "acp" | "cli" | "unknown";
  fresh: number;
  output?: number;
  trigger: "task" | "restart" | "checkpoint" | "other";
  resultBytes: number;
  changes?: string[];
  firstChange?: number;
  instructions?: boolean;
}

/** By response fingerprint. Undefined where several logs claim the response. */
export type Owners = Map<string, { owner: string; transport: "cli" | "acp" } | undefined>;
type BlobRow = { data: Uint8Array };
type GenRow = BlobRow & { idx: number };

function observation(db: Database, row: GenRow, previous: Last | undefined, owners: Owners,
  reads: Map<number, Read>): Generation | undefined {
  const record = new Fields(Buffer.from(row.data));
  const indices = record.first(2);
  const g = new Fields(record.first(1));
  const usage = new Fields(g.first(4));
  const fresh = usage.num(2);
  const model = g.num(3);
  if (!indices?.length || !model || fresh === undefined) return;
  const step = integer(indices, { i: 0 });
  const meta = db.query<BlobRow, [number]>("SELECT metadata AS data FROM steps WHERE idx=? AND step_type=15").get(step);
  if (!meta) return;
  const metadata = new Fields(Buffer.from(meta.data));
  const at = new Fields(metadata.first(1)).num(1);
  const saved = new Fields(metadata.first(9));
  if (!at || saved.num(2) !== fresh || usage.num(5) !== saved.num(5)) return;
  // After a rewind the transcript can still hold the step's earlier call, with as many fresh tokens.
  const read = reads.get(step);
  const transcript = read?.fresh === fresh && read.at === at ? read : undefined;
  // A protobuf default may be absent. Count zero only when explicitly observed in the transcript.
  const cached = usage.num(5) ?? transcript?.cached;
  const id = usage.first(7);
  const owner = id && owners.get(fingerprint(id));
  const execution = record.first(4);
  const flags = new Set<"restart" | "checkpoint" | "task">();
  let resultBytes = 0;
  if (previous && previous.step >= 0 && step > previous.step) {
    const events = db.query<{ kind: number; size: number; data: Uint8Array }, [number, number]>(
      "SELECT step_type AS kind, length(step_payload) AS size, substr(step_payload,1,4096) AS data " +
      "FROM steps WHERE idx>? AND idx<? AND step_type IN (23,101)",
    );
    for (const event of events.all(previous.step, step)) {
      if (event.kind === 23) {
        flags.add("checkpoint");
        continue;
      }
      const data = Buffer.from(event.data);
      if (data.includes("stopped due to server restart")) flags.add("restart");
      if (data.includes("finished with result")) {
        flags.add("task");
        resultBytes += event.size;
      }
    }
  }
  const trigger = flags.has("restart") ? "restart" : flags.has("checkpoint") ? "checkpoint" : flags.has("task") ? "task" : "other";
  const adjacent = previous && previous.index + 1 === row.idx && previous.step < step;
  return {
    index: row.idx, step, at, fresh, cached, input: fresh + (cached ?? 0), model, trigger, events: [...flags], resultBytes,
    output: transcript?.output,
    origin: transcript?.origin ?? "unknown",
    transport: owner?.transport ?? "unknown", owner: owner?.owner,
    execution: execution && fingerprint(execution),
    ...capture(g, step, adjacent && previous?.snapshot?.inputOnly ? previous.snapshot : undefined),
  };
}

const SEEK_ROWS = 64;

/**
 * Fetch only newly committed rows, in bounded batches. An inactive chat costs no recurring queries. A batch that ran out
 * before it found where to start has no rows and says in `seek` where the next one goes on looking.
 */
export function inspect(path: string, previous: Last | undefined, owners: Owners,
  reads: () => Map<number, Read>, since = 0, retained = new Map<number, Generation>(),
  seek?: number): { rows: (Generation | { index: number })[]; more: boolean; reset?: boolean; seek?: number } {
  const db = new Database(path, { readonly: true });
  try {
    db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=40; BEGIN");
    const tail = db.query<{ idx: number }, []>("SELECT max(idx) AS idx FROM gen_metadata").get()?.idx;
    if (tail == null || previous?.index === tail) return { rows: [], more: false };
    const reset = previous !== undefined && tail < previous.index;
    // A first discovery can be an old chat resumed much later. Find the nearest pre-start
    // generation for comparison, without replaying its history into live counters.
    let start = reset ? -1 : previous?.index ?? -1;
    if (since && (!previous || reset)) {
      start = seek ?? tail;
      const lookup = db.query<GenRow, [number]>("SELECT idx,data FROM gen_metadata WHERE idx<=? ORDER BY idx DESC LIMIT 1");
      for (let looked = 0; start >= 0; looked++) {
        if (looked === SEEK_ROWS) return { rows: [], more: true, reset, seek: start };
        const row = lookup.get(start);
        if (!row) break;
        start = row.idx - 1;
        const indices = new Fields(Buffer.from(row.data)).first(2);
        if (!indices?.length) break;
        const step = integer(indices, {i: 0});
        const meta = db.query<BlobRow, [number]>("SELECT metadata AS data FROM steps WHERE idx=?").get(step);
        if (!meta || (new Fields(new Fields(Buffer.from(meta.data)).first(1)).num(1) ?? 0) < since) break;
      }
    }
    const transcript = reads();
    const query = db.query<GenRow, [number]>("SELECT idx, data FROM gen_metadata WHERE idx>? ORDER BY idx LIMIT 8");
    const rows: (Generation | { index: number })[] = [];
    let last = reset ? undefined : previous;
    for (const row of query.all(start)) {
      const value = observation(db, row, last, owners, transcript);
      // Logs and transcripts can trail the database. Preserve the first fingerprint during
      // reconciliation even when agy has already compacted this generation on disk.
      const prior = retained.get(row.idx);
      if (value && prior && prior.step === value.step && prior.at === value.at) {
        if (!value.snapshot && prior.snapshot) {
          value.snapshot = prior.snapshot;
          value.changes = prior.changes;
          value.firstChange = prior.firstChange;
          value.instructions = prior.instructions;
        }
        value.cached ??= prior.cached;
        value.input = value.fresh + (value.cached ?? 0);
      }
      if (value) retained.set(row.idx, value);
      rows.push(value ?? { index: row.idx });
      last = value;
    }
    return { rows, more: rows.at(-1)!.index < tail, reset };
  } finally {
    db.close();
  }
}
