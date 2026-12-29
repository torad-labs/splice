#!/usr/bin/env bun
// Reach a Desktop-owned session through Desktop, never by writing to a transcript or resuming a second CLI.
import { spawn, spawnSync } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, readlinkSync, readSync, realpathSync, statSync, unlinkSync, watch, writeFileSync } from "node:fs";
import { join } from "node:path";
import { homedir, tmpdir, userInfo } from "node:os";
import { createInterface } from "node:readline";
import { type Act, ink, openRequests, over, rowsOf, runningTurn, took } from "./log.js";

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

// Deterministic `dp-` peer ID matching desktoppeers' RFC 4122 UUIDv3 (`UUID.nameUUIDFromBytes("$file:$spaceId")`).
export function desktopPeerId(file: string, spaceId: unknown): string | undefined {
  if (typeof spaceId !== "string" || !spaceId) return;
  const bytes = Buffer.from(new Bun.CryptoHasher("md5").update(file + ":" + JSON.stringify(spaceId)).digest());
  bytes[6] = (bytes[6]! & 0x0f) | 0x30;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  return "dp-" + bytes.toString("hex").slice(0, 28);
}

// The mod owns the address. Bind its registration to the actual local-agent
// session (or directly by `cwd` when the chat's CLI process has ended).
function projectPeers(registry: string, root: string) {
  const bySession = new Map<string, Set<string>>();
  const byCwd = new Map<string, Set<string>>();
  if (!existsSync(registry)) return { bySession, byCwd };
  for (const file of new Bun.Glob("*.json").scanSync({ cwd: registry, absolute: true })) {
    const row = readRecord(file);
    if (row?.kind !== "splice-peer" || !/^dp-[a-f0-9]{28}$/.test(row.name) || !row.cwd?.startsWith(root + "/")) continue;
    const cwdNames = byCwd.get(row.cwd) ?? new Set<string>();
    cwdNames.add(row.name);
    byCwd.set(row.cwd, cwdNames);
    const pid = row.lifecycleBinding?.nativeOwner?.pid;
    if (!Number.isSafeInteger(pid)) continue;
    const owner = readRecord(join(row.cwd, "../.claude/sessions", pid + ".json"));
    if (owner?.entrypoint !== "local-agent" || owner.pid !== pid) continue;
    const key = row.cwd + ":" + owner.sessionId;
    const names = bySession.get(key) ?? new Set<string>();
    names.add(row.name);
    bySession.set(key, names);
  }
  return { bySession, byCwd };
}

/** `card`: the address its decision cards have their buttons at, for a chat of a project. */
type Chat = { id: string; audit: string; peer?: string; cards?: string };

