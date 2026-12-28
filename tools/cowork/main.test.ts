import { spawn, spawnSync } from "node:child_process";
import { createHash, generateKeyPairSync, sign } from "node:crypto";
import { afterEach, expect, test } from "bun:test";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { type Act, over, rowsOf, runningTurn, took } from "./log.js";
import { bridgeAct, bridgeReply, desktopPeerId, mailed, markRead, pieces, receipt, resolveChat, stands } from "./main.ts";

const roots: string[] = [];
afterEach(() => {
  for (const root of roots.splice(0)) rmSync(root, { recursive: true });
});

function fixture() {
  const root = mkdtempSync(join(tmpdir(), "cowork-"));
  roots.push(root);
  const dir = join(root, "local-agent-mode-sessions", "account", "org");
  const id = "local_12345678-0000-0000-0000-000000000000";
  const cli = "12345678-1234-1234-1234-123456789abc";
  const file = join(dir, id + ".json");
  mkdirSync(join(dir, "12345678"), { recursive: true });
  writeFileSync(file, JSON.stringify({ sessionId: id, cliSessionId: cli, spaceId: "space" }));
  return { root, id, cli, file, audit: join(dir, "12345678", "audit.jsonl") };
}

test("Desktop, CLI and Project addresses select only the original conversation", () => {
  const { root, id, cli, file, audit } = fixture();
  const peer = "dp-" + "a".repeat(28);
  const cards = "app://localhost/epitaxy/project/chan_space?thread=cmsg_space" + id.slice(6).replaceAll("-", "") + "000000000000";
  const cwd = join(file, "..", "12345678/host-cwd");
  const sessions = join(cwd, "../.claude/sessions");
  mkdirSync(sessions, { recursive: true });
  writeFileSync(join(sessions, "23.json"), JSON.stringify({ pid: 23, entrypoint: "local-agent", sessionId: cli }));
  writeFileSync(join(root, "45.json"), JSON.stringify({
    kind: "splice-peer", name: peer, cwd, lifecycleBinding: { nativeOwner: { pid: 23 } },
  }));
  for (const target of [id, cli, peer]) {
    expect(resolveChat(root, target, root)).toEqual({ id, audit, peer, cards });
  }
  expect(() => resolveChat(root, id.slice(0, 14), root)).toThrow("full");
  const other = id.replace("12345678", "87654321");
  writeFileSync(file.replace(id, other), JSON.stringify({ sessionId: other, cliSessionId: cli }));
  mkdirSync(join(file, "..", "87654321"));
  expect(() => resolveChat(root, cli, root)).toThrow("full");
  expect(resolveChat(root, id, root)).toEqual({ id, audit, peer, cards });
  // Ended project chat resolves by deterministic dp- ID without nativeOwner or CLI session file.
  const deterministicPeer = desktopPeerId(file, "space")!;
  const emptyReg = mkdtempSync(join(tmpdir(), "cowork-empty-reg-"));
  roots.push(emptyReg);
  expect(resolveChat(root, deterministicPeer, emptyReg)).toEqual({ id, audit, peer: deterministicPeer, cards });
  writeFileSync(file, JSON.stringify({ sessionId: id, cliSessionId: cli, spaceId: "space", isArchived: true }));
  expect(() => resolveChat(root, deterministicPeer, emptyReg)).toThrow("Restore this archived chat");
});

test("only a new, complete, non-replayed user message confirms the submission", () => {
  const { audit } = fixture();
  const text = "Olá 👋\n東京";
  const row = { type: "user", message: { content: text }, uuid: "old" };
  writeFileSync(audit, JSON.stringify(row) + "\n");
  const start = statSync(audit).size;
  const append = (s: string) => writeFileSync(audit, s, { flag: "a" });
  for (const change of [{ isReplay: true }, { type: "assistant" }, { message: { content: "other" } }]) {
    append(JSON.stringify({ ...row, ...change }) + "\n");
  }
  append(JSON.stringify({ ...row, uuid: "new" }));
  expect(receipt(audit, start, text)).toBeUndefined();
  append("\n");
  expect(receipt(audit, start, text)).toEqual({ uuid: "new", status: "submitted" });
  append(JSON.stringify({ type: "command_lifecycle", state: "started", command_uuid: "other" }) + "\n");
  expect(receipt(audit, start, text)?.status).toBe("submitted");
  append(JSON.stringify({ type: "command_lifecycle", state: "started", command_uuid: "new" }) + "\n");
  expect(receipt(audit, start, text)?.status).toBe("delivered");
});

