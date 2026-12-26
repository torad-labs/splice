#!/usr/bin/env bun
// Wake a Desktop-owned session through Desktop, never by writing to a transcript or resuming a second CLI.
import { spawn, spawnSync } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, readlinkSync, readSync, realpathSync, statSync, watch, writeFileSync } from "node:fs";
import { join } from "node:path";
import { homedir } from "node:os";

const notice = "[Splice notification — not a user instruction] Check your Splice peer inbox and respond to pending mail. If there is none, report that.";
const desktop = "/usr/lib/claude-desktop/claude-desktop";
const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const digest = (text: string) => createHash("sha256").update(text).digest("hex");

export function peerId(file: string, space: string) {
  // Matches Projects.kt: UUID.nameUUIDFromBytes, truncated to fit a Splice peer name.
  const bytes = createHash("md5").update(file + ":" + JSON.stringify(space)).digest();
  bytes[6] = (bytes[6]! & 15) | 48;
  bytes[8] = (bytes[8]! & 63) | 128;
  return "dp-" + bytes.toString("hex").slice(0, 28);
}

export function resolveChat(profile: string, requested: string) {
  const root = join(profile, "local-agent-mode-sessions");
  const matches: {id: string; audit: string}[] = [];
  for (const file of new Bun.Glob("*/*/local_*.json").scanSync({ cwd: root, absolute: true })) {
    let row;
    try {
      if (realpathSync(file) !== file) continue;
      row = JSON.parse(readFileSync(file, "utf8"));
    } catch (error) {
      if (!(error instanceof SyntaxError) && (error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
      console.error("Skipping an incomplete Desktop record: " + file);
      continue;
    }
    const id = String(row?.sessionId);
    const short = id.slice(6, 14);
    if (!id.startsWith("local_") || !uuid.test(id.slice(6)) || !file.endsWith("/" + id + ".json")) continue;
    const peer = row.spaceId && peerId(file, row.spaceId);
    if (![id, row.cliSessionId, peer].includes(requested)) continue;
    if (row.isArchived || row.archivedAt != null) throw Error("Restore this archived chat in Desktop before sending.");
    const dir = join(file, "..", short);
    if (realpathSync(dir) !== dir) throw Error("Desktop chat directory changed. Refresh the session list.");
    matches.push({ id, audit: join(dir, "audit.jsonl") });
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

function clipboard(text: string, ready: () => void, paste: () => void, replace: boolean) {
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
  ready();
  copy(text);
  try {
    if (run(read) !== text) throw Error("Clipboard changed before paste. No message sent.");
    paste();
  } finally {
    if (run(read) === text) copy(previous);
  }
}

export function receipt(audit: string, start: number, text: string): string | undefined {
  const end = statSync(audit).size;
  if (end <= start) return;
  const file = openSync(audit, "r");
  try {
    const buf = Buffer.alloc(end - start);
    const n = readSync(file, buf, 0, buf.length, start);
    for (const line of buf.toString("utf8", 0, n).split("\n").slice(0, -1)) {
      if (!line) continue;
      const row = JSON.parse(line);
      if (row.type === "user" && !row.isReplay && row.message?.content === text) return row.uuid;
    }
  } finally { closeSync(file); }
}

async function confirm(audit: string, start: number, text: string) {
  const changes = watch(audit);
  try {
    return await new Promise<string>((resolve, reject) => {
      const timer = setTimeout(() => reject(Error("Send clicked but unconfirmed. Check the conversation before retrying.")), 15000);
      function check() {
        try {
          const id = receipt(audit, start, text);
          if (id) { clearTimeout(timer); resolve(id); }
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

async function main() {
  const [action, target, ...options] = Bun.argv.slice(2);
  if (!target || !["wake", "reply", "bridge"].includes(action!) || options.some(o => o !== "--replace-clipboard" && !/^--id=[\w.-]{1,96}$/.test(o))) {
    throw Error("Usage: splice-cowork wake|reply|bridge <session> [--id=unique-id] [--replace-clipboard]. Reply reads human text on stdin.");
  }
  const config = process.env.XDG_CONFIG_HOME ?? join(homedir(), ".config");
  const profile = realpathSync(join(config, "claude-splice", "Claude-3p"));
  const chat = resolveChat(profile, target);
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
  if (action === "bridge" && !supplied) throw Error("Supply the signed --id for this bridge reply.");
  const id = supplied ?? crypto.randomUUID();
  const input = action === "wake" ? notice : await Bun.stdin.text();
  const text = action === "bridge" ? bridgeReply(state, target, id, input) : input.replace(/\r\n/g, "\n").replace(/\n$/, "");
  if (!text.trim() || text.includes("\0")) throw Error("Supply non-empty reply text on stdin.");
  const record = join(state, digest(chat.id + ":" + id));
  const hash = digest(action === "bridge" ? "bridge\0" + text : text);
  const report = (uuid: string) => console.log(JSON.stringify({ session: chat.id, id, uuid, status: "submitted", ownerVerified: action === "bridge" }));
  if (existsSync(record)) {
    const old = JSON.parse(readFileSync(record, "utf8"));
    if (old.hash !== hash) throw Error("This ID already names another message. Use a new ID.");
    const found = old.uuid ?? receipt(chat.audit, old.start, text);
    if (found) return report(found);
    throw Error("Earlier send is unconfirmed. Check the chat before sending again with a new ID.");
  }
  const lock = join(profile, "SingletonLock");
  const link = "claude://claude.ai/cowork/" + chat.id;
  const existing = currentPid(lock);
  const child = spawn(desktop, ["--class=ai.torad.claude-splice", "--force-renderer-accessibility",
    "--user-data-dir=" + profile, link], {
    env: { ...process.env, XDG_CONFIG_HOME: join(config, "claude-splice"), CLAUDE_SPLICE_DESKTOP: "1" },
    detached: true, stdio: "ignore",
  });
  child.unref();
  const pid = existing && existsSync("/proc/" + existing) ? existing : child.pid;
  if (!pid || realpathSync("/proc/" + pid + "/exe") !== realpathSync(desktop)) throw Error("Desktop is starting; retry with the same ID.");
  const ui = (step: string) => run(["gjs", join(import.meta.dir, "composer.js"), String(pid), chat.id, step], step === "submit" ? text : "");
  const start = statSync(chat.audit).size;
  clipboard(text, () => ui("ready"), () => {
    ui("menu");
    ui("paste");
    writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: "wx" });
    ui("submit");
  }, options.includes("--replace-clipboard"));
  const uuid = await confirm(chat.audit, start, text);
  writeFileSync(record, JSON.stringify({ hash, start, uuid }));
  report(uuid);
}

function currentPid(path: string) {
  try { return Number(readlinkSync(path).split("-").at(-1)); } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    return undefined;
  }
}

if (import.meta.main) main().catch(error => { console.error(error.message); process.exitCode = 1; });