export function resolveChat(profile: string, requested: string, registry = join(homedir(), ".claude/sessions")): Chat {
  const root = join(profile, "local-agent-mode-sessions");
  const peers = projectPeers(registry, root);
  const matches: Chat[] = [];
  for (const file of new Bun.Glob("*/*/local_*.json").scanSync({ cwd: root, absolute: true })) {
    const row = readRecord(file);
    const id = String(row?.sessionId);
    const short = id.slice(6, 14);
    if (!id.startsWith("local_") || !uuid.test(id.slice(6)) || !file.endsWith("/" + id + ".json")) continue;
    const dir = join(file, "..", short);
    const hostCwd = join(dir, "host-cwd");
    const sessionNames = peers.bySession.get(hostCwd + ":" + row.cliSessionId);
    const cwdNames = peers.byCwd.get(hostCwd);
    const deterministic = desktopPeerId(file, row.spaceId);
    const registryPeer = sessionNames?.size === 1
      ? [...sessionNames][0]
      : cwdNames?.size === 1 ? [...cwdNames][0] : undefined;
    const peer = row.spaceId ? (registryPeer ?? deterministic) : undefined;
    const accepted = [id, row.cliSessionId, registryPeer, deterministic].filter((v): v is string => Boolean(v));
    if (!accepted.includes(requested)) continue;
    if (row.isArchived || row.archivedAt != null) throw Error("Restore this archived chat in Desktop before sending.");
    if (realpathSync(dir) !== dir) throw Error("Desktop chat directory changed. Refresh the session list.");
    const [space, own] = [String(row.spaceId), id.slice(6)].map(part => part.replaceAll("-", ""));
    const project = "app://localhost/epitaxy/project/chan_" + space;
    const cards = row.sessionType === "main_chat" ? project : `${project}?thread=cmsg_${space}${own}000000000000`;
    matches.push({ id, peer, audit: join(dir, "audit.jsonl"), ...(row.spaceId ? { cards } : {}) });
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

/** Lends the clipboard to a paste. `back` puts back what was there. */
type Lent = { put(text: string): Promise<void>; matches(expected: string): Promise<boolean>; back(): Promise<void> };

/**
 * GNOME's clipboard is served by whoever copied last, so the helper that gives his back stays behind to serve it. In a
 * session of its own: it outlives this program, and gives back when this one dies.
 */
function borrowClipboard(): Lent {
  const child = spawn("gjs", ["-m", join(import.meta.dir, "clipboard.js")], { detached: true, stdio: ["pipe", "pipe", "ignore"] });
  const answers = createInterface(child.stdout)[Symbol.asyncIterator]();
  const ask = async (request: object) => {
    child.stdin.write(JSON.stringify(request) + "\n");
    const answer = (await answers.next()).value;
    if (answer === "different") return false;
    if (answer !== "ok") throw Error("Could not use the clipboard.");
    return true;
  };
  return {
    async put(text) { await ask({ text }); },
    matches: expected => ask({ expected }),
    async back() {
      await ask({ back: true });
      child.stdin.end();
      child.stdout.destroy();
      child.unref();
    },
  };
}

/** X11 has no such helper: plain text is put back, anything else needs his word first. */
function borrowXClipboard(replace: boolean): Lent {
  const read = ["xclip", "-selection", "clipboard", "-out"];
  const formats = spawnSync(read[0]!, [...read.slice(1), "-target", "TARGETS"], { encoding: "utf8" });
  if (formats.error) throw formats.error;
  if (formats.status !== 0 && !/target TARGETS not available/i.test(formats.stderr)) throw Error(formats.stderr.trim());
  const types = formats.stdout.trim().split("\n").filter(Boolean);
  const rich = types.some(t => !/^(TARGETS|STRING|TEXT|UTF8_STRING|TIMESTAMP|MULTIPLE|SAVE_TARGETS|text\/plain(;.*)?)$/i.test(t));
  if (rich && !replace) throw Error("Clipboard contains non-text data. Save it or retry with --replace-clipboard to discard it.");
  const previous = types.length && !rich ? run(read) : "";
  let last = "";
  const copy = (value: string) => {
    const result = spawnSync("xclip", ["-selection", "clipboard"], { input: value, stdio: ["pipe", "ignore", "inherit"] });
    if (result.error) throw result.error;
    if (result.status !== 0) throw Error("Could not copy the message to the clipboard.");
    last = value;
  };
  return {
    put: async text => copy(text),
    async matches(expected) {
      const copied = run(read);
      if (copied.trimEnd() !== expected) return false;
      last = copied;
      return true;
    },
    async back() { if (run(read) === last) copy(previous); },
  };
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

function spliceStateDir() {
  const current = join(homedir(), ".splice/state");
  const legacy = join(homedir(), ".claude-codex/state");
  return process.env.SPLICE_STATE_DIR?.trim() || process.env.CLAUDEX_STATE_DIR?.trim() ||
    (existsSync(join(current, "mgmt-key")) ? current : legacy);
}

function peerStateDir(peer: string) {
  return join(spliceStateDir(), "peers", peer);
}

/** Match DesktopProjectMail: only a token-authenticated, registered envelope can supply the sender ID. */
function projectMail(peer: string | undefined, id: string) {
  if (!peer) throw Error("Use a Project chat with a Splice peer inbox for wake.");
  const dir = peerStateDir(peer);
  const mails = new Map<string, string[]>();
  const address = (x: unknown): x is string => typeof x === "string" && /^[a-zA-Z0-9_.@-]+$/.test(x);
  for (const file of ["journal.jsonl", "journal.1.jsonl"]) {
    const path = join(dir, file);
    if (!existsSync(path)) continue;
    for (const line of readFileSync(path, "utf8").split("\n").slice(0, -1)) {
      const item = parseLine(line);
      if (item?.kind !== "message" || item.id !== id || item.auth !== "token" || item.from?.check !== "registered" ||
          typeof item.text !== "string") continue;
      const { claimedName, name, sessionId } = item.from;
      const sender = [claimedName, name, sessionId].find(address);
      if (!sender) continue;
      const text = `Message from the session ${sender} (mail ${id}):\n\n${item.text}`;
      // Old wakes used the title; old steers used the envelope ID. Never send either untagged form again.
      mails.set(text, [text, ...[sender, name].filter(n => typeof n === "string").map(n =>
        `Message from the session ${n}:\n\n${item.text}`)]);
    }
  }
  if (mails.size !== 1) throw Error("Use the unique --id of authenticated mail sent to this Project inbox.");
  const [text, formats] = [...mails][0]!;
  const steerId = "peer-" + digest(peer + "\0" + id).slice(0, 32);
  const entered = () => {
    const entry = readRecord(join(spliceStateDir(), "desktop-steer.json"))?.accepted?.[steerId];
    return entry?.target === peer && entry.delivery === "entered" &&
      formats.some(words => digest(peer + "\0" + words.trim()) === entry.digest);
  };
  return { text, formats, entered };
}

export function mailed(peer: string | undefined, id: string) {
  return projectMail(peer, id).text;
}

/** Marks the delivered mail read in the peer inbox so the chat does not fetch it a second time. */
export function markRead(peer: string | undefined, id: string) {
  if (!peer) return;
  const dir = peerStateDir(peer);
  let seq: number | undefined;
  for (const file of ["journal.jsonl", "journal.1.jsonl"]) {
    const path = join(dir, file);
    if (!existsSync(path)) continue;
    for (const line of readFileSync(path, "utf8").split("\n").slice(0, -1)) {
      const item = parseLine(line);
      if (item?.kind === "message" && item.id === id && Number.isSafeInteger(item.seq)) seq = item.seq;
    }
    if (seq !== undefined) break;
  }
  if (seq === undefined) return;
  const cursor = join(dir, "read.cursor");
  const held = existsSync(cursor) ? Number(readFileSync(cursor, "utf8").trim()) : 0;
  if (!Number.isSafeInteger(held) || seq > held) writeFileSync(cursor, String(seq), { mode: 0o600 });
}

/** The rows Desktop logged from an offset on. */
function since(audit: string, start: number) {
  const buf = Buffer.alloc(Math.max(0, statSync(audit).size - start));
  const file = openSync(audit, "r");
  try { return rowsOf(buf.toString("utf8", 0, readSync(file, buf, 0, buf.length, start))); } finally { closeSync(file); }
}

/** Whether these are his words. Desktop may put what he is looking at ahead of them, in tags. */
function hisWords(content: unknown, text: string) {
  const logged = Array.isArray(content) ? content.map(part => part.text ?? "").join("\n") : content;
  if (typeof logged !== "string") return false;
  // An address written without its scheme is kept as a link to itself.
  const said = logged.replace(/\[([^\]\s]+)\]\((?:https?:\/\/|mailto:)\1\/?\)/g, "$1");
  return ink(said) === ink(text) || (said.startsWith("<") && ink(said).endsWith(ink(text)));
}

export function receipt(audit: string, start: number, text: string, uuid?: string, qualified?: string) {
  const started = new Set<string>();
  for (const row of since(audit, start)) {
    if (row.type === "command_lifecycle" && row.state === "started") started.add(row.command_uuid);
    if (!uuid && row.type === "user" && !row.isReplay &&
        (hisWords(row.message?.content, text) || (qualified && hisWords(row.message?.content, qualified)))) uuid = row.uuid;
  }
  return uuid ? { uuid, status: started.has(uuid) ? "delivered" : "submitted" } : undefined;
}

type Receipt = { uuid?: string | undefined; status: string };
const confirmationMs = 15_000;
const desktopText = (words: string) => words.replace(/\r\n?|[\v\f\u2028\u2029]/g, "\n").replace(/[\0-\x08\x0e-\x1f\x7f]/g, "").trim();

async function confirm(audit: string, look: () => Receipt | undefined, report: (result: Receipt) => void) {
  const changes = watch(audit);
  try {
    return await new Promise<void>((resolve, reject) => {
      let last = "";
      const timer = setTimeout(() => last ? resolve() : reject(Error("Send unconfirmed. Retry with the same ID.")), confirmationMs);
      function check() {
        try {
          const seen = look();
          if (!seen || last === seen.status) return;
          report(seen);
          last = seen.status;
          if (last === "delivered") { clearTimeout(timer); resolve(); }
        } catch (error) { clearTimeout(timer); reject(error); }
      }
      changes.on("change", check).once("error", reject);
      check();
    });
  } finally { changes.close(); }
}

/** What the signed-in bridge asks for, once its signature holds for this chat, this ID and these exact words. */
function signed(state: string, version: string, target: string, id: string, input: string, field: "text" | "act"): string {
  const { [field]: body, signature } = JSON.parse(input);
  const key = createPublicKey(readFileSync(join(state, "torad-code.pub")));
  const payload = Buffer.from(JSON.stringify([version, target, id, body]));
  if (key.asymmetricKeyType !== "ed25519" || typeof body !== "string" || typeof signature !== "string" ||
      !verify(null, payload, key, Buffer.from(signature, "base64"))) {
    throw Error("Invalid Torad Code signature. Resubmit the original signed request from the bridge.");
  }
  return body;
}
export const bridgeReply = (state: string, target: string, id: string, input: string) => signed(state, "splice-cowork/v1", target, id, input, "text");
export const bridgeAct = (state: string, target: string, id: string, input: string): Act => JSON.parse(signed(state, "splice-cowork/act/v1", target, id, input, "act"));

/** Whether what a request is tied to stands now, by Desktop's own log, or `behind` another prompt, which Desktop shows first. */
export function stands(act: Act, audit: string): boolean | "behind" {
  const log = readFileSync(audit, "utf8");
  if (act.kind === "stop") return runningTurn(rowsOf(log)) === act.turn;
  if (act.card) {
    const about = rowsOf(log.split("\n").filter(line => line.includes(act.card!)).join("\n") + "\n");
    return about.length > 0 && !over(act, about);
  }
  const at = openRequests(rowsOf(log)).findIndex(({ uuid }) => uuid === act.request);
  return at > 0 ? "behind" : at === 0;
}

/**
 * Text in the pieces it is pasted in: Desktop turns a longer paste into an attached file. A piece ends after a space or
 * a line where it can.
 */
export function pieces(text: string, most = 3500): string[] {
  const chars = Array.from(text);
  const out: string[] = [];
  for (let from = 0; from < chars.length;) {
    let to = Math.min(chars.length, from + most);
    if (to < chars.length) for (let back = to; back > from; back--) if (/\s/.test(chars[back - 1]!)) { to = back; break; }
    out.push(chars.slice(from, to).join(""));
    from = to;
  }
  return out;
}

/** One request at a time touches the window. Held by a child, so it is let go however this program ends. */
async function lock(path: string): Promise<() => void> {
  const holder = spawn("flock", ["--close", path, "sh", "-c", "echo; exec cat"], { stdio: ["pipe", "pipe", "inherit"] });
  await new Promise<void>((resolve, reject) => holder.stdout.once("data", () => resolve()).once("end", () => reject(Error("Could not take the window's lock."))));
  return () => void holder.stdin.end();
}

const FEATURES = ["act", "links", "long", "clipboard", "mid-turn", "bridge-now", "link", "act-now", "phone-at-rest"];

/** Only an ordinary bridge signature authorizes steer. Never turn a card or prompt answer into a new prompt. */
type Bridge = { target: string; id: string; text: string; signature: string };
type Delivery = "not_active" | "handed" | "entered" | "missed" | "unknown";

class SteerConflict extends Error {}
class SteerUnavailable extends Error {}

async function steer(message: Bridge, statusOnly: boolean): Promise<Delivery> {
  const port = Number(process.env.SPLICE_CONTROL_PORT || process.env.CONTROL_PROXY_PORT || 3096);
  const url = "http://127.0.0.1:" + port + "/api/desktop/steer";
  const key = readFileSync(join(spliceStateDir(), "mgmt-key"), "utf8").trim();
  const response = await fetch(statusOnly ? url + "/" + encodeURIComponent(message.id) : url, {
    method: statusOnly ? "GET" : "POST",
    headers: { Authorization: "Bearer " + key, "Content-Type": "application/json" },
    body: statusOnly ? undefined : JSON.stringify(message),
    redirect: "error",
    signal: AbortSignal.timeout(5000),
  });
  if (response.status === 409) throw new SteerConflict("This ID already names another message. Use a new ID.");
  if (!statusOnly && [401, 403, 404, 503].includes(response.status)) {
    throw new SteerUnavailable("Waiting for the signed reply service (HTTP " + response.status + ")");
  }
  if (!response.ok) throw Error("Splice returned HTTP " + response.status + " for the signed reply.");
  const { id, target, delivery } = await response.json() as { id: string; target: string; delivery: Delivery };
  if (id !== message.id || target !== message.target ||
      !["not_active", "handed", "entered", "missed", "unknown"].includes(delivery)) {
    throw Error("Splice did not identify this signed reply.");
  }
  return delivery;
}

/** Asks the GNOME extension. Null where the extension isn't on the bus. */
function lender(method: "Elsewhere" | "Lend" | "Back", pid: number): boolean | null {
  const said = spawnSync("busctl", ["--user", "call", "ai.torad.KeyboardLender", "/ai/torad/KeyboardLender", "ai.torad.KeyboardLender", method, "u", String(pid)], { encoding: "utf8" });
  if (said.error) throw said.error;
  if (said.status !== 0) return null;
  return said.stdout.trim() === "b true";
}

function remoteKeyboardCheck(pid: number): "active" | "elsewhere" | "locked" | "unavailable" {
  const said = spawnSync("gjs", ["-m", join(import.meta.dir, "remote-keyboard.js"), "check", String(pid)], { encoding: "utf8" });
  if (said.error || said.status !== 0) return "unavailable";
  const line = said.stdout.trim();
  return line === "active" || line === "elsewhere" || line === "locked" ? line : "unavailable";
}

function remoteActiveWindowPid(): number | "locked" | undefined {
  const said = spawnSync("gjs", ["-m", join(import.meta.dir, "remote-keyboard.js"), "active"], { encoding: "utf8" });
  if (said.error || said.status !== 0) return undefined;
  const line = said.stdout.trim();
  if (line === "locked") return "locked";
  const pid = Number(line);
  return Number.isSafeInteger(pid) && pid >= 0 ? pid : undefined;
}

function restoreRemoteKeyboard(origPid: number, claudePid: number): number {
  const said = spawnSync("gjs", ["-m", join(import.meta.dir, "remote-keyboard.js"), "restore", String(origPid), String(claudePid)], { encoding: "utf8" });
  if (said.error || said.status !== 0) return 0;
  const match = said.stdout.trim().match(/^returned\s+(\d+)$/);
  return match ? Number(match[1]) : 0;
}

function startRemoteFocusGuard(origPid: number, claudePid: number): { wait: (ms: number) => Promise<number>; stop: () => Promise<number> } {
  const child = spawn("gjs", ["-m", join(import.meta.dir, "remote-keyboard.js"), "guard-restore", String(origPid), String(claudePid), "1500"], {
    stdio: ["ignore", "pipe", "ignore"],
  });
  let out = "";
  child.stdout.setEncoding("utf8");
  child.stdout.on("data", (chunk: string) => { out += chunk; });
  const done = new Promise<number>(resolve => {
    child.once("exit", () => {
      const match = out.trim().match(/^returned\s+(\d+)$/);
      resolve(match ? Number(match[1]) : 0);
    });
    child.once("error", () => resolve(0));
  });
  let stopped = false;
  const stop = async () => {
    if (!stopped) {
      stopped = true;
      if (child.exitCode === null) child.kill("SIGTERM");
    }
    return done;
  };
  return {
    wait: async (ms: number) => {
      const result = await Promise.race([done, Bun.sleep(ms).then(() => -1)]);
      return result >= 0 ? result : await stop();
    },
    stop,
  };
}

function keyHoldArgs(): string[] {
  const override = process.env.SPLICE_KEY_HOLD_CMD?.trim();
  return override ? [override] : ["bun", join(import.meta.dir, "key-hold.ts")];
}

function keyHoldAvailable(): boolean {
  const [cmd, ...rest] = keyHoldArgs();
  const said = spawnSync(cmd!, [...rest, "check"], { encoding: "utf8" });
  return !said.error && said.status === 0 && said.stdout.trim() === "ok";
}

type KeyHold = {
  grabbed: true;
  onExpiring: (cb: () => void) => void;
  release: () => Promise<"released" | "timeout">;
} | { grabbed: false; reason: "held" | "unavailable" };

async function startKeyHold(): Promise<KeyHold> {
  const [cmd, ...rest] = keyHoldArgs();
  const child = spawn(cmd!, [...rest, "hold"], { stdio: ["pipe", "pipe", "ignore"] });
  let trailing = "";
  const first = await new Promise<string>(resolve => {
    let buf = "";
    const done = (value: string) => { child.stdout.off("data", onData); child.off("exit", onExit); resolve(value); };
    const onData = (chunk: Buffer) => {
      buf += chunk.toString();
      for (let nl = buf.indexOf("\n"); nl >= 0; nl = buf.indexOf("\n")) {
        const line = buf.slice(0, nl).trim();
        buf = buf.slice(nl + 1);
        if (line === "grabbed" || line === "held" || line === "unavailable") {
          trailing = buf;
          done(line);
          return;
        }
      }
    };
    const onExit = () => done(buf.trim() || "unavailable");
    child.stdout.on("data", onData);
    child.once("exit", onExit);
  });
  if (first !== "grabbed") {
    child.stdin.end();
    return { grabbed: false, reason: first === "held" ? "held" : "unavailable" };
  }
  let released = false;
  let expired = false;
  let expiringCb: (() => void) | undefined;
  let restOut = trailing;
  const triggerExpiring = () => {
    if (released || expired) return;
    expired = true;
    expiringCb?.();
  };
  const limitMs = Number(process.env.SPLICE_KEY_HOLD_LIMIT_MS) || 2000;
  const softMs = Math.max(50, limitMs - Math.min(500, Math.floor(limitMs / 4)));
  const softTimer = setTimeout(triggerExpiring, softMs);
  const onWatch = (chunk: Buffer) => {
    restOut += chunk.toString();
    if (/(?:^|\n)expiring(?:\n|$)/.test(restOut)) triggerExpiring();
  };
  const onEarlyExit = () => triggerExpiring();
  child.stdout.on("data", onWatch);
  child.once("exit", onEarlyExit);
  if (/(?:^|\n)expiring(?:\n|$)/.test(restOut)) triggerExpiring();
  return {
    grabbed: true,
    onExpiring: cb => {
      expiringCb = cb;
      if (expired && !released) cb();
    },
    release: async () => {
      if (released) return "released";
      released = true;
      clearTimeout(softTimer);
      child.off("exit", onEarlyExit);
      if (child.exitCode !== null) {
        child.stdout.off("data", onWatch);
        return restOut.includes("timeout") ? "timeout" : "released";
      }
      const exited = new Promise<void>(resolve => child.once("exit", () => resolve()));
      try { child.stdin.write("release\n"); child.stdin.end(); } catch (err) {
        if ((err as NodeJS.ErrnoException).code !== "EPIPE" && (err as NodeJS.ErrnoException).code !== "ERR_STREAM_DESTROYED") throw err;
      }
      await Promise.race([exited, Bun.sleep(2500)]);
      child.stdout.off("data", onWatch);
      if (child.exitCode === null) {
        try { child.kill("SIGKILL"); } catch (err) {
          if ((err as NodeJS.ErrnoException).code !== "ESRCH") throw err;
        }
      }
      return restOut.includes("timeout") ? "timeout" : "released";
    },
  };
}

async function lendRemoteKeyboard(pid: number, held = false): Promise<{ state: "lent" | "active" | "locked" | "unavailable"; at: number; release: () => Promise<number> }> {
  const args = ["-m", join(import.meta.dir, "remote-keyboard.js"), "lend", String(pid), ...(held ? ["held"] : [])];
  const child = spawn("gjs", args, { stdio: ["pipe", "pipe", "ignore"] });
  const noop = async () => 0;
  let trailing = "";
  const first = await new Promise<string>(resolve => {
    let buf = "";
    const done = (value: string) => { child.stdout.off("data", onData); child.off("exit", onExit); resolve(value); };
    const onData = (chunk: Buffer) => {
      buf += chunk.toString();
      const nl = buf.indexOf("\n");
      if (nl >= 0) {
        trailing = buf.slice(nl + 1);
        done(buf.slice(0, nl).trim());
      }
    };
    const onExit = () => done(buf.trim() || "unavailable");
    child.stdout.on("data", onData);
    child.once("exit", onExit);
  });
  const [word, stamp] = first.split(/\s+/);
  if (word !== "lent") {
    child.stdin.end();
    return { state: word === "active" || word === "locked" ? word : "unavailable", at: 0, release: noop };
  }
  const lentAt = Number(stamp) || Date.now();
  return {
    state: "lent",
    at: lentAt,
    release: async () => {
      if (child.exitCode !== null) return 0;
      let rest = trailing;
      const onRest = (chunk: Buffer) => { rest += chunk.toString(); };
      child.stdout.on("data", onRest);
      const exited = new Promise<void>(resolve => child.once("exit", () => resolve()));
      try { child.stdin.write("back\n"); child.stdin.end(); } catch (err) {
        if ((err as NodeJS.ErrnoException).code !== "EPIPE" && (err as NodeJS.ErrnoException).code !== "ERR_STREAM_DESTROYED") throw err;
      }
      await Promise.race([exited, Bun.sleep(3000)]);
      child.stdout.off("data", onRest);
      if (child.exitCode === null) {
        try { child.kill("SIGTERM"); } catch (err) {
          if ((err as NodeJS.ErrnoException).code !== "ESRCH") throw err;
        }
      }
      const match = rest.match(/returned\s+(\d+)/);
      return match ? Number(match[1]) : Date.now();
    },
  };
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
  if (action === "features") return console.log(JSON.stringify({ features: FEATURES }));
  const managed = action === "wake" && options.includes("--managed");
  const idPattern = action === "wake" ? /^--id=[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/ : /^--id=[\w.-]{1,96}$/;
  const id = options.find(o => idPattern.test(o))?.slice(5);
  if (!target || !id || !["wake", "bridge", "act"].includes(action!) || options.some(o =>
      o !== "--replace-clipboard" && !(o === "--now" && action !== "wake") &&
      !(managed && o === "--managed") && !o.startsWith("--id="))) {
    throw Error("Usage: splice-cowork wake|bridge|act <session> --id=unique-id [--replace-clipboard] [--now], or splice-cowork features. Bridge and act read signed JSON on stdin.");
  }
  const config = process.env.XDG_CONFIG_HOME?.trim() || join(homedir(), ".config");
  const { profile, isolated, chat } = resolveDesktopChat(config, target);
  const state = join(profile, "splice-wake");
  mkdirSync(state, { mode: 0o700, recursive: true });
  const input = action === "wake" ? "" : await Bun.stdin.text();
  const act = action === "act" ? bridgeAct(state, target, id, input) : undefined;
  const mail = action === "wake" ? projectMail(chat.peer, id) : undefined;
  const given = act?.kind === "reply" ? act.text : action === "bridge" ? bridgeReply(state, target, id, input) : mail?.text ?? "";
  const bridge: Bridge | undefined = action === "bridge" ? { target, id, text: given, signature: JSON.parse(input).signature } : undefined;
  const text = desktopText(given);
  if (!ink(text) && (!act || act.kind === "reply")) throw Error("Supply non-empty reply text on stdin.");
  const record = join(state, digest(chat.id + ":" + id));
  // Stands while words are in the box unsent: a caller that ends this program then would leave them there.
  const typing = record + ".typing";
  const hash = digest(act ? "act\0" + JSON.stringify(act) : action === "bridge" ? "bridge\0" + given : given);
  const report = (event: { status: string; uuid?: string | undefined; reason?: string }) =>
    console.log(JSON.stringify({ session: chat.id, id, ownerVerified: action !== "wake", ...event }));
  const delivered = (event: Receipt) => {
    // The daemon must be able to recover a pending final receipt after a restart. It owns the cursor.
    if (mail && !managed && event.status === "delivered") markRead(chat.peer, id);
    report(event);
  };
  // Desktop qualifies a pasted decision ID with the thread ID, not the title it displays.
  // Derive both from this chat and the signed action. Never accept an arbitrary prefix.
  const threadId = chat.cards?.split("?thread=")[1];
  const card = act?.kind === "reply" && act.card && threadId && text.endsWith("\nCard: " + act.card) ?
    { body: text.slice(0, -act.card.length), address: threadId + "/" + act.card } : undefined;
  const seen = (start: number, words = text, uuid?: string) => () => {
    if (act && (act.kind !== "reply" || act.request)) return took(act, since(chat.audit, start)) ? { status: "delivered" } : undefined;
    return receipt(chat.audit, start, words, uuid, card && card.body + card.address);
  };
  const previous = () => {
    const old = JSON.parse(readFileSync(record, "utf8"));
    const words = old.hash === hash ? given : mail?.formats.find(f => digest(f) === old.hash);
    if (words === undefined) throw Error("This ID already names another message. Use a new ID.");
    return { old, words: desktopText(words), look: seen(old.start, desktopText(words), old.uuid) };
  };
  const follow = async () => {
    const { old, look } = previous();
    if (old.status === "delivered") return delivered({ uuid: old.uuid, status: old.status });
    await confirm(chat.audit, look, event => {
      writeFileSync(record, JSON.stringify({ hash: old.hash, start: old.start, ...event }));
      delivered(event);
    });
  };
  if (mail?.entered()) return delivered({ status: "delivered" });
  // An interrupted pre-Send claim has only hash/start. Keep its identity until the composer is ours.
  // A UUID, a completed Send action, or any evidence of submission rules out another send.
  const interrupted = () => {
    const { old, words, look } = previous();
    return mail && !old.status && !old.uuid && !old.sent &&
      Date.now() - statSync(record).mtimeMs >= confirmationMs && !look() ? words : undefined;
  };
  if (existsSync(record) && !interrupted()) return follow();
  const phone = action !== "wake";
  const desktopPid = () => {
    const candidate = currentPid(join(profile, "SingletonLock"));
    return candidate && existsSync("/proc/" + candidate) && realpathSync("/proc/" + candidate + "/exe") === realpathSync(desktop) ? candidate : 0;
  };
  let pid = phone ? 0 : desktopPid();
  if (!phone && !pid) throw Error("Cowork wake is not active. Start Claude (Splice) with renderer accessibility and retry this ID.");
  if (act?.kind === "card" && !chat.cards) throw Error("This chat is in no project, so it has no decision cards.");
  const at = act?.kind === "card" ? chat.cards! : "app://localhost/cowork/" + chat.id;

  let waitsFor = "";
  /** Says what it waits for, each time that changes. */
  const says = (reason: string) => {
    if (reason !== waitsFor) report({ status: "waiting", reason });
    waitsFor = reason;
  };
  let from = statSync(chat.audit).size;
  if (act) for (let now = stands(act, chat.audit); now !== true; now = stands(act, chat.audit)) {
    if (!now) return report({ status: "gone" });
    says("Queued behind the prompt this chat shows first");
    await Bun.sleep(1000);
    from = statSync(chat.audit).size;
  }
  const shared = { at, act, log: { path: chat.audit, from } };
  const thread = (mail || (act?.kind === "reply" && act.card)) && chat.cards?.includes("?thread=") ? chat.cards : undefined;
  let editing: string | undefined;
  const openLink = (page: string) => {
    // A unit of its own: where Desktop closed just now, this start is the Desktop, and outlives whoever asked for it.
    run(["systemd-run", "--user", "--quiet", "--collect", "-p", "ExitType=cgroup", "-p", "SuccessExitStatus=SIGKILL",
      "--setenv=XDG_CONFIG_HOME=" + (isolated ? join(config, "claude-splice") : config), ...(isolated ? ["--setenv=CLAUDE_SPLICE_DESKTOP=1"] : []), "--",
      "/bin/sh", join(import.meta.dir, "link.sh"), join(profile, "SingletonLock"), join(tmpdir(), "eli-desktop-link-" + userInfo().uid),
      desktop, ...(isolated ? ["--class=ai.torad.claude-splice"] : []), "--user-data-dir=" + profile, page.replace("app://localhost/", "claude://claude.ai/")]);
  };
  // Never probe input devices for a working phone turn. A guarded peer wake can use
  // the same short pause as a guarded link instead of waiting for a minute of seat idle.
  let canHoldKeys = phone || !process.env.WAYLAND_DISPLAY ? undefined : keyHoldAvailable();
  const windowMode = options.includes("--now") ? "now" : phone ? "own" : canHoldKeys ? "guarded" : "wake";
  let pause = windowMode;
  let idleSince = 0;
  /** Runs one step in the window, and says how it ended. */
  const ui = (step: string, over?: string, page = shared.at) => {
    const result = spawnSync("gjs", ["-m", join(import.meta.dir, "composer.js"), String(pid), chat.id, step, id, String(idleSince), pause], {
      input: JSON.stringify({ ...shared, at: page, text, over, restoreDraft: step === "back" && !!editing }), encoding: "utf8",
      stdio: ["pipe", step === "ready" || step === "look" ? "pipe" : "inherit", "pipe"],
    });
    if (result.error) throw result.error;
    if (step === "look") editing = result.stdout ? JSON.parse(result.stdout).editing : undefined;
    else for (const line of (result.stdout ?? "").split("\n").filter(Boolean)) says(JSON.parse(line).reason);
    // The accessibility library writes notes of its own there.
    const said = result.stderr.split("\n").filter(line => line.trim() && !/^\(gjs:|^\s*$/.test(line)).at(-1);
    if (said) console.error(said);
    const ended = ({ 0: "done", 10: "here", 11: "edited", 13: "gone", 14: "not shown", 15: "waits", 16: "reference", 17: "pending", 75: "interrupted" } as const)[result.status!];
    if (!ended) throw Error("Desktop could not complete the " + step + " step.");
    return ended;
  };
  const uiAsync = (step: string, words: string, over?: string, signal?: AbortSignal): Promise<ReturnType<typeof ui>> => {
    if (signal?.aborted) return Promise.resolve("interrupted");
    return new Promise((resolve, reject) => {
      const pasting = step === "paste-piece" || step === "wake-resume";
      const child = spawn("gjs", ["-m", join(import.meta.dir, "composer.js"), String(pid), chat.id, step, id, String(idleSince), pause], {
        stdio: ["pipe", pasting ? "pipe" : "inherit", "pipe"],
      });
      let progress = "";
      child.stdout?.on("data", chunk => { progress += chunk; });
      let stderr = "";
      let aborted = false;
      const onAbort = () => {
        aborted = true;
        if (child.exitCode === null) {
          try { child.kill("SIGTERM"); } catch (err) {
            if ((err as NodeJS.ErrnoException).code !== "ESRCH") throw err;
          }
        }
      };
      signal?.addEventListener("abort", onAbort, { once: true });
      child.stderr!.setEncoding("utf8");
      child.stderr!.on("data", (chunk: string) => { stderr += chunk; });
      child.once("error", err => { signal?.removeEventListener("abort", onAbort); reject(err); });
      child.once("close", code => {
        signal?.removeEventListener("abort", onAbort);
        if (aborted || code === 75) return resolve(progress.trim() === "paste" ? "pending" : "interrupted");
        const said = stderr.split("\n").filter(line => line.trim() && !/^\(gjs:|^\s*$/.test(line)).at(-1);
        if (said) console.error(said);
        const ended = ({ 0: "done", 10: "here", 11: "edited", 13: "gone", 14: "not shown", 15: "waits", 16: "reference", 17: "pending", 75: "interrupted" } as const)[code!];
        if (!ended) return reject(Error("Desktop could not complete the " + step + " step."));
        resolve(ended);
      });
      child.stdin!.end(JSON.stringify({ ...shared, text: words, over }));
    });
  };
  const back = () => {
    if (ui("back") === "here" && editing) {
      openLink(editing);
      ui("restored", undefined, editing);
    }
  };
  const interruptedBy = () => says("Desktop activity or a prompt interrupted submission");

  // Recheck under the composer lock. A working turn may finish while a signed answer is waiting.
  let missed = false;
  let nextSteer = 0;
  // Long waits mustn't reparse a large chat on every accessibility recheck.
  let checkedThrough = -1;
  let open: boolean | "behind" = true;
  let running = false;
  let prompt = false;
  const phoneRoute = (): "steer" | "visible" | "window" | "waits" | "gone" => {
    const size = statSync(chat.audit).size;
    if (checkedThrough !== size) {
      checkedThrough = size;
      const log = rowsOf(readFileSync(chat.audit, "utf8"));
      running = Boolean(runningTurn(log));
      if (act) open = stands(act, chat.audit);
      else prompt = openRequests(log).length > 0;
    }
    if (!open) return "gone";
    if (open === "behind") {
      says("Queued behind the prompt this chat shows first");
      return "waits";
    }
    if (bridge) {
      if (prompt) {
        says("Waiting for the open prompt in this chat to be answered");
        return "waits";
      }
      if (!missed && Date.now() >= nextSteer && running && bridge.text.trim() === text &&
          existsSync(join(spliceStateDir(), "mgmt-key"))) return "steer";
    }
    pid = desktopPid();
    if (!pid) {
      says("Waiting for Desktop to run; the request stays queued without opening a window");
      return "waits";
    }
    pause = running ? "background" : windowMode;
    if (!running) return "window";
    const ready = ui("ready");
    if (ready === "gone") return "gone";
    if (ready === "not shown") says("Waiting for the matching control in the open chat");
    return ready === "done" ? "visible" : "waits";
  };

  // Only a definite miss releases the request for another route. A timeout after POST, a disappearing
  // button or Enter clearing the box can all mean success. Keep the original receipt and check its audit.
  const awaitPhone = async (offset: number, message?: Bridge) => {
    const found = seen(offset);
    let delivery: Delivery | undefined;
    while (!ending) {
      if (message && delivery !== "entered" && delivery !== "unknown") {
        try {
          delivery = await steer(message, delivery === "handed");
        } catch (error) {
          if (error instanceof SteerConflict) {
            unlinkSync(record);
            throw error;
          }
          if (error instanceof SteerUnavailable || (!delivery && (error as NodeJS.ErrnoException).code === "ECONNREFUSED")) {
            says(error instanceof SteerUnavailable ? error.message : "Waiting for Splice to accept the signed reply");
            nextSteer = Date.now() + 5000;
            return false;
          }
          says("Signed reply unconfirmed: " + (error as Error).message + " Waiting for Desktop's log; not sending it again.");
          delivery = "unknown";
        }
        if (delivery === "unknown") says("Waiting for Desktop's log; Splice could not confirm the signed reply");
        if (delivery === "not_active" || delivery === "missed") {
          missed = delivery === "missed";
          nextSteer = Date.now() + 5000;
          return false;
        }
      }
      if (found()) return true;
      if (delivery !== "unknown") says(delivery === "handed" ? "Splice has the reply; waiting for the chat to take it" :
        "Waiting for Desktop's log to confirm the original action; not sending it again");
      await Bun.sleep(1000);
    }
    throw Error("Action unconfirmed. Keep the original signed request and ID.");
  };

  let borrowTimeouts = 0;
  let holdBackoffPending = false;
  const noteHoldTimeout = () => {
    if (!holdBackoffPending) {
      holdBackoffPending = true;
      borrowTimeouts++;
    }
  };

  /**
   * Runs steps that Desktop takes only while its window has the keyboard: its Cut, Paste and Undo do nothing without it.
   * On GNOME Wayland, prefers the Keyboard lender extension; when it isn't loaded, holds physical keyboards via evdev
   * EVIOCGRAB + uinput replay around Mutter RemoteDesktop focus borrowing, falling back to a 10s typing pause.
   */
  const withKeyboard = async <T>(steps: (signal?: AbortSignal) => Promise<T> | T): Promise<T> => {
    if (!process.env.WAYLAND_DISPLAY) return await steps();
    const extElsewhere = lender("Elsewhere", pid);
    if (extElsewhere !== null) {
      ui(extElsewhere ? "gap-press" : "rest");
      const lent = extElsewhere && lender("Lend", pid) === true;
      try { return await steps(); } catch (error) {
        throw lent ? error : Error("Desktop takes words only while its window has the keyboard. Install the Keyboard lender extension (tools/cowork/README.md).", { cause: error });
      } finally { if (lent) lender("Back", pid); }
    }
    for (;;) {
      if (ending) throw Error("Ended before Send.");
      const state = remoteKeyboardCheck(pid);
      if (state === "locked") {
        says("Screen is locked");
        await Bun.sleep(2000);
        continue;
      }
      if (!canHoldKeys || state !== "elsewhere") {
        ui(state === "elsewhere" ? (switched ? "gap-after" : "gap") : "rest");
      }
      if (state !== "elsewhere") {
        try { return await steps(); } catch (error) {
          throw Error("Desktop takes words only while its window has the keyboard. Install the Keyboard lender extension (tools/cowork/README.md).", { cause: error });
        }
      }
      let hold: Extract<KeyHold, { grabbed: true }> | undefined;
      let ac: AbortController | undefined;
      let holdExpired = false;
      if (canHoldKeys) {
        const grabbed = await startKeyHold();
        if (!grabbed.grabbed) {
          if (grabbed.reason === "held") { await Bun.sleep(50); continue; }
          ui("gap");
        } else {
          hold = grabbed;
          ac = new AbortController();
          hold.onExpiring(() => { holdExpired = true; ac!.abort(); });
        }
      }
      try {
        const remote = await lendRemoteKeyboard(pid, Boolean(hold));
        if (remote.state === "locked") {
          says("Screen is locked");
          await Bun.sleep(2000);
          continue;
        }
        if (remote.at > idleSince) idleSince = remote.at;
        try { return await steps(ac?.signal); } catch (error) {
          throw remote.state === "lent" || remote.state === "active"
            ? error
            : Error("Desktop takes words only while its window has the keyboard. Install the Keyboard lender extension (tools/cowork/README.md).", { cause: error });
        } finally {
          const returnedAt = await remote.release();
          if (returnedAt > idleSince) idleSince = returnedAt;
        }
      } finally {
        const outcome = await hold?.release();
        if (holdExpired || outcome === "timeout") noteHoldTimeout();
        else if (hold) borrowTimeouts = 0;
      }
    }
  };

  const withdraw = () => withKeyboard(signal => uiAsync("withdraw", text, undefined, signal));

  /** Paste piece by piece. Unexpected text belongs to the person, not this command. */
  async function type(clipboard: Lent, replacing?: string) {
    let inBox = "";
    for (const piece of pieces(text)) {
      await clipboard.put(piece);
      const before = inBox;
      inBox += piece;
      let how = await withKeyboard(signal => {
        if (replacing !== undefined && !before) return uiAsync("wake-resume", inBox, replacing, signal);
        return uiAsync("paste-piece", inBox, before, signal);
      });
      if (how === "pending") {
        // Verify after returning the keyboard, still under the composer lock. Never
        // assume that an interrupted paste failed, or paste a second copy on top.
        how = ui("verify-paste", inBox);
      }
      if (how === "reference") {
        if (!card || inBox !== text) return "pending";
        const copied = await withKeyboard(signal => uiAsync("copy-reference", text, undefined, signal));
        if (copied !== "done" || !await clipboard.matches(card.body + "@" + card.address)) {
          says("Waiting for Desktop's log; the decision reference could not be verified");
          return "pending";
        }
        return "reference";
      }
      if (how !== "done") return how;
    }
    return "done";
  }

  /** Until this chat's log moves on, he is in this chat, or five minutes pass: opening it more often would take his window from him. */
  async function untilWorthALook() {
    const size = statSync(chat.audit).size;
    for (let looks = 0; looks < 60 && !ending; looks++) {
      await Bun.sleep(5000);
      if (statSync(chat.audit).size !== size || ui("look") === "here") return;
    }
  }

  // Ended with its caller, it takes back what it typed first: the step that was running ends too, and fails.
  let ending = false;
  process.on("SIGTERM", () => { ending = true; });
  let switched = false;
  for (;;) {
    if (ending) throw Error("Ended before Send.");
    if (holdBackoffPending) {
      holdBackoffPending = false;
      const waitMs = [5000, 15000, 60000][Math.min(Math.max(borrowTimeouts - 1, 0), 2)]!;
      says(`Desktop was slow to take the message; retrying in ${Math.round(waitMs / 1000)} s`);
      for (let waited = 0; waited < waitMs && !ending; waited += 500) await Bun.sleep(500);
      if (ending) throw Error("Ended before Send.");
    }
    // Waits with the window free: an answer to what holds this one up may have to go in first.
    if (!phone) ui("before");
    const release = await lock(join(state, "composer.lock"));
    let start: number | undefined;
    let verifiedReference = false;
    let clipboard: Lent | undefined;
    let focusRestore: { mode: "lender" } | { mode: "remote"; origPid: number } | undefined;
    let focusGuard: { wait: (ms: number) => Promise<number>; stop: () => Promise<number> } | undefined;
    const stopFocusGuard = async () => {
      const guard = focusGuard;
      if (!guard) return;
      focusGuard = undefined;
      const returnedAt = await guard.stop();
      if (returnedAt > idleSince) idleSince = returnedAt;
    };
    const restoreFocus = async () => {
      await stopFocusGuard();
      const pending = focusRestore;
      if (!pending) return;
      focusRestore = undefined;
      if (pending.mode === "lender") {
        lender("Back", pid);
      } else {
        const returnedAt = restoreRemoteKeyboard(pending.origPid, pid);
        if (returnedAt > idleSince) idleSince = returnedAt;
      }
    };
    try {
      // Another run of this same request was ahead of this one.
      const resume = existsSync(record) ? interrupted() : undefined;
      if (existsSync(record) && !resume) break;
      if (mail?.entered()) return delivered({ status: "delivered" });
      shared.at = at;
      switched = false;
      const route = phone ? phoneRoute() : "window";
      if (route === "gone") return report({ status: "gone" });
      if (route === "waits") {
        release();
        await Bun.sleep(1000);
        continue;
      }
      const press = act && act.kind !== "reply";
      let place = route === "window" ? ui("look") : "here";
      // Desktop keeps the ordinary chat draft separate from this project's thread reply.
      // Never repurpose an open prompt, a working turn or a previous pre-Send claim.
      if (route === "window" && place === "here" && editing === at && thread && !resume) {
        shared.at = thread;
        place = "done";
      }
      if (place === "waits") {
        if (phone) says("Waiting for a pause or a clear window in Desktop");
        release();
        await Bun.sleep(1000);
        continue;
      }
      if (route === "window" && process.env.WAYLAND_DISPLAY) canHoldKeys ??= keyHoldAvailable();
      if (process.env.WAYLAND_DISPLAY && place !== "here") {
        const extElsewhere = lender("Elsewhere", pid);
        if (extElsewhere === true) {
          ui("gap-press");
          if (lender("Lend", pid)) focusRestore = { mode: "lender" };
        } else if (extElsewhere === null) {
          const state = remoteKeyboardCheck(pid);
          if (state === "locked") {
            says("Screen is locked");
            release();
            await Bun.sleep(2000);
            continue;
          }
          if (state === "elsewhere") {
            const prior = remoteActiveWindowPid();
            if (prior === "locked") {
              says("Screen is locked");
              release();
              await Bun.sleep(2000);
              continue;
            }
            const origPid = typeof prior === "number" && prior !== pid ? prior : 0;
            focusRestore = { mode: "remote", origPid };
            if (!canHoldKeys) ui(press ? "gap-press" : "gap");
          }
        }
      }
      idleSince = Date.now();
      if (place !== "here") {
        switched = true;
        let linkHold: Extract<KeyHold, { grabbed: true }> | undefined;
        if (focusRestore?.mode === "remote" && canHoldKeys) {
          const grabbed = await startKeyHold();
          if (grabbed.grabbed) linkHold = grabbed;
          else if (grabbed.reason === "held") { await Bun.sleep(50); continue; }
          else ui(press ? "gap-press" : "gap");
        }
        try {
          if (focusRestore?.mode === "remote") {
            focusGuard = startRemoteFocusGuard(focusRestore.origPid, pid);
            linkHold?.onExpiring(() => { void focusGuard?.stop(); });
          }
          openLink(shared.at);
          if (focusRestore?.mode === "lender") {
            await Bun.sleep(150);
            await restoreFocus();
          } else if (linkHold && focusRestore?.mode === "remote") {
            // Wait for guard-restore to return focus to the editor before replaying held keys.
            const guardAt = focusGuard ? await focusGuard.wait(1100) : 0;
            focusGuard = undefined;
            if (guardAt > idleSince) idleSince = guardAt;
            if (guardAt === 0) {
              const returnedAt = restoreRemoteKeyboard(focusRestore.origPid, pid);
              if (returnedAt > idleSince) idleSince = returnedAt;
            }
          }
        } finally {
          await linkHold?.release();
        }
      }
      if (route === "window" && !press) {
        const ready = ui("ready", resume);
        if (ready === "gone") return report({ status: "gone" });
        if (ready === "interrupted") { interruptedBy(); continue; }
        if (ready === "waits") {
          if (switched) back();
          switched = false;
          await restoreFocus();
          release();
          if (phone) await Bun.sleep(1000);
          else await untilWorthALook();
          continue;
        }
        await stopFocusGuard();
        const inPlace = ready === "here" && resume === text;
        if (!inPlace) clipboard = process.env.WAYLAND_DISPLAY ? borrowClipboard() : borrowXClipboard(options.includes("--replace-clipboard"));
        // Enter can take the paste before our Send. Claim the ID and audit offset before
        // the first paste, just as we do before a background insertion or button press.
        if (phone) {
          start = statSync(chat.audit).size;
          writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: "wx" });
        }
        writeFileSync(typing, "", { mode: 0o600 });
        const typed = inPlace ? "done" : await type(clipboard!, ready === "here" ? resume : undefined).catch(async error => {
          // After an uncertain phone paste, keep the original claim. Never clear a concurrent edit.
          if (!phone) await withdraw();
          if (existsSync(typing)) unlinkSync(typing);
          throw error;
        });
        if (typed === "pending") {
          unlinkSync(typing);
          if (mail && !resume) writeFileSync(record, JSON.stringify({ hash, start: from, sent: true }), { mode: 0o600, flag: "wx" });
          break;
        }
        verifiedReference = typed === "reference";
        if (!verifiedReference && typed !== "done") {
          interruptedBy();
          if (phone) unlinkSync(record);
          else await withdraw();
          if (existsSync(typing)) unlinkSync(typing);
          continue;
        }
      }
      const entered = mail?.entered();
      if (entered || (resume && !interrupted())) {
        await withdraw();
        if (existsSync(typing)) unlinkSync(typing);
        if (entered) return delivered({ status: "delivered" });
        break;
      }
      if (start === undefined) {
        start = statSync(chat.audit).size;
        writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: resume ? "w" : "wx" });
      }
      if (route === "steer") {
        release();
        if (await awaitPhone(start, bridge)) break;
        unlinkSync(record);
        continue;
      }
      if (route === "window" && !press) unlinkSync(typing);
      const ended = ui(press ? "press" : verifiedReference ? "submit-reference" : "submit");
      if (ended === "pending") {
        // Return the window and clipboard before awaiting evidence of a possible Enter.
        if (route === "window") break;
        release();
        await awaitPhone(start);
        break;
      }
      if (phone && ended !== "done") {
        // Never send twice or cut a draft after a possible submission.
        if (!press && route === "window") break;
        // No action was taken. If the target moved, keep waiting without changing the new page.
        unlinkSync(record);
        if (ended === "gone") return report({ status: "gone" });
        says("Waiting for the matching control in the open chat");
        release();
        await Bun.sleep(1000);
        continue;
      }
      if (ended === "interrupted" || ended === "edited" || ended === "gone" || ended === "not shown") {
        if (!press) {
          if (seen(start)()) break;
          await withdraw();
        }
        unlinkSync(record);
        if (ended === "gone") return report({ status: "gone" });
        if (ended === "not shown") throw Error("Desktop doesn't show it in this chat.");
        interruptedBy();
        continue;
      }
      if (mail) writeFileSync(record, JSON.stringify({ hash, start, sent: true }));
      break;
    } finally {
      await clipboard?.back();
      if (switched && (start !== undefined || editing)) try { back(); } catch (error) { console.error((error as Error).message); }
      await restoreFocus();
      release();
    }
  }
  await follow();
}

function currentPid(path: string) {
  try { return Number(readlinkSync(path).split("-").at(-1)); } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    return undefined;
  }
}

if (import.meta.main) main().catch(error => { console.error(error.message); process.exitCode = 1; });