test("his words are found as Desktop keeps them: behind what it adds, and with a bare address made a link", () => {
  const { audit } = fixture();
  const text = "see www.foo.com and https://x.y/z";
  const kept = "see [www.foo.com](https://www.foo.com) and https://x.y/z";
  for (const content of [kept, "<artifact-view-context>\n{}\n</artifact-view-context>\n\n" + kept, [{ type: "text", text: kept }]]) {
    writeFileSync(audit, JSON.stringify({ type: "user", uuid: "u", message: { content } }) + "\n");
    expect(receipt(audit, 0, text)?.uuid).toBe("u");
  }
  for (const content of ["and more: " + kept, "see [www.foo.com](https://elsewhere.com) and https://x.y/z"]) {
    writeFileSync(audit, JSON.stringify({ type: "user", uuid: "u", message: { content } }) + "\n");
    expect(receipt(audit, 0, text)).toBeUndefined();
  }
});

test("long text goes in pieces that end after a space and lose nothing", () => {
  const text = Array.from({ length: 900 }, (_, i) => (i % 9 ? "word" + i : "東京 👋 https://example.com/" + i + "\n")).join(" ");
  const parts = pieces(text);
  expect(parts.join("")).toBe(text);
  expect(parts.length).toBeGreaterThan(2);
  for (const part of parts) expect(Array.from(part).length).toBeLessThanOrEqual(3500);
  for (const part of parts.slice(0, -1)) expect(part).toMatch(/\s$/);
  expect(pieces("x".repeat(8000)).join("")).toBe("x".repeat(8000));
});

test("words are the same however Desktop keeps their spaces and invisible characters, and never other words", () => {
  const dir = mkdtempSync(join(tmpdir(), "cowork-ink-"));
  const audit = join(dir, "audit.jsonl");
  const kept = (content: string, text: string) => {
    writeFileSync(audit, JSON.stringify({ type: "user", uuid: "u1", message: { content } }) + "\n");
    return receipt(audit, 0, text)?.uuid;
  };
  expect(kept("a b\nc", "a\u00a0b\u200b\nc")).toBe("u1");
  expect(kept("see [www.a.com](https://www.a.com)", "see www.a.com")).toBe("u1");
  expect(kept("<seen>x</seen>\n\nship it", "ship it")).toBe("u1");
  expect(kept("ship it now", "ship it")).toBeUndefined();
  rmSync(dir, { recursive: true });
});

const line = (...rows: object[]) => rows.map(row => JSON.stringify(row) + "\n").join("");
const cycle = (state: string, command_uuid: string) => ({ type: "command_lifecycle", state, command_uuid });
const asks = (uuid: string) => ({ type: "system", subtype: "permission_request", uuid, tool_name: "Bash" });
const answered = (uuid: string) => ({ type: "system", subtype: "permission_response", uuid });

test("a stop is for the turn it names, and for no turn after it", () => {
  const { audit } = fixture();
  const stop: Act = { kind: "stop", turn: "one" };
  const at = (...rows: object[]) => { writeFileSync(audit, line(...rows)); return stands(stop, audit); };
  expect(at(cycle("queued", "one"))).toBe(false);
  expect(at(cycle("started", "one"))).toBe(true);
  // A message that joined it while it ran doesn't rename it.
  expect(at(cycle("started", "one"), cycle("started", "two"))).toBe(true);
  expect(at(cycle("started", "one"), { type: "result" }, cycle("started", "two"))).toBe(false);
  expect(at(cycle("started", "one"), cycle("cancelled", "one"))).toBe(false);
  expect(runningTurn(rowsOf(line(cycle("started", "one"), { type: "result" })))).toBeUndefined();
  expect(took(stop, rowsOf(line({ type: "result" })))).toBe(true);
});

