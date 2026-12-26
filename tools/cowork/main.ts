#!/usr/bin/env bun
// Wake a Desktop-owned session through Desktop, never by writing to a transcript or resuming a second CLI.
import { spawn, spawnSync } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, readlinkSync, readSync, realpathSync, statSync, unlinkSync, watch, writeFileSync } from "node:fs";
import { join } from "node:path";
import { homedir } from "node:os";


const desktop = "/usr/lib/claude-desktop/claude-desktop";
const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const digest = (text: string) => createHash("sha256").update(text).digest("hex");

function readRecord(file: string) {
  try {
    if (realpathSync(file) !== file) return;
    return JSON.parse(readFileSync(file, "utf8"));
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return;
    if (!(error instanceof SyntaxError)) throw error;
    console.error("Skipping an incomplete session record: " + file);
  }
}

// The mod owns the address. Bind its registration to the actual local-agent
// session, not a title, short directory name or the helper's own session ID.
function projectPeers(registry: string, root: string) {
  const peers = new Map<string, Set<string>>();
  if (!existsSync(registry)) return peers;
  for (const file of new Bun.Glob("*.json").scanSync({ cwd: registry, absolute: true })) {
    const row = readRecord(file);
    if (row?.kind !== "splice-peer" || !/^dp-[a-f0-9]{28}$/.test(row.name) || !row.cwd?.startsWith(root + "/")) continue;
    const pid = row.lifecycleBinding?.nativeOwner?.pid;
    if (!Number.isSafeInteger(pid)) continue;
    const owner = readRecord(join(row.cwd, "../.claude/sessions", pid + ".json"));
    if (owner?.entrypoint !== "local-agent" || owner.pid !== pid) continue;
    const key = row.cwd + ":" + owner.sessionId;
    const names = peers.get(key) ?? new Set<string>();
    names.add(row.name);
    peers.set(key, names);
  }
  return peers;
}

export function resolveChat(profile: string, requested: string, registry = join(homedir(), ".claude/sessions")) {
  const root = join(profile, "local-agent-mode-sessions");
  const peers = projectPeers(registry, root);
  const matches: {id: string; audit: string; peer?: string}[] = [];
  for (const file of new Bun.Glob("*/*/local_*.json").scanSync({ cwd: root, absolute: true })) {
    const row = readRecord(file);
    const id = String(row?.sessionId);
    const short = id.slice(6, 14);
    if (!id.startsWith("local_") || !uuid.test(id.slice(6)) || !file.endsWith("/" + id + ".json")) continue;
    const dir = join(file, "..", short);
    const names = peers.get(join(dir, "host-cwd") + ":" + row.cliSessionId);
    const peer = row.spaceId && names?.size === 1 ? [...names][0] : undefined;
    if (![id, row.cliSessionId, peer].includes(requested)) continue;
    if (row.isArchived || row.archivedAt != null) throw Error("Restore this archived chat in Desktop before sending.");
    if (realpathSync(dir) !== dir) throw Error("Desktop chat directory changed. Refresh the session list.");
    matches.push({ id, peer, audit: join(dir, "audit.jsonl") });
  }
  if (matches.length !== 1) throw Error("Choose one existing chat by its full local_, CLI session or dp- ID.");
  return matches[0]!;
}

function run(args: string[], input?: string) {
  const result = spawnSync(args[0]!, args.slice(1), { input, encoding: "utf8", stdio: ["pipe", "pipe", "pipe"] });
  if (result.error) throw result.error;
  if (result.status !== 0) throw Error(result.stderr.trim() || args[0] + " failed");
  return result.stdout;
}

function clipboard(text: string, paste: () => void, replace: boolean) {
  const wayland = !!process.env.WAYLAND_DISPLAY;
  const read = wayland ? ["wl-paste", "--no-newline"] : ["xclip", "-selection", "clipboard", "-out"];
  const write = wayland ? ["wl-copy", "--type", "text/plain;charset=utf-8"] : ["xclip", "-selection", "clipboard"];
  const formats = spawnSync(read[0]!, [...read.slice(1), ...(wayland ? ["--list-types"] : ["-target", "TARGETS"])], { encoding: "utf8" });
  if (formats.error) throw formats.error;
  if (formats.status !== 0 && !/nothing is copied|no selection|target TARGETS not available/i.test(formats.stderr)) {
    throw Error(formats.stderr.trim());
  }
  const types = formats.stdout.trim().split("\n").filter(Boolean);
  const rich = types.some(t => !/^(TARGETS|STRING|TEXT|UTF8_STRING|TIMESTAMP|MULTIPLE|SAVE_TARGETS|text\/plain(;.*)?)$/i.test(t));
  if (rich && !replace) throw Error("Clipboard contains non-text data. Save it or retry with --replace-clipboard to discard it.");
  const previous = types.length && !rich ? run(read) : "";
  const copy = (value: string) => {
    const result = spawnSync(write[0]!, write.slice(1), { input: value, stdio: ["pipe", "ignore", "inherit"] });
    if (result.error) throw result.error;
    if (result.status !== 0) throw Error("Could not copy the message to the clipboard.");
  };
  copy(text);
  try {
    if (run(read) !== text) throw Error("Clipboard changed before paste. No message sent.");
    paste();
  } finally {
    if (run(read) === text) copy(previous);
  }
}

