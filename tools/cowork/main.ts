#!/usr/bin/env bun
// Reach a Desktop-owned session through Desktop, never by writing to a transcript. Only with Desktop closed, and only
// for a sleeping Project thread, its own session is started again in a seat of its own (seat.ts).
import { spawn, spawnSync } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, readlinkSync, readSync, realpathSync, renameSync, statSync, unlinkSync, watch, writeFileSync } from "node:fs";
import { join } from "node:path";
import { homedir, tmpdir, userInfo } from "node:os";
import { createInterface } from "node:readline";
import { type Act, ink, openRequests, over, rowsOf, runningTurn, took } from "./log.js";
import { entered, lastSaid, messageLine, messageUuid, seatPrograms, seatRuns, sleepingThread, startThread, threadPlace } from "./seat.ts";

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
type Chat = { id: string; audit: string; file: string; peer?: string; cards?: string };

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
    matches.push({ id, peer, file, audit: join(dir, "audit.jsonl"), ...(row.spaceId ? { cards } : {}) });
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

/**
 * Lends the clipboard to a paste. `back` puts back what was there. `put` offers nothing and says why where a format of
 * his copy can't be kept (`unread`), or he copied something since the last piece (`taken`).
 */
type Lent = { put(text: string): Promise<"ok" | "unread" | "taken">; matches(expected: string): Promise<boolean>; back(): Promise<void> };

/**
 * GNOME's clipboard is served by whoever copied last, so the helper that gives his back stays behind to serve it. In a
 * session of its own: it outlives this program, and gives back when this one dies.
 */