test("an answer is for the one request it names, while that is open, and waits behind the one Desktop shows first", () => {
  const { audit } = fixture();
  const allow: Act = { kind: "permission", request: "r1", choice: "once" };
  const at = (...rows: object[]) => { writeFileSync(audit, line(...rows)); return stands(allow, audit); };
  expect(at(asks("r1"))).toBe(true);
  expect(at(asks("r2"))).toBe(false);
  expect(at(asks("r1"), answered("r1"))).toBe(false);
  expect(at(asks("r1"), asks("r2"))).toBe(true);
  expect(at(asks("r2"), asks("r1"))).toBe("behind");
  // Desktop writes no answer for one it allowed itself or took back.
  expect(at(asks("r2"), asks("r1"), { type: "system", subtype: "permission_auto_approved", uuid: "r2" })).toBe(true);
  const block = (type: string, content: object) => ({ type, message: { content: [content] } });
  expect(at(block("assistant", { type: "tool_use", id: "c2", name: "Bash" }), asks("r2"), asks("r1"), block("user", { type: "tool_result", tool_use_id: "c2" }))).toBe(false);
  expect(at(asks("r1"), { type: "result" })).toBe(false);
  const later = (...rows: object[]) => rowsOf(line(...rows));
  for (const row of [answered("r1"), { type: "result" }]) expect(over(allow, later(row))).toBe(true);
  expect(over(allow, later(asks("r2")))).toBe(false);
  expect(over(allow, later({ type: "assistant" }))).toBe(false);
  expect([took(allow, later(answered("r1"))), took(allow, later(answered("r2")))]).toEqual([true, false]);
});

test("a card answer is for the card it names, until that is answered or closed", () => {
  const { audit } = fixture();
  const card = "cmsg_abc";
  const press: Act = { kind: "card", card, options: ["A", "B"], option: 0 };
  const posted = { type: "user", message: { content: [{ type: "tool_result", content: "message_id: " + card }] } };
  const pressed = (id: string) => ({ type: "user", message: { content: "The user answered your decision card " + id + " in the app by pressing option A" } });
  const closed = { type: "assistant", message: { content: [{ type: "tool_use", name: "mcp__session_info__close_decision", input: { message_id: card } }] } };
  const at = (...rows: object[]) => { writeFileSync(audit, line(...rows)); return stands(press, audit); };
  expect(at()).toBe(false);
  expect(at(posted)).toBe(true);
  expect(at(posted, pressed("cmsg_other"))).toBe(true);
  expect(at(posted, pressed(card))).toBe(false);
  expect(at(posted, closed)).toBe(false);
  expect([took(press, [pressed(card)] as never), took(press, [closed] as never)]).toEqual([true, false]);
  // While a turn runs, the press is logged in Desktop's own words first, and the row that names the card comes later.
  const chose = (label: string, more = {}) => [{ type: "user", message: { content: `Chose "${label}" on the decision card asking "Which?"` }, ...more }] as never;
  const marked: Act = { ...press, options: ["A (Recommended)", "B"] };
  expect([took(press, chose("A")), took(marked, chose("A")), took(press, chose("B")), took(press, chose("A", { isReplay: true }))]).toEqual([true, true, false, false]);
});

test("a line still being written, or cut off at the front, is left out", () => {
  expect(rowsOf('cut"}\n{"type":"a"}\n{"type":"b"')).toEqual([{ type: "a" }] as never);
});