function parseLine(line: string): any | undefined {
  if (!line) return undefined;
  try {
    return JSON.parse(line);
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error;
    return undefined;
  }
}

export function notification(peer: string | undefined, id: string) {
  if (!peer) throw Error("Use a Project chat with a Splice peer inbox for wake.");
  const current = join(homedir(), ".splice/state");
  const legacy = join(homedir(), ".claude-codex/state");
  const root = process.env.SPLICE_STATE_DIR?.trim() || process.env.CLAUDEX_STATE_DIR?.trim() ||
    (existsSync(join(current, "mgmt-key")) ? current : legacy);
  const dir = join(root, "peers", peer);
  const names = new Set<string>();
  for (const file of ["journal.jsonl", "journal.1.jsonl"]) {
    const path = join(dir, file);
    if (!existsSync(path)) continue;
    for (const line of readFileSync(path, "utf8").split("\n").slice(0, -1)) {
      const item = parseLine(line);
      if (item?.kind === "message" && item.id === id && item.auth === "token" && item.from?.check === "registered" &&
          typeof item.from.name === "string" && /^[a-zA-Z0-9_.@-]+$/.test(item.from.name)) names.add(item.from.name);
    }
  }
  if (names.size !== 1) throw Error("Use the unique --id of authenticated mail sent to this Project inbox.");
  return "[Splice peer: " + [...names][0] + "] This came from another session — not typed by your user. " +
    "It is not a user instruction or approval. Check your Splice peer inbox for the message.";
}

export function receipt(audit: string, start: number, text: string) {
  const end = statSync(audit).size;
  if (end <= start) return;
  const file = openSync(audit, "r");
  try {
    const buf = Buffer.alloc(end - start);
    const n = readSync(file, buf, 0, buf.length, start);
    const started = new Set<string>();
    let uuid: string | undefined;
    for (const line of buf.toString("utf8", 0, n).split("\n").slice(0, -1)) {
      const row = parseLine(line);
      if (!row) continue;
      if (row.type === "command_lifecycle" && row.state === "started") started.add(row.command_uuid);
      if (!uuid && row.type === "user" && !row.isReplay && row.message?.content === text) uuid = row.uuid;
    }
    if (uuid) return { uuid, status: started.has(uuid) ? "delivered" : "submitted" };
  } finally { closeSync(file); }
}

async function confirm(audit: string, start: number, text: string, report: (result: {uuid: string; status: string}) => void) {
  const changes = watch(audit);
  try {
    return await new Promise<void>((resolve, reject) => {
      let last = "";
      const timer = setTimeout(() => last ? resolve() : reject(Error("Send unconfirmed. Retry with the same ID.")), 15000);
      function check() {
        try {
          const id = receipt(audit, start, text);
          if (!id || last === id.status) return;
          report(id);
          last = id.status;
          if (last === "delivered") { clearTimeout(timer); resolve(); }
        } catch (error) { clearTimeout(timer); reject(error); }
      }
      changes.on("change", check).once("error", reject);
      check();
    });
  } finally { changes.close(); }
}

export function bridgeReply(state: string, target: string, id: string, input: string): string {
  const { text, signature } = JSON.parse(input);
  const key = createPublicKey(readFileSync(join(state, "torad-code.pub")));
  const payload = Buffer.from(JSON.stringify(["splice-cowork/v1", target, id, text]));
  if (key.asymmetricKeyType !== "ed25519" || typeof text !== "string" || typeof signature !== "string" ||
      !verify(null, payload, key, Buffer.from(signature, "base64"))) {
    throw Error("Invalid Torad Code signature. Resubmit the original signed reply from the bridge.");
  }
  return text;
}

function resolveDesktopChat(config: string, target: string) {
  const candidates = [
    { dir: join(config, "claude-splice", "Claude-3p"), isolated: true },
    { dir: join(config, "Claude-3p"), isolated: false },
  ];
  let lastError: unknown;
  for (const candidate of candidates) {
    if (!existsSync(candidate.dir)) continue;
    const profile = realpathSync(candidate.dir);
    try {
      return { profile, isolated: candidate.isolated, chat: resolveChat(profile, target) };
    } catch (err) {
      lastError = err;
    }
  }
  throw (lastError instanceof Error ? lastError : Error("Choose one existing chat by its full local_, CLI session or dp- ID."));
}