function borrowClipboard(replace: boolean): Lent {
  const child = spawn("gjs", ["-m", join(import.meta.dir, "clipboard.js"), ...(replace ? ["replace"] : [])], { detached: true, stdio: ["pipe", "pipe", "ignore"] });
  const answers = createInterface(child.stdout)[Symbol.asyncIterator]();
  const ask = async <T extends string>(request: object, ...known: T[]): Promise<T> => {
    child.stdin.write(JSON.stringify(request) + "\n");
    const said = (await answers.next()).value;
    const answer = known.find(word => word === said);
    if (!answer) throw Error("Could not use the clipboard.");
    return answer;
  };
  return {
    put: text => ask({ text }, "ok", "unread", "taken"),
    matches: async expected => await ask({ expected }, "ok", "different") === "ok",
    async back() {
      await ask({ back: true }, "ok");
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
    async put(text) {
      copy(text);
      return "ok";
    },
    async matches(expected) {
      const copied = run(read);
      if (copied.trimEnd() !== expected) return false;
      last = copied;
      return true;
    },
    async back() { if (run(read) === last) copy(previous); },
  };
}

function spliceStateDir() {
  const current = join(homedir(), ".splice/state");
  const legacy = join(homedir(), ".claude-codex/state");
  return process.env.SPLICE_STATE_DIR?.trim() || process.env.CLAUDEX_STATE_DIR?.trim() ||
    (existsSync(join(current, "mgmt-key")) ? current : legacy);
}

/** The rows Desktop logged from an offset on. */
function since(audit: string, start: number) {
  const buf = Buffer.alloc(Math.max(0, statSync(audit).size - start));
  const file = openSync(audit, "r");
  try { return rowsOf(buf.toString("utf8", 0, readSync(file, buf, 0, buf.length, start))); } finally { closeSync(file); }
}

/** What Desktop puts ahead of his words by itself: the artifact he is looking at or starts from, and reminders. */
const ahead = /^(?:<(artifact-view-context|artifact-start-context|system-reminder)(?: [^>]*)?>[^]*?<\/\1>\s*)+/;

/** Whether these are his words, and all of them. */
function hisWords(content: unknown, text: string) {
  const logged = Array.isArray(content) ? content.map(part => part.text ?? "").join("\n") : content;
  if (typeof logged !== "string") return false;
  // An address written without its scheme is kept as a link to itself.
  const said = logged.replace(/\[([^\]\s]+)\]\((?:https?:\/\/|mailto:)\1\/?\)/g, "$1");
  return ink(said) === ink(text) || ink(said.replace(ahead, "")) === ink(text);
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

const FEATURES = ["act", "links", "long", "clipboard", "mid-turn", "bridge-now", "link", "act-now", "phone-at-rest", "window-only", "signed-steer", "project-seat"];

/** Only an ordinary bridge signature authorizes steer. Never turn a card or prompt answer into a new prompt. */
type Bridge = { target: string; id: string; text: string; signature: string };
type Delivery = "not_active" | "handed" | "entered" | "missed" | "unknown";

// Forward the signer's decision, including its original turn. An unsigned CLI flag cannot
// confer interrupt authority. Partial or changed envelopes must never degrade to a paste.
function signedIntent(state: string, message: Bridge, input: string) {
  const raw = JSON.parse(input);
  if (!["gatewaySignature", "gatewayTurn", "priority", "session"].some(field => field in raw)) return;
  const { gatewaySignature, gatewayTurn, priority, session } = raw;
  const pinned = "gatewayTurn" in raw;
  const fields = [pinned ? "splice-cowork/v3" : "splice-cowork/v2", message.target, session, message.id, message.text, priority];
  if (pinned) fields.push(gatewayTurn);
  const key = createPublicKey(readFileSync(join(state, "torad-code.pub")));
  if (typeof session !== "string" || !session.trim() || !["next", "now", "withdraw"].includes(priority) ||
      (pinned && (typeof gatewayTurn !== "string" || !gatewayTurn.trim())) || typeof gatewaySignature !== "string" ||
      !verify(null, Buffer.from(JSON.stringify(fields)), key, Buffer.from(gatewaySignature, "base64"))) {
    throw Error("Invalid gateway signature. Supply the original signed priority, session and turn.");
  }
  return { ...message, session, priority, gatewaySignature, gatewayTurn };
}

class SteerConflict extends Error {}
class SteerUnavailable extends Error {}

async function steer(message: Bridge, statusOnly: boolean) {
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
  if (!statusOnly && response.status === 409) {
    const reply = await response.json() as { status?: string; id?: string; target?: string; gateway?: boolean; error?: string };
    if (reply.status === "ambiguous" && reply.id === message.id && reply.target === message.target && reply.gateway === true) {
      throw new SteerUnavailable("This signature cannot choose the active gateway turn. Retrying with the same ID");
    }
    if (!reply.status && typeof reply.error === "string") {
      throw new SteerConflict("This ID already names another message. Check its receipt before starting a separate send.");
    }
  }
  if (!statusOnly && [401, 403, 404, 503].includes(response.status)) {
    throw new SteerUnavailable("Waiting for the signed reply service (HTTP " + response.status + ")");
  }
  if (!response.ok) throw Error("Splice returned HTTP " + response.status + " for the signed reply.");
  const { id, target, delivery, gateway, effect } = await response.json() as {
    id: string; target: string; delivery: Delivery; gateway?: boolean; effect?: string;
  };
  if (id !== message.id || target !== message.target ||
      !["not_active", "handed", "entered", "missed", "unknown"].includes(delivery)) {
    throw Error("Splice did not identify this signed reply.");
  }
  return { delivery, gateway, effect };
}

/** Asks the GNOME extension. Null where the extension isn't on the bus. */
function lender(method: "Elsewhere" | "Lend" | "Back", pid: number): boolean | null {
  const said = spawnSync("busctl", ["--user", "call", "ai.torad.KeyboardLender", "/ai/torad/KeyboardLender", "ai.torad.KeyboardLender", method, "u", String(pid)], { encoding: "utf8" });
  if (said.error) throw said.error;
  if (said.status !== 0) return null;
  return said.stdout.trim() === "b true";
}

// These probes answer with one line. Drain the pipe even if GJS emits diagnostics before exiting.
async function keyboardReply(...args: string[]): Promise<string | undefined> {
  const child = spawn("gjs", ["-m", join(import.meta.dir, "remote-keyboard.js"), ...args], {
    stdio: ["ignore", "pipe", "ignore"],
  });
  let reply: string | undefined;
  createInterface(child.stdout).on("line", line => { if (line.trim()) reply = line.trim(); });
  return new Promise(resolve => {
    child.once("error", () => resolve(undefined));
    child.once("close", code => resolve(code === 0 ? reply : undefined));
  });
}

async function remoteKeyboardCheck(pid: number): Promise<"active" | "elsewhere" | "locked" | "unavailable"> {
  const line = await keyboardReply("check", String(pid));
  return line === "active" || line === "elsewhere" || line === "locked" ? line : "unavailable";
}

async function remoteActiveWindowPid(): Promise<number | "locked" | undefined> {
  const line = await keyboardReply("active");
  if (line === "locked") return "locked";
  const pid = Number(line);
  return Number.isSafeInteger(pid) && pid >= 0 ? pid : undefined;
}

async function restoreRemoteKeyboard(origPid: number, claudePid: number): Promise<number> {
  const line = await keyboardReply("restore", String(origPid), String(claudePid));
  const match = line?.match(/^returned\s+(\d+)$/);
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
    const done = (value: string) => {
      child.stdout.off("data", onData);
      child.off("exit", onExit).off("error", onError);
      resolve(value);
    };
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
    // It never started, so it never exits.
    const onError = () => done("unavailable");
    child.stdout.on("data", onData);
    child.once("exit", onExit).once("error", onError);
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
  child.stdout.on("data", onWatch);
  child.once("exit", triggerExpiring);
  if (/(?:^|\n)expiring(?:\n|$)/.test(restOut)) triggerExpiring();
  const outcome = (): "released" | "timeout" => {
    if (/(?:^|\n)incomplete(?:\n|$)/.test(restOut)) console.error("Some keys pressed while Desktop had the keyboard could not be typed back.");
    return restOut.includes("timeout") ? "timeout" : "released";
  };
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
      child.off("exit", triggerExpiring);
      if (child.exitCode !== null) {
        child.stdout.off("data", onWatch);
        return outcome();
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
      return outcome();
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
    const done = (value: string) => {
      child.stdout.off("data", onData);
      child.off("exit", onExit).off("error", onError);
      resolve(value);
    };
    const onData = (chunk: Buffer) => {
      buf += chunk.toString();
      const nl = buf.indexOf("\n");
      if (nl >= 0) {
        trailing = buf.slice(nl + 1);
        done(buf.slice(0, nl).trim());
      }
    };
    const onExit = () => done(buf.trim() || "unavailable");
    const onError = () => done("unavailable");
    child.stdout.on("data", onData);
    child.once("exit", onExit).once("error", onError);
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

/** How a step of composer.js ended, by its exit status. */
const ENDINGS = new Map(Object.entries({ 0: "done", 10: "here", 11: "edited", 13: "gone", 14: "not shown", 15: "waits", 16: "reference", 17: "pending", 75: "interrupted" } as const));

async function main() {
  const [action, target, ...options] = Bun.argv.slice(2);
  if (action === "features") return console.log(JSON.stringify({ features: FEATURES }));
  const id = options.find(o => /^--id=[\w.-]{1,96}$/.test(o))?.slice(5);
  if (!target || !id || (action !== "bridge" && action !== "act") ||
      options.some(o => o !== "--replace-clipboard" && o !== "--now" && !(action === "bridge" && (o === "--window-only" || o === "--seat")) && !o.startsWith("--id="))) {
    throw Error("Usage: splice-cowork bridge|act <session> --id=unique-id [--replace-clipboard] [--now] [--window-only] [--seat], or splice-cowork features. Bridge and act read signed JSON on stdin.");
  }
  const config = process.env.XDG_CONFIG_HOME?.trim() || join(homedir(), ".config");
  const { profile, isolated, chat } = resolveDesktopChat(config, target);
  const state = join(profile, "splice-wake");
  mkdirSync(state, { mode: 0o700, recursive: true });
  const input = await Bun.stdin.text();
  const act = action === "act" ? bridgeAct(state, target, id, input) : undefined;
  // When the caller already owns the signed handoff, this process owns only the window.
  // A captured ordinary signature cannot opt a message out of mailbox reconciliation.
  const windowOnly = options.includes("--window-only");
  const given = windowOnly ? signed(state, "splice-cowork/window/v1", target, id, input, "text") :
    act?.kind === "reply" ? act.text : action === "bridge" ? bridgeReply(state, target, id, input) : "";
  const bridge: Bridge | undefined = action === "bridge" ? { target, id, text: given, signature: JSON.parse(input).signature } : undefined;
  const intent = bridge && !windowOnly ? signedIntent(state, bridge, input) : undefined;
  const text = desktopText(given);
  if (!ink(text) && (!act || act.kind === "reply")) throw Error("Supply non-empty reply text on stdin.");
  const record = join(state, digest(chat.id + ":" + id));
  // Stands while words are in the box unsent: a caller that ends this program then would leave them there.
  const typing = record + ".typing";
  const hash = digest(act ? "act\0" + JSON.stringify(act) : "bridge\0" + given);
  const report = (event: { status: string; uuid?: string | undefined; reason?: string; turn?: string; in?: "transcript" }) =>
    console.log(JSON.stringify({ session: chat.id, id, ownerVerified: true, ...event }));
  // Desktop qualifies a pasted decision ID with the thread ID, not the title it displays.
  // Derive both from this chat and the signed action. Never accept an arbitrary prefix.
  const threadId = chat.cards?.split("?thread=")[1];
  const card = act?.kind === "reply" && act.card && threadId && text.endsWith("\nCard: " + act.card) ?
    { body: text.slice(0, -act.card.length), address: threadId + "/" + act.card } : undefined;
  const seen = (start: number, words = text, uuid?: string) => () => {
    if (act && (act.kind !== "reply" || act.request)) return took(act, since(chat.audit, start)) ? { status: "delivered" } : undefined;
    return receipt(chat.audit, start, words, uuid, card && card.body + card.address);
  };
  // The existing receipt is also the crash boundary. Only an explicit rejection is retryable.
  // An old record or a crash during a possible submission still requires audit reconciliation.
  const saveAttempt = (start: number, status?: "retry-signed" | "conflict" | "handed" | "gateway" | "released" | "seat", attempt?: string) => {
    const tmp = record + "." + process.pid;
    writeFileSync(tmp, JSON.stringify({ hash, start, status, attempt }), { mode: 0o600 });
    renameSync(tmp, record);
  };
  const prior = () => {
    const old = JSON.parse(readFileSync(record, "utf8"));
    if (old.hash !== hash || old.status === "conflict") {
      throw new SteerConflict("This ID already names another message. Check its receipt before starting a separate send.");
    }
    return old;
  };
  let waitsFor = "";
  /** Says what it waits for, each time that changes. */
  const says = (reason: string) => {
    if (reason !== waitsFor) report({ status: "waiting", reason });
    waitsFor = reason;
  };
  // --seat, with Desktop closed: the thread's own session takes the message in a seat that is its alone, for one turn.
  // The claim is written before anything starts, so a crash on either side of the start is settled from the thread's
  // transcript. The caller asks for it, since the receipt is the transcript's and not Desktop's log.
  const seats = options.includes("--seat") && Boolean(chat.cards);
  const own = messageUuid(chat.id, id);
  const letter = record + ".in";
  const startSeat = () => {
    const programs = seatPrograms();
    if (typeof programs === "string") return void says("Waiting for Desktop to run; " + programs + ", so this thread can't start without it");
    if (seatRuns(programs.seatd, threadPlace(chat.file).seat)) return void says("Waiting behind the message this thread is working on");
    const thread = sleepingThread(chat.file);
    if (typeof thread === "string") return void says("Waiting for Desktop to run; " + thread + ", so it can't start without it");
    const start = statSync(thread.transcript).size;
    writeFileSync(letter, messageLine(own, given), { mode: 0o600 });
    saveAttempt(start, "seat");
    startThread(programs, thread, letter, record + ".log");
    return start;
  };
  const seated = async (start: number) => {
    const place = threadPlace(chat.file);
    const programs = seatPrograms();
    try {
      while (!entered(place.transcript, start, own)) {
        if (typeof programs === "string") throw Error("Can't tell whether the thread took this message: " + programs + ".");
        if (!seatRuns(programs.seatd, place.seat)) {
          // Its turn can end between the two looks.
          if (entered(place.transcript, start, own)) break;
          // Nothing of it is in the conversation, so the same request may start the thread again.
          unlinkSync(record);
          throw Error("The thread's program ended before it took this message. It said: " + (lastSaid(record + ".log") || "nothing"));
        }
        says("Claude Desktop is closed, so this thread runs in a seat of its own; the message is on its way in");
        await Bun.sleep(250);
      }
    } finally {
      if (existsSync(letter)) unlinkSync(letter);
    }
    writeFileSync(record, JSON.stringify({ hash, start, status: "delivered", uuid: own, in: "transcript" }));
    report({ uuid: own, status: "delivered", in: "transcript" });
  };
  const follow = async (audited = false) => {
    const old = prior();
    if (old.status === "released") return report({ status: "missed" });
    if (old.status === "seat") return seated(old.start);
    if (old.in === "transcript") return report({ uuid: old.uuid, status: old.status, in: old.in });
    if (old.status === "gateway" || (old.status === "handed" && !audited)) {
      const result = await steer(bridge!, true);
      return report({ status: result.delivery, ...result });
    }
    if (old.status === "retry-signed") throw Error("Retry the original signed message with the same ID.");
    const look = seen(old.start, text, old.uuid);
    if (old.status === "delivered") return report({ uuid: old.uuid, status: old.status });
    await confirm(chat.audit, look, event => {
      writeFileSync(record, JSON.stringify({ hash: old.hash, start: old.start, ...event }));
      report(event);
    });
  };
  // The gateway owns scheduling and deduplication. A repeated signed press must reach
  // that owner even while Desktop is between tool callbacks or has no visible command.
  if (intent) {
    // Serialize only competing presses for this ID. Never hold the composer over HTTP.
    const finish = await lock(record + ".press");
    try {
      const release = await lock(join(state, "composer.lock"));
      try {
        const existing = existsSync(record) && prior();
        if (existing && !["gateway", "released", "retry-signed"].includes(existing.status)) return follow();
        saveAttempt(existing ? existing.start : statSync(chat.audit).size, "gateway");
      } finally { release(); }
      try {
        const result = await steer(intent, false);
        if (intent.priority !== "withdraw" && (result.delivery === "not_active" || result.delivery === "missed")) {
          saveAttempt(0, "released");
        }
        return report({ status: result.delivery, ...result });
      } catch (error) {
        if (error instanceof SteerConflict) saveAttempt(0, "conflict");
        throw error;
      }
    } finally { finish(); }
  }
  const reusable = (status: string) => windowOnly ? status === "released" : status === "handed" || status === "retry-signed";
  if (existsSync(record) && !reusable(prior().status)) return follow();
  const desktopPid = () => {
    const candidate = currentPid(join(profile, "SingletonLock"));
    return candidate && existsSync("/proc/" + candidate) && realpathSync("/proc/" + candidate + "/exe") === realpathSync(desktop) ? candidate : 0;
  };
  let pid = 0;
  if (act?.kind === "card" && !chat.cards) throw Error("This chat is in no project, so it has no decision cards.");
  const at = act?.kind === "card" ? chat.cards! : "app://localhost/cowork/" + chat.id;

  let from = statSync(chat.audit).size;
  if (act) for (let now = stands(act, chat.audit); now !== true; now = stands(act, chat.audit)) {
    if (!now) return report({ status: "gone" });
    says("Queued behind the prompt this chat shows first");
    await Bun.sleep(1000);
    from = statSync(chat.audit).size;
  }
  const shared = { at, act, log: { path: chat.audit, from } };
  const thread = act?.kind === "reply" && act.card && chat.cards?.includes("?thread=") ? chat.cards : undefined;
  let editing: string | undefined;
  /** Hands Desktop a link, and says whether it went: link.sh gives up on a Desktop that leaves another one waiting. */
  const openLink = (page: string) => {
    // A unit of its own: where Desktop closed just now, this start is the Desktop, and outlives whoever asked for it.
    // It counts as started once link.sh says that the link goes. One that ends before that fails, without a word.
    const sent = spawnSync("systemd-run", ["--user", "--quiet", "--collect", "-p", "Type=notify", "-p", "NotifyAccess=all",
      "-p", "ExitType=cgroup", "-p", "SuccessExitStatus=SIGKILL",
      "--setenv=XDG_CONFIG_HOME=" + (isolated ? join(config, "claude-splice") : config), ...(isolated ? ["--setenv=CLAUDE_SPLICE_DESKTOP=1"] : []), "--",
      "/bin/sh", join(import.meta.dir, "link.sh"), join(profile, "SingletonLock"), join(tmpdir(), "eli-desktop-link-" + userInfo().uid),
      desktop, ...(isolated ? ["--class=ai.torad.claude-splice"] : []), "--user-data-dir=" + profile, page.replace("app://localhost/", "claude://claude.ai/")], { encoding: "utf8" });
    if (sent.error) throw sent.error;
    if (sent.status !== 0 && sent.stderr.trim()) throw Error(sent.stderr.trim());
    return sent.status === 0;
  };
  // A working turn stays in the background unless the owner explicitly requested a Stop now.
  let canHoldKeys: boolean | undefined;
  const windowMode = options.includes("--now") ? "now" : "own";
  let pause: string = windowMode;
  let idleSince = 0;
  // AT-SPI can emit megabytes of warnings on a single step. Read both pipes to EOF without
  // collecting them in spawnSync's fixed buffer or replaying an action that already ran.
  type Ending = NonNullable<ReturnType<typeof ENDINGS.get>>;
  const ui = (step: string, over?: string, page = shared.at, words = text, signal?: AbortSignal): Promise<Ending> => {
    if (signal?.aborted) return Promise.resolve("interrupted");
    return new Promise((resolve, reject) => {
      const capture = step === "paste-piece" || step === "ready" || step === "look";
      const child = spawn("gjs", ["-m", join(import.meta.dir, "composer.js"), String(pid), chat.id, step, id, String(idleSince), pause], {
        stdio: ["pipe", capture ? "pipe" : "inherit", "pipe"],
      });
      let failure: unknown;
      child.stdin!.on("error", error => { failure ??= error; });
      let pasted = false;
      if (step === "look") editing = undefined;
      if (child.stdout) createInterface(child.stdout).on("line", line => {
        if (!line.trim()) return;
        if (step === "paste-piece") { pasted ||= line.trim() === "paste"; return; }
        try {
          const message = JSON.parse(line);
          if (step === "look") editing = message.editing;
          else says(message.reason);
        } catch (error) { failure ??= error; }
      });
      let diagnostic: string | undefined;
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
      createInterface(child.stderr!).on("line", line => {
        if (line.trim() && !line.startsWith("(gjs:")) diagnostic = line;
      });
      child.once("error", error => { failure ??= error; });
      child.once("close", code => {
        signal?.removeEventListener("abort", onAbort);
        if (aborted || code === 75) return resolve(pasted ? "pending" : "interrupted");
        if (failure) return reject(failure);
        if (diagnostic) console.error(diagnostic);
        const ended = ENDINGS.get(String(code));
        if (!ended) return reject(Error("Desktop could not complete the " + step + " step."));
        resolve(ended);
      });
      child.stdin!.end(JSON.stringify({ ...shared, at: page, text: words, over, restoreDraft: step === "back" && !!editing }));
    });
  };
  const back = async () => {
    if (await ui("back") === "here" && editing) {
      if (openLink(editing)) await ui("restored", undefined, editing);
      else console.error("Desktop isn't answering, so it still shows this chat, not the one that was open before.");
    }
  };
  const interruptedBy = () => says("Desktop activity or a prompt interrupted submission");

  // Recheck under the composer lock. A working turn may finish while a signed answer is waiting.
  let missed = false;
  let nextSteer = 0;
  // Long waits mustn't reparse a large chat on every accessibility recheck.
  let checkedThrough = -1;
  let open: boolean | "behind" = true;
  let running: string | undefined;
  let prompt = false;
  const refresh = () => {
    const size = statSync(chat.audit).size;
    if (checkedThrough !== size) {
      checkedThrough = size;
      const log = rowsOf(readFileSync(chat.audit, "utf8"));
      running = runningTurn(log);
      if (act) open = stands(act, chat.audit);
      else prompt = openRequests(log).length > 0;
    }
  };
  // An urgent delivery handed back by the signer may cross the start of a new turn.
  // Only the signer can issue the Stop for this exact turn. Release the lock and
  // return it the blocker, with no claim or paste. Never wait for the editor to blur.
  const blockedTurn = () => windowOnly && windowMode === "now" && !prompt && running;
  const phoneRoute = async (retry: boolean): Promise<"steer" | "visible" | "window" | "waits" | "gone" | "busy" | "seat"> => {
    refresh();
    if (!open) return "gone";
    if (open === "behind") {
      says("Queued behind the prompt this chat shows first");
      return "waits";
    }
    if (bridge) {
      // What Desktop's log left open ended with Desktop. Only a handoff that may have been taken is settled first.
      if (seats && !retry && !desktopPid()) return "seat";
      if (prompt) {
        says("Waiting for the open prompt in this chat to be answered");
        return "waits";
      }
      if (retry) return "steer";
      if (blockedTurn()) return "busy";
      if (!windowOnly && !missed && Date.now() >= nextSteer && running &&
          existsSync(join(spliceStateDir(), "mgmt-key"))) return "steer";
    }
    pid = desktopPid();
    if (!pid) {
      says("Waiting for Desktop to run; the request stays queued without opening a window");
      return "waits";
    }
    // A hidden Stop cannot wait for that turn to end. Its signature names one turn and the
    // composer checks it again before pressing. Ordinary steering never borrows the window.
    const interrupt = act?.kind === "stop" && windowMode === "now";
    pause = running && !interrupt ? "background" : windowMode;
    if (!running || interrupt) return "window";
    const ready = await ui("ready");
    if (ready === "gone") return "gone";
    if (ready === "not shown") says("Waiting for the matching control in the open chat");
    return ready === "done" ? "visible" : "waits";
  };

  // Only a definite miss releases the request for another route. A timeout after POST, a disappearing
  // button or Enter clearing the box can all mean success. Keep the original receipt and check its audit.
  const awaitPhone = async (offset: number, message?: Bridge, resume = false, attempt?: string) => {
    const found = seen(offset);
    let delivery: Delivery | undefined = resume ? "handed" : undefined;
    while (!ending) {
      if (message && delivery !== "entered" && delivery !== "unknown") {
        try {
          const result = await steer(message, delivery === "handed");
          if (!delivery && result.delivery === "handed") saveAttempt(offset, "handed", attempt);
          delivery = result.delivery;
        } catch (error) {
          if (delivery === "handed") {
            says("Checking the original receipt again after a connection problem");
            await Bun.sleep(1000);
            continue;
          }
          if (error instanceof SteerConflict) {
            saveAttempt(offset, "conflict");
            throw error;
          }
          if (error instanceof SteerUnavailable || (!delivery && (error as NodeJS.ErrnoException).code === "ECONNREFUSED")) {
            saveAttempt(offset, "retry-signed");
            says(error instanceof SteerUnavailable ? error.message : "Waiting for Splice to accept the signed reply");
            await Bun.sleep(1000);
            return "retry";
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
      if (delivery !== "handed" && found()) return true;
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
      await ui(extElsewhere ? "gap-press" : "rest");
      const lent = extElsewhere && lender("Lend", pid) === true;
      try { return await steps(); } catch (error) {
        throw lent ? error : Error("Desktop takes words only while its window has the keyboard. Install the Keyboard lender extension (tools/cowork/README.md).", { cause: error });
      } finally { if (lent) lender("Back", pid); }
    }
    for (;;) {
      if (ending) throw Error("Ended before Send.");
      const state = await remoteKeyboardCheck(pid);
      if (state === "locked") {
        says("Screen is locked");
        await Bun.sleep(2000);
        continue;
      }
      if (!canHoldKeys || state !== "elsewhere") {
        await ui(state === "elsewhere" ? (switched ? "gap-after" : "gap") : "rest");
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
          await ui("gap");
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

  /** Paste piece by piece. Unexpected text belongs to the person, not this command. */
  async function type(clipboard: Lent) {
    let inBox = "";
    for (const piece of pieces(text)) {
      const put = await clipboard.put(piece);
      if (put !== "ok") return put;
      const before = inBox;
      inBox += piece;
      let how = await withKeyboard(signal => ui("paste-piece", before, shared.at, inBox, signal));
      if (how === "pending") {
        // Verify after returning the keyboard, still under the composer lock. Never
        // assume that an interrupted paste failed, or paste a second copy on top.
        how = await ui("verify-paste", inBox);
      }
      if (how === "reference") {
        if (!card || inBox !== text) return "pending";
        const copied = await withKeyboard(signal => ui("copy-reference", undefined, shared.at, text, signal));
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
        const returnedAt = await restoreRemoteKeyboard(pending.origPid, pid);
        if (returnedAt > idleSince) idleSince = returnedAt;
      }
    };
    try {
      // Claim retries under the same composer lock as first attempts, never across a network wait.
      const attempt = existsSync(record) && prior();
      if (attempt && (!bridge || !reusable(attempt.status))) break;
      if (attempt && windowOnly) unlinkSync(record);
      const resume = attempt && attempt.status === "handed";
      shared.at = at;
      switched = false;
      const route = resume ? "steer" : await phoneRoute(!!attempt && !windowOnly);
      if (route === "steer") {
        // A rejected POST cannot own matching words typed independently before this attempt.
        const offset = resume ? attempt.start : statSync(chat.audit).size;
        const token = resume ? attempt.attempt : crypto.randomUUID();
        if (!resume) saveAttempt(offset, undefined, token);
        release();
        const outcome = await awaitPhone(offset, bridge, resume, token);
        if (outcome === true) return follow(true);
        if (outcome !== "retry") {
          const unlock = await lock(join(state, "composer.lock"));
          try {
            const saved = existsSync(record) && prior();
            // A second reader may already have moved this ID to the composer. Its audit
            // position can still be identical until Desktop actually records the submit.
            if (saved && token && saved.attempt === token) unlinkSync(record);
            else if (saved) says("Waiting for Desktop's log to confirm the original action; not sending it again");
          } finally { unlock(); }
        }
        continue;
      }
      if (route === "busy") return report({ status: "busy", turn: running });
      if (route === "gone") return report({ status: "gone" });
      if (route === "seat") {
        const start = startSeat();
        if (start !== undefined) {
          release();
          return await seated(start);
        }
        release();
        await Bun.sleep(1000);
        continue;
      }
      if (route === "waits") {
        release();
        await Bun.sleep(1000);
        continue;
      }
      const press = act && act.kind !== "reply";
      let place = route === "window" ? await ui("look") : "here";
      // Desktop keeps the ordinary chat draft separate from this project's thread reply.
      // Never repurpose an open prompt, a working turn or a previous pre-Send claim.
      if (route === "window" && place === "here" && editing === at && thread) {
        shared.at = thread;
        place = "done";
      }
      if (place === "waits") {
        says("Waiting for a pause or a clear window in Desktop");
        release();
        await Bun.sleep(1000);
        continue;
      }
      if (route === "window" && process.env.WAYLAND_DISPLAY) canHoldKeys ??= keyHoldAvailable();
      if (process.env.WAYLAND_DISPLAY && place !== "here") {
        const extElsewhere = lender("Elsewhere", pid);
        if (extElsewhere === true) {
          await ui("gap-press");
          if (lender("Lend", pid)) focusRestore = { mode: "lender" };
        } else if (extElsewhere === null) {
          const state = await remoteKeyboardCheck(pid);
          if (state === "locked") {
            says("Screen is locked");
            release();
            await Bun.sleep(2000);
            continue;
          }
          if (state === "elsewhere") {
            const prior = await remoteActiveWindowPid();
            if (prior === "locked") {
              says("Screen is locked");
              release();
              await Bun.sleep(2000);
              continue;
            }
            const origPid = typeof prior === "number" && prior !== pid ? prior : 0;
            focusRestore = { mode: "remote", origPid };
            if (!canHoldKeys) await ui(press ? "gap-press" : "gap");
          }
        }
      }
      idleSince = Date.now();
      if (place !== "here") {
        let linkHold: Extract<KeyHold, { grabbed: true }> | undefined;
        if (focusRestore?.mode === "remote" && canHoldKeys) {
          const grabbed = await startKeyHold();
          if (grabbed.grabbed) linkHold = grabbed;
          else if (grabbed.reason === "held") { await Bun.sleep(50); continue; }
          else await ui(press ? "gap-press" : "gap");
        }
        try {
          if (focusRestore?.mode === "remote") {
            focusGuard = startRemoteFocusGuard(focusRestore.origPid, pid);
            linkHold?.onExpiring(() => { void focusGuard?.stop(); });
          }
          switched = openLink(shared.at);
          if (focusRestore?.mode === "lender") {
            await Bun.sleep(150);
            await restoreFocus();
          } else if (linkHold && focusRestore?.mode === "remote") {
            // Wait for guard-restore to return focus to the editor before replaying held keys.
            const guardAt = focusGuard ? await focusGuard.wait(1100) : 0;
            focusGuard = undefined;
            if (guardAt > idleSince) idleSince = guardAt;
            if (guardAt === 0) {
              const returnedAt = await restoreRemoteKeyboard(focusRestore.origPid, pid);
              if (returnedAt > idleSince) idleSince = returnedAt;
            }
          }
        } finally {
          await linkHold?.release();
        }
        if (!switched) {
          says("Waiting for Desktop to take the link that is queued before this one");
          await restoreFocus();
          release();
          await Bun.sleep(1000);
          continue;
        }
      }
      if (route === "window" && !press) {
        const ready = await ui("ready");
        refresh();
        if (blockedTurn()) return report({ status: "busy", turn: running });
        if (ready === "gone") return report({ status: "gone" });
        if (ready === "interrupted") { interruptedBy(); continue; }
        if (ready === "waits") {
          if (switched) await back();
          switched = false;
          await restoreFocus();
          release();
          await Bun.sleep(1000);
          continue;
        }
        await stopFocusGuard();
        clipboard = (process.env.WAYLAND_DISPLAY ? borrowClipboard : borrowXClipboard)(options.includes("--replace-clipboard"));
        refresh();
        if (blockedTurn()) return report({ status: "busy", turn: running });
        if (prompt && bridge) { says("Waiting for the open prompt in this chat to be answered"); continue; }
        // Enter can take the paste before our Send. Claim the ID and audit offset before
        // the first paste, just as we do before a background insertion or button press.
        start = statSync(chat.audit).size;
        writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: "wx" });
        writeFileSync(typing, "", { mode: 0o600 });
        const typed = await type(clipboard).catch(error => {
          // After an uncertain paste, keep the original claim. Never clear a concurrent edit.
          if (existsSync(typing)) unlinkSync(typing);
          throw error;
        });
        if (typed === "pending") {
          unlinkSync(typing);
          break;
        }
        if (typed === "unread") {
          unlinkSync(record);
          unlinkSync(typing);
          throw Error("A format of what was copied last can't be read, so it couldn't be given back. Copy something else, or retry with --replace-clipboard to discard it.");
        }
        verifiedReference = typed === "reference";
        if (!verifiedReference && typed !== "done") {
          interruptedBy();
          unlinkSync(record);
          if (existsSync(typing)) unlinkSync(typing);
          continue;
        }
      }
      if (start === undefined) {
        start = statSync(chat.audit).size;
        writeFileSync(record, JSON.stringify({ hash, start }), { mode: 0o600, flag: "wx" });
      }
      if (route === "window" && !press) unlinkSync(typing);
      const ended = await ui(press ? "press" : verifiedReference ? "submit-reference" : "submit");
      if (ended === "pending") {
        // Return the window and clipboard before awaiting evidence of a possible Enter.
        if (route === "window") break;
        release();
        await awaitPhone(start);
        break;
      }
      if (ended !== "done") {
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
      break;
    } finally {
      // Each of these is his: one that fails leaves none of the others undone.
      try { await clipboard?.back(); } finally {
        if (switched && (start !== undefined || editing)) try { await back(); } catch (error) { console.error((error as Error).message); }
        try { await restoreFocus(); } finally { release(); }
      }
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