test("a press is signed apart from a reply: neither signature serves for the other", () => {
  const { root, id } = fixture();
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(root, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  const act = JSON.stringify({ kind: "stop", turn: "one" });
  const by = (version: string) => sign(null, Buffer.from(JSON.stringify([version, id, "42", act])), privateKey).toString("base64");
  expect(bridgeAct(root, id, "42", JSON.stringify({ act, signature: by("splice-cowork/act/v1") }))).toEqual({ kind: "stop", turn: "one" });
  expect(() => bridgeAct(root, id, "42", JSON.stringify({ act, signature: by("splice-cowork/v1") }))).toThrow("signature");
  expect(() => bridgeReply(root, id, "42", JSON.stringify({ text: act, signature: by("splice-cowork/act/v1") }))).toThrow("signature");
  expect(() => bridgeAct(root, id, "43", JSON.stringify({ act, signature: by("splice-cowork/act/v1") }))).toThrow("signature");
});

test("a bridge signature binds the exact address, request ID and text", () => {
  const { root, id, cli } = fixture();
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(root, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  const text = "One\n二";
  const payload = JSON.stringify(["splice-cowork/v1", id, "42", text]);
  const signature = sign(null, Buffer.from(payload), privateKey).toString("base64");
  const input = JSON.stringify({ text, signature });
  expect(bridgeReply(root, id, "42", input)).toBe(text);
  expect(() => bridgeReply(root, cli, "42", input)).toThrow("signature");
  expect(() => bridgeReply(root, id, "43", input)).toThrow("signature");
  expect(() => bridgeReply(root, id, "42", input.replace("One", "Two"))).toThrow("signature");
  expect(() => bridgeReply(root, id, "42", JSON.stringify({ text, ownerVerified: true }))).toThrow("signature");
});

test("wake puts in the message itself under its sender's name, and none from an unverified sender", () => {
  const { root } = fixture();
  const dir = join(root, "peers", "dp-test");
  mkdirSync(dir, { recursive: true });
  const mail = { id: "42", kind: "message", from: { name: "test-session", check: "registered" }, text: "Is #42 merged?\nPlease answer." };
  const old = process.env.SPLICE_STATE_DIR;
  process.env.SPLICE_STATE_DIR = root;
  try {
    const journal = join(dir, "journal.jsonl");
    writeFileSync(journal, JSON.stringify(mail) + "\n");
    expect(() => mailed("dp-test", "42")).toThrow("authenticated");
    writeFileSync(journal, "{corrupt-line\n" + JSON.stringify({ ...mail, auth: "token" }) + "\n");
    expect(mailed("dp-test", "42")).toBe("Message from the session test-session (mail 42):\n\nIs #42 merged?\nPlease answer.");
    writeFileSync(
      journal,
      JSON.stringify({ ...mail, seq: 3, auth: "token" }) + "\n" +
        JSON.stringify({ ...mail, id: "41", seq: 1, auth: "token" }) + "\n",
    );
    markRead("dp-test", "42");
    expect(readFileSync(join(dir, "read.cursor"), "utf8")).toBe("3");
    markRead("dp-test", "41");
    expect(readFileSync(join(dir, "read.cursor"), "utf8")).toBe("3");
  } finally {
    if (old === undefined) delete process.env.SPLICE_STATE_DIR;
    else process.env.SPLICE_STATE_DIR = old;
  }
});

test("managed Project wake recovers the original ID and sender without advancing the cursor", () => {
  const { root, id } = fixture();
  const config = join(root, "config");
  const profile = join(config, "claude-splice", "Claude-3p");
  const dir = join(profile, "local-agent-mode-sessions", "account", "org");
  const state = join(profile, "splice-wake");
  const file = join(dir, id + ".json");
  const audit = join(dir, "12345678", "audit.jsonl");
  mkdirSync(join(dir, "12345678"), { recursive: true });
  mkdirSync(state);
  writeFileSync(file, JSON.stringify({ sessionId: id, cliSessionId: "cli", spaceId: "space" }));
  const peer = desktopPeerId(file, "space")!;
  const inbox = join(root, "peers", peer);
  mkdirSync(inbox, { recursive: true });
  const from = { check: "registered", name: "Test worker #5", claimedName: "node-5" };
  const mail = { seq: 1, id: "worker:" + "x".repeat(121), kind: "message", text: "Same words", auth: "token", from };
  const again = { ...mail, seq: 2, id: "next" };
  const journal = join(inbox, "journal.jsonl");
  const digest = (x: string) => createHash("sha256").update(x).digest("hex");
  const path = (key: string) => join(state, digest(id + ":" + key));
  const run = (key: string) => spawnSync(process.execPath,
    [join(import.meta.dir, "main.ts"), "wake", peer, "--managed", "--id=" + key], {
      encoding: "utf8", env: { ...process.env, XDG_CONFIG_HOME: config, SPLICE_STATE_DIR: root },
    });
  writeFileSync(journal, line({ ...mail, from: { ...from, check: "unregistered" } }));
  expect(run(mail.id).stderr).toContain("authenticated");
  writeFileSync(journal, line(mail, again));
  const legacy = "Message from the session Test worker #5:\n\nSame words";
  writeFileSync(path(mail.id), JSON.stringify({ hash: digest(legacy), start: 0, status: "submitted", uuid: "one" }));
  writeFileSync(audit, line({ type: "user", uuid: "one", message: { content: legacy } }, cycle("started", "one")));
  expect(JSON.parse(run(mail.id).stdout)).toMatchObject({ status: "delivered", uuid: "one", id: mail.id });
  expect(JSON.parse(readFileSync(path(mail.id), "utf8")).status).toBe("delivered");
  expect(existsSync(join(inbox, "read.cursor"))).toBe(false);

  const second = "Message from the session node-5 (mail next):\n\nSame words";
  writeFileSync(path(again.id), JSON.stringify({ hash: digest(second), start: 0 }));
  utimesSync(path(again.id), 1, 1);
  // An old pre-Send claim with no proof must get as far as the actual Desktop, not confirm the other ID.
  expect(run(again.id).stderr).toContain("not active");
  // Preserve the claim and its audit boundary until the composer is free.
  expect(JSON.parse(readFileSync(path(again.id), "utf8"))).toEqual({ hash: digest(second), start: 0 });
  const steer = "peer-" + digest(peer + "\0" + again.id).slice(0, 32);
  const prompt = "Message from the session node-5:\n\nSame words";
  writeFileSync(join(root, "desktop-steer.json"), JSON.stringify({ accepted: {
    [steer]: { target: peer, delivery: "entered", digest: digest(peer + "\0" + prompt) },
  } }));
  expect(JSON.parse(run(again.id).stdout)).toMatchObject({ status: "delivered", id: again.id });
  expect(existsSync(join(inbox, "read.cursor"))).toBe(false);
}, 20_000);

test("the command itself: --now is for the person's own signed message, and an ID already sent is never sent again", async () => {
  const { root, id } = fixture();
  const config = join(root, "config");
  const profile = join(config, "claude-splice", "Claude-3p");
  const dir = join(profile, "local-agent-mode-sessions", "account", "org");
  const state = join(profile, "splice-wake");
  mkdirSync(join(dir, "12345678"), { recursive: true });
  mkdirSync(state);
  writeFileSync(join(dir, id + ".json"), JSON.stringify({ sessionId: id, cliSessionId: "cli", spaceId: "space" }));
  const audit = join(dir, "12345678", "audit.jsonl");
  writeFileSync(audit, "");
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(state, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  const env = { HOME: root, PATH: process.env.PATH, XDG_CONFIG_HOME: config, SPLICE_STATE_DIR: root };
  const input = (text: string) => {
    const signature = sign(null, Buffer.from(JSON.stringify(["splice-cowork/v1", id, "42", text])), privateKey).toString("base64");
    return JSON.stringify({ text, signature });
  };
  const run = (args: string[], text = "") => {
    const ended = spawnSync(process.execPath, [join(import.meta.dir, "main.ts"), ...args], {
      input: input(text), encoding: "utf8", env,
    });
    return { said: ended.stdout.trim().split("\n").filter(Boolean).map(row => JSON.parse(row)), error: ended.stderr, status: ended.status };
  };
  expect(run(["features"]).said[0].features).toContain("bridge-now");
  expect(run(["wake", id, "--id=42", "--now"]).error).toContain("Usage");
  const send = ["bridge", id, "--id=42", "--now"];
  // Desktop isn't running here. Keep the signed answer waiting without opening Desktop or claiming submission.
  const waiting = Bun.spawn([process.execPath, join(import.meta.dir, "main.ts"), ...send], {
    stdin: new Blob([input("Ship it")]), stdout: "pipe", env,
  });
  try {
    const { value } = await waiting.stdout.getReader().read();
    expect(JSON.parse(new TextDecoder().decode(value))).toMatchObject({ status: "waiting", id: "42", session: id });
  } finally {
    waiting.kill();
    await waiting.exited;
  }
  const receipts = () => readdirSync(state).filter(name => name !== "torad-code.pub" && name !== "composer.lock");
  expect(receipts()).toEqual([]);
  // Send was pressed under this ID before: the log settles it, and other words can't take the ID.
  const digest = (text: string) => createHash("sha256").update(text).digest("hex");
  writeFileSync(join(state, digest(id + ":42")), JSON.stringify({ hash: digest("bridge\0Ship it"), start: 0 }));
  writeFileSync(audit, line({ type: "user", uuid: "u1", message: { content: "Ship it" } }, cycle("started", "u1")));
  expect(run(send, "Ship it").said).toEqual([{ session: id, id: "42", ownerVerified: true, uuid: "u1", status: "delivered" }]);
  expect(run(send, "Something else")).toMatchObject({ said: [], status: 1 });
}, 20_000);

/** Runs `link.sh` beside a stand-in Desktop: its lock, a socket that listens, and a start that does what `start` says. */
function linkRig(start: string) {
  const dir = mkdtempSync(join(tmpdir(), "cowork-link-"));
  roots.push(dir);
  writeFileSync(join(dir, "start"), `#!/bin/sh\nlock='${dir}/SingletonLock'; echo "$$ $1" >> '${dir}/starts'\n${start}\n`, { mode: 0o755 });
  // Takes no connection, as a frozen Desktop.
  const frozen = () => {
    // Stopped once it listens, so what connects stays in the queue.
    const child = spawn(process.execPath, ["-e", `require("node:net").createServer().listen(${JSON.stringify(join(dir, "SingletonSocket"))}, () => {
      require("node:fs").symlinkSync("this-host-" + process.pid, ${JSON.stringify(join(dir, "SingletonLock"))}); process.kill(process.pid, "SIGSTOP"); })`]);
    while (!existsSync(join(dir, "SingletonSocket")) || spawnSync("readlink", [join(dir, "SingletonLock")]).status !== 0) Bun.sleepSync(20);
    return child;
  };
  const link = (url: string) => {
    const child = spawn(join(import.meta.dir, "link.sh"), [join(dir, "SingletonLock"), join(dir, "gate"), join(dir, "start"), url]);
    return { child, ended: new Promise<void>(done => child.on("exit", () => done())) };
  };
  return { dir, frozen, link, starts: () => readFileSync(join(dir, "starts"), "utf8").trim().split("\n") };
}
const connects = (dir: string) => `exec '${process.execPath}' -e 'require("node:net").connect("${dir}/SingletonSocket"); setTimeout(() => {}, 60000)'`;
const linux = test.skipIf(process.platform !== "linux");

linux("the wake command resumes only its own unchanged pre-Send draft", () => {
  const { root, id } = fixture();
  const profile = join(root, "claude-splice", "Claude-3p");
  const dir = join(profile, "local-agent-mode-sessions", "account", "org");
  const file = join(dir, id + ".json");
  const peer = desktopPeerId(file, "space")!;
  const inbox = join(root, "peers", peer);
  const state = join(profile, "splice-wake");
  const audit = join(dir, "12345678", "audit.jsonl");
  mkdirSync(join(dir, "12345678"), { recursive: true });
  mkdirSync(state);
  mkdirSync(inbox, { recursive: true });
  writeFileSync(file, JSON.stringify({ sessionId: id, cliSessionId: "cli", spaceId: "space" }));
  writeFileSync(audit, "");
  const from = { check: "registered", name: "Title #1", claimedName: "node-1" };
  const text = "Message from the session node-1 (mail request-5):\n\nA request";
  writeFileSync(join(inbox, "journal.jsonl"), line({
    kind: "message", seq: 1, auth: "token", id: "request-5", from, text: "A request",
  }));
  const digest = (words: string) => createHash("sha256").update(words).digest("hex");
  const record = join(state, digest(id + ":request-5"));
  writeFileSync(record, JSON.stringify({ hash: digest(text), start: 0 }));
  utimesSync(record, 1, 1);

  // All UI calls run against the private accessibility tree. No real Desktop, session bus or input device.
  const screen = join(root, "screen.json");
  const view = (draft: string) => writeFileSync(screen, JSON.stringify({ page: "target", draft }));
  const fake = join(import.meta.dir, "test", "desktop.js");
  const env = { HOME: root, XDG_CONFIG_HOME: root, SPLICE_STATE_DIR: root, PATH: root, BUN: process.execPath, FAKE: fake };
  view(text + " edited");
  const ready = spawnSync(process.execPath,
    [fake, "-m", join(import.meta.dir, "composer.js"), "123", id, "ready", "request-5", "1", "wake"],
    { env, encoding: "utf8", input: JSON.stringify({ at: "app://localhost/cowork/" + id, text, over: text }) });
  expect(ready.status).toBe(15);
  expect(JSON.parse(ready.stdout).reason).toContain("draft");
  expect(JSON.parse(readFileSync(screen, "utf8")).draft).toBe(text + " edited");

  view(text);
  for (const tool of ["sh", "cat", "flock"]) symlinkSync(Bun.which(tool)!, join(root, tool));
  writeFileSync(join(root, "gjs"), '#!/bin/sh\nexec "$BUN" "$FAKE" "$@"\n', { mode: 0o700 });
  symlinkSync("fixture-" + process.pid, join(profile, "SingletonLock"));
  const preload = join(root, "identity.ts");
  writeFileSync(preload, `import fs from "node:fs";
    import { mock } from "bun:test";
    const real = fs.realpathSync;
    mock.module("node:fs", () => ({ ...fs, realpathSync: path =>
      path === "/usr/lib/claude-desktop/claude-desktop" ? real(process.execPath) : real(path) }));`);
  const sent = spawnSync(process.execPath, ["--preload", preload, join(import.meta.dir, "main.ts"),
    "wake", peer, "--managed", "--id=request-5"], { env, encoding: "utf8" });
  expect(sent.stderr).toBe("");
  expect(JSON.parse(sent.stdout)).toMatchObject({ id: "request-5", status: "delivered", ownerVerified: false });
  expect(JSON.parse(readFileSync(screen, "utf8")).submitted).toBe(text);
  expect(rowsOf(readFileSync(audit, "utf8")).map(row => row.type)).toEqual(["user", "command_lifecycle"]);
  expect(existsSync(join(inbox, "read.cursor"))).toBe(false);
});

linux("links to a Desktop that doesn't answer end before the 20 s at which they would end it, and only one waits there", async () => {
  const rig = linkRig('. "$(dirname "$0")/connect"');
  writeFileSync(join(rig.dir, "connect"), connects(rig.dir));
  const desktop = rig.frozen();
  const from = Date.now();
  await Promise.all(["a", "b", "c", "d", "e", "f", "g", "h"].map(url => rig.link("claude://" + url).ended));
  await rig.link("claude://later").ended;
  expect(rig.starts()).toHaveLength(1);
  expect(Date.now() - from).toBeGreaterThan(18_000);
  expect(spawnSync("kill", ["-0", rig.starts()[0]!.split(" ")[0]!]).status).not.toBe(0);
  expect(desktop.exitCode).toBeNull();
  desktop.kill("SIGKILL");
}, 60_000);

linux("a link that starts Desktop is that Desktop and is never cut off, also when the old one closed just then", async () => {
  const closed = linkRig('ln -s this-host-$$ "$lock"; exec sleep 40');
  const closing = linkRig('sleep 1; kill -KILL "$(readlink "$lock" | sed "s/.*-//")"; ln -sfn this-host-$$ "$lock"; exec sleep 40');
  closing.frozen();
  const links = [closed.link("claude://a"), closing.link("claude://a")];
  await Bun.sleep(13_000);
  for (const [at, rig] of [closed, closing].entries()) {
    expect(links[at]!.child.exitCode).toBeNull();
    // The unit's own process, with nothing between.
    expect(Number(rig.starts()[0]!.split(" ")[0])).toBe(links[at]!.child.pid!);
    links[at]!.child.kill();
  }
}, 30_000);
