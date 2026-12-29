// Optional local observer. No prompts, environment variables, tool arguments, or log lines are retained.
import { closeSync, existsSync, mkdirSync, openSync, readSync, readdirSync, statSync, watch } from "node:fs";
import { dirname, join } from "node:path";
import { homedir } from "node:os";
import { fingerprint, inspect, type Generation, type Origin, type Owners, type Read } from "./agy-generation";
import { page } from "./agy-overview";
import { Measures } from "./agy-measures";
import { liveStateDir } from "../lib/state";

const home = homedir();
const root = join(home, ".gemini/antigravity-cli");
const state = join(home, ".local/state/splice-agy-observer");
const traces = liveStateDir();
// StatePaths.kt: the daemon's logs folder is beside its state folder.
const daemon = join(dirname(traces), "logs");
const logs = join(root, "log");
const conversations = join(root, "conversations");
const filePattern = /^([a-f\d-]{36})\.db(?:-wal)?$/;
const logPattern = /^(acp-server|cli)-\d{8}_\d{6}(-\d+)?\.log$/;
const perfPattern = /^[\w-]+-perf\.jsonl$/;
const MiB = 1024 * 1024;
const offsets = new Map<string, { end: number; inode: number }>();
const owners: Owners = new Map();

function tail(path: string, size: number, end: number) {
  const start = Math.max(0, end - size);
  const file = openSync(path, "r");
  try {
    const bytes = Buffer.alloc(end - start);
    const length = readSync(file, bytes, 0, bytes.length, start);
    return bytes.subarray(0, length);
  } finally {
    closeSync(file);
  }
}

const children = new Set<string>();

function originOf(text: string, chat: string, source: unknown): Origin {
  const message = text.split("<USER_REQUEST>").at(-1)?.split("</USER_REQUEST>").at(0)?.trim().slice(0, 480) ?? "";
  if (/^\[rig\] (work w_|seat )/m.test(message)) return "rig";
  if (/<cross-session-message(?: |>)/.test(message)) return "peer";
  if (message.includes("<ci-monitor-event")) return "ci";
  if (children.has(fingerprint(chat))) return "subagent";
  if (source === "SYSTEM_SDK") return "sdk";
  return message ? "explicit" : "unknown";
}

function readsOf(chat: string) {
  const path = join(root, "brain", chat, ".system_generated/logs/transcript.jsonl");
  const reads = new Map<number, Read>();
  let origin: Origin = "unknown";
  const size = statSync(path, { throwIfNoEntry: false })?.size;
  if (!size) return reads;
  const lines = tail(path, MiB, size).toString().split("\n");
  for (const line of lines) {
    if (!/PLANNER_RESPONSE|USER_INPUT|Created the following subagent:/.test(line)) continue;
    try {
      const row = JSON.parse(line);
      if (row.type === "GENERIC" && row.status === "DONE") {
        const child = /Created the following subagent:[\s\S]*?([a-f0-9]{8}-[a-f0-9-]{27})/.exec(String(row.content));
        if (child?.[1]) children.add(fingerprint(child[1]));
        if (children.size > 4096) children.delete(children.values().next().value!);
      }
      if (row.type === "USER_INPUT") origin = originOf(String(row.content ?? ""), chat, row.source);
      if (row.type === "PLANNER_RESPONSE") {
        const cached = Number.isSafeInteger(row.cache_read_tokens) && row.cache_read_tokens >= 0
          ? row.cache_read_tokens : undefined;
        const output = Number.isSafeInteger(row.output_tokens) && row.output_tokens >= 0 ? row.output_tokens : undefined;
        reads.set(row.step_index, { at: Math.floor(Date.parse(row.created_at) / 1000), fresh: row.input_tokens, cached, output, origin });
      }
    } catch (error) {
      // The bounded tail may cut off a line at either end.
      if (!(error instanceof SyntaxError)) throw error;
    }
  }
  return reads;
}

function append(path: string, visit: (line: string) => void, baseline = false) {
  const file = statSync(path, { throwIfNoEntry: false });
  if (!file?.isFile()) return;
  const prior = offsets.get(path);
  if (prior?.inode === file.ino && prior.end === file.size) return;
  const start = prior?.inode === file.ino && prior.end < file.size ? prior.end : 0;
  let end = file.size;
  if (!baseline && end > start) {
    const length = Math.min(end - start, MiB);
    const bytes = tail(path, length, end);
    const cut = bytes.lastIndexOf(10) + 1;
    const from = end - start > length ? bytes.indexOf(10) + 1 : 0;
    for (const line of bytes.subarray(from, cut).toString().split("\n")) if (line) visit(line);
    end = cut ? end - length + cut : length === MiB ? end : start;
  }
  offsets.set(path, { end, inode: file.ino });
  if (offsets.size > 2048) offsets.delete(offsets.keys().next().value!);
}

function logFile(name: string, store: Measures, baseline = false) {
  if (!logPattern.test(name)) return;
  const transport = name.startsWith("cli-") ? "cli" : "acp";
  // ACP names contain the start time and PID. CLI names establish log continuity only.
  const owner = fingerprint(name);
  append(join(logs, name), line => {
    if (!baseline) store.connection(line);
    if (!line.includes("streamGenerateContent")) return;
    const id = /ResponseID: (\S+)/.exec(line)?.[1];
    if (!id) return;
    const key = fingerprint(id);
    // Two logs with one response: no owner, and a third record must not bring one back.
    const conflict = owners.has(key) && owners.get(key)?.owner !== owner;
    owners.set(key, conflict ? undefined : { owner, transport });
    if (owners.size > 8192) owners.delete(owners.keys().next().value!);
  });
}