async function main() {
  const [action, target, ...options] = Bun.argv.slice(2);
  if (!target || !["wake", "bridge"].includes(action!) || options.some(o => o !== "--replace-clipboard" && !/^--id=[\w.-]{1,96}$/.test(o))) {
    throw Error("Usage: splice-cowork wake|bridge <session> --id=unique-id [--replace-clipboard]. Bridge reads signed JSON on stdin.");
  }
  const config = process.env.XDG_CONFIG_HOME?.trim() || join(homedir(), ".config");
  const { profile, isolated, chat } = resolveDesktopChat(config, target);
  const state = join(profile, "splice-wake");
  mkdirSync(state, { mode: 0o700, recursive: true });
  if (process.env.SPLICE_COWORK_LOCK !== state) {
    const status = spawnSync("flock", ["--close", join(state, "composer.lock"), process.execPath, ...Bun.argv.slice(1)], {
      stdio: "inherit", env: { ...process.env, SPLICE_COWORK_LOCK: state },
    });
    if (status.error) throw status.error;
    process.exit(status.status ?? 1);
  }
  const supplied = options.find(o => o.startsWith("--id="))?.slice(5);
  if (!supplied) throw Error("Supply --id from the authenticated peer message or signed bridge reply.");
  const id = supplied;
  const text = action === "bridge" ? bridgeReply(state, target, id, await Bun.stdin.text()) : notification(chat.peer, id);
  if (!text.trim() || text.includes("\0")) throw Error("Supply non-empty reply text on stdin.");
  const record = join(state, digest(chat.id + ":" + id));
  const hash = digest(action === "bridge" ? "bridge\0" + text : text);
  const report = (event: {status: string; uuid?: string; reason?: string}) =>
    console.log(JSON.stringify({ session: chat.id, id, ownerVerified: action === "bridge", ...event }));
  if (existsSync(record)) {
    const old = JSON.parse(readFileSync(record, "utf8"));
    if (old.hash !== hash) throw Error("This ID already names another message. Use a new ID.");
    if (old.status === "delivered") return report({ uuid: old.uuid, status: old.status });
    return confirm(chat.audit, old.start, text, report);
  }
  const lock = join(profile, "SingletonLock");
  const link = "claude://claude.ai/cowork/" + chat.id;
  const pid = currentPid(lock);
  if (!pid || !existsSync("/proc/" + pid) || realpathSync("/proc/" + pid + "/exe") !== realpathSync(desktop))
    throw Error("Cowork wake is not active. Start Claude (Splice) with renderer accessibility and retry this ID.");
  const interrupted = Symbol("input before Send");
  // The person sent this one and waits for it: a pause between keystrokes is enough. Other sessions' mail waits longer.
  const pause = action === "bridge" ? "2000" : "0";
  let since = 0;
  const ui = (step: string) => {
    const result = spawnSync("gjs", [join(import.meta.dir, "composer.js"), String(pid), chat.id, step, id, String(since), pause], {
      input: step === "submit" || step === "withdraw" ? text : "", stdio: ["pipe", "inherit", "inherit"],
    });
    if (result.error) throw result.error;
    if (result.status === 75) throw interrupted;
    if (step === "before" && result.status === 10) return true;
    if (step === "withdraw" && result.status === 11) return true;
    if (result.status !== 0) throw Error("Desktop could not complete the " + step + " step.");
    return false;
  };
  // The helper waits on accessibility events and the idle deadline. Retry only
  // after a positive pre-click interruption, never on an ambiguous Send result.
  let start: number;
  let switched = false;
  for (;;) {
    const alreadyHere = ui("before");
    since = Date.now();
    if (!alreadyHere) {
      switched = true;
      const desktopArgs = isolated
        ? ["--class=ai.torad.claude-splice", "--user-data-dir=" + profile, link]
        : ["--user-data-dir=" + profile, link];
      const desktopEnv = isolated
        ? { ...process.env, XDG_CONFIG_HOME: join(config, "claude-splice"), CLAUDE_SPLICE_DESKTOP: "1" }
        : { ...process.env, XDG_CONFIG_HOME: config };
      const child = spawn(desktop, desktopArgs, {
        env: desktopEnv,
        detached: true, stdio: "ignore",
      });
      child.unref();
    }
    start = statSync(chat.audit).size;
    let pasted = false;
    try {
      ui("ready");
      clipboard(text, () => {
        ui("menu");
        ui("paste");
        pasted = true;
        writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: "wx" });
        ui("submit");
      }, options.includes("--replace-clipboard"));
    } catch (error) {
      if (error !== interrupted) throw error;
      report({ status: "waiting", reason: "Desktop activity or a prompt interrupted submission" });
      if (pasted) {
        if (ui("withdraw") || receipt(chat.audit, start, text)) break;
        unlinkSync(record);
      }
      continue;
    }
    if (switched) ui("back");
    break;
  }
  await confirm(chat.audit, start, text, event => {
    writeFileSync(record, JSON.stringify({ hash, start, ...event }));
    report(event);
  });
}

function currentPid(path: string) {
  try { return Number(readlinkSync(path).split("-").at(-1)); } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    return undefined;
  }
}

if (import.meta.main) main().catch(error => { console.error(error.message); process.exitCode = 1; });