function recent(folder: string, pattern: RegExp, seconds: number) {
  const cutoff = Date.now() - seconds * 1000;
  return readdirSync(folder).filter(name => pattern.test(name) &&
    (statSync(join(folder, name), { throwIfNoEntry: false })?.mtimeMs ?? 0) >= cutoff);
}

function replay(id: string) {
  if (!filePattern.test(id + ".db")) throw new Error("expected a local conversation UUID");
  const store = new Measures(":memory:");
  const chat = fingerprint(id);
  const reads = readsOf(id);
  const path = join(conversations, id + ".db");
  let more = true;
  while (more) {
    const result = inspect(path, store.previous(chat), owners, () => reads);
    store.record(chat, result.rows, 0, !!result.reset);
    more = result.more;
  }
  process.stdout.write(store.metrics());
}

function run() {
  process.umask(0o077);
  mkdirSync(state, { recursive: true, mode: 0o700 });
  const store = new Measures(join(state, "measures.sqlite"));
  const pending = new Map<string, { retries: number; retained: Map<number, Generation>; seek?: number }>();
  const files = new Set<string>();
  const touched = new Set<string>();
  const since = Math.floor(Date.now() / 1000);
  const schedule = (file: string) => {
    const id = filePattern.exec(file)?.[1];
    if (!id || pending.has(id)) return;
    pending.set(id, { retries: 0, retained: new Map() });
  };
  const listen = (path: string, act: (file: string) => void) => {
    if (!existsSync(path)) return;
    watch(path, (_type, name) => { if (name) act(name); })
      .on("error", () => store.event("watch_error"));
  };
  listen(conversations, file => schedule(file));
  listen(logs, file => { if (logPattern.test(file)) files.add(file); });
  let readDoor = false;
  listen(daemon, file => { if (file === "daemon.log") readDoor = true; });
  append(join(daemon, "daemon.log"), () => {}, true);
  listen(traces, file => { if (perfPattern.test(file)) touched.add(file); });
  if (existsSync(traces)) {
    for (const file of readdirSync(traces).filter(f => perfPattern.test(f))) append(join(traces, file), () => {}, true);
  }
  if (existsSync(logs)) {
    for (const name of recent(logs, logPattern, 3600)) logFile(name, store, true);
  }
  for (const file of recent(conversations, filePattern, 3600)) schedule(file);
  store.event("start");
  let lastScan = since;
  setInterval(() => {
    try {
      if (Date.now() / 1000 - lastScan > 60) {
        lastScan = Date.now() / 1000;
        for (const file of recent(conversations, filePattern, 65)) schedule(file);
        if (existsSync(logs)) for (const name of recent(logs, logPattern, 65)) files.add(name);
      }
      for (const file of files) {
        files.delete(file);
        logFile(file, store);
      }
      if (readDoor) {
        readDoor = false;
        append(join(daemon, "daemon.log"), line => store.door(line));
      }
      for (const file of touched) {
        touched.delete(file);
        append(join(traces, file), line => {
          try {
            const row = JSON.parse(line);
            if (typeof row.in_tokens === "number" && "outcome" in row) store.splice(row);
          } catch (error) {
            if (!(error instanceof SyntaxError)) throw error;
            store.event("partial_perf");
          }
        });
      }
      for (const [id, work] of Array.from(pending).slice(0, 8)) {
        pending.delete(id);
        const path = join(conversations, id + ".db");
        if (!existsSync(path)) continue;
        try {
          const chat = fingerprint(id);
          const previous = store.previous(chat);
          const result = inspect(path, previous, owners, () => readsOf(id), since, work.retained, work.seek);
          if (result.seek !== undefined) {
            pending.set(id, { ...work, seek: result.seek });
            continue;
          }
          if (!result.rows.length) continue;
          const incomplete = result.rows.some(r => !("at" in r) || r.cached === undefined || !r.owner);
          if (incomplete && work.retries < 2) {
            pending.set(id, { ...work, retries: work.retries + 1 });
            continue;
          }
          store.record(chat, result.rows, since, !!result.reset);
          if (result.more) schedule(id + ".db");
        } catch (error) {
          store.event(error instanceof Error && "code" in error && error.code === "SQLITE_BUSY"
            ? "database_busy" : "read_error");
          if (work.retries < 3) pending.set(id, { ...work, retries: work.retries + 1 });
        }
      }
    } catch (error) {
      store.event(error instanceof Error && "code" in error && error.code === "ENOENT"
        ? "source_rotated" : "source_error");
    }
  }, 450);
  Bun.serve({
    hostname: "127.0.0.1", port: 9726,
    fetch(request) {
      const url = new URL(request.url);
      if (!["127.0.0.1:9726", "localhost:9726"].includes(request.headers.get("host") ?? "") ||
          request.method !== "GET") return new Response(null, { status: 403 });
      if (url.pathname === "/metrics") return new Response(store.metrics(), { headers: { "Content-Type": "text/plain; version=0.0.4" } });
      if (url.pathname === "/") return new Response(page(store.report(), store.spliceTotal(), store.disconnects()), { headers: { "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store", "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'" } });
      return new Response(null, { status: 404 });
    },
  });
}

if (process.argv[2] === "--replay") replay(process.argv[3] ?? "");
else run();
