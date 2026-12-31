import { afterEach, expect, test } from "bun:test";
import { generateKeyPairSync, sign, verify } from "node:crypto";
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { spawn } from "node:child_process";
import { once } from "node:events";

const linux = test.skipIf(process.platform !== "linux");
const clean: (() => void | Promise<void>)[] = [];
afterEach(async () => { while (clean.length) await clean.pop()!(); });

const target = "local_12345678-0000-0000-0000-000000000000";
const id = "phone-42";
const words = "Olá, ready? 👋";
const question = { type: "system", subtype: "permission_request", uuid: "q", tool_name: "AskUserQuestion" };
const answer = { type: "system", subtype: "permission_response", uuid: "q" };
const start = (command_uuid: string) => ({ type: "command_lifecycle", state: "started", command_uuid });
const message = { type: "user", message: { content: words }, uuid: "reply" };

function phone(window = false) {
  const root = mkdtempSync(join(tmpdir(), "phone-test-"));
  clean.push(() => rmSync(root, { recursive: true }));
  const profile = join(root, "claude-splice", "Claude-3p");
  const dir = join(profile, "local-agent-mode-sessions", "account", "org");
  const state = join(profile, "splice-wake");
  const audit = join(dir, "12345678", "audit.jsonl");
  mkdirSync(join(dir, "12345678"), { recursive: true });
  mkdirSync(state);
  writeFileSync(join(dir, target + ".json"), JSON.stringify({ sessionId: target, cliSessionId: "cli", spaceId: "space" }));
  writeFileSync(audit, "");
  const log = (...rows: object[]) => appendFileSync(audit, rows.map(r => JSON.stringify(r) + "\n").join(""));
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(state, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  const access = join(root, "unsafe");
  // No session bus, display, devices or live chats. Running turns must never touch a
  // keyboard, clipboard or link. Resting cases get a private link handler and clipboard.
  for (const tool of ["sh", "cat", "flock"]) symlinkSync(Bun.which(tool)!, join(root, tool));
  for (const tool of ["busctl", "key-hold", ...(window ? [] : ["systemd-run", "xclip", "xprintidle"])]) {
    writeFileSync(join(root, tool), '#!/bin/sh\necho "$0 $*" >> "$HOME/unsafe"\nexit 1\n', { mode: 0o700 });
  }
  writeFileSync(join(root, "gjs"), '#!/bin/sh\nexec "$BUN" "$FAKE" "$@"\n', { mode: 0o700 });
  if (window) {
    writeFileSync(join(root, "systemd-run"), '#!/bin/sh\nexec "$BUN" "$FAKE" -m link.sh "$@"\n', { mode: 0o700 });
    writeFileSync(join(root, "xclip"), '#!/bin/sh\nexec "$BUN" "$FAKE" -m clipboard.js "$@"\n', { mode: 0o700 });
  }
  // Only the executable identity is virtual. The actual command still checks the profile lock.
  symlinkSync("fixture-" + process.pid, join(profile, "SingletonLock"));
  const preload = join(root, "identity.ts");
  writeFileSync(preload, `import fs from "node:fs";
    import { mock } from "bun:test";
    const real = fs.realpathSync;
    mock.module("node:fs", () => ({ ...fs, realpathSync: path =>
      path === "/usr/lib/claude-desktop/claude-desktop" ? real(process.execPath) : real(path) }));`);
  const screen = join(root, "screen.json");
  const view = (details: object) => writeFileSync(screen, JSON.stringify({ focus: "editor", draft: "", ...details }));
  const shown = () => JSON.parse(readFileSync(screen, "utf8"));
  view({ page: "other" });
  const run = (act?: object, port?: number, flags = window ? [] : ["--now"], requestId = id, body = words,
    intent?: { priority: string; gatewayTurn?: string; tamper?: boolean }) => {
    const raw = act ? JSON.stringify(act) : body;
    const version = act ? "splice-cowork/act/v1" : flags.includes("--window-only") ? "splice-cowork/window/v1" : "splice-cowork/v1";
    const signature = sign(null, Buffer.from(JSON.stringify([version, target, requestId, raw])), privateKey).toString("base64");
    const args = ["--preload", preload, join(import.meta.dir, "main.ts"), act ? "act" : "bridge", target, "--id=" + requestId, ...flags];
    const child = spawn(process.execPath, args, { env: {
      HOME: root, PATH: root, XDG_CONFIG_HOME: root, SPLICE_STATE_DIR: root, WAYLAND_DISPLAY: window ? undefined : "private",
      SPLICE_CONTROL_PORT: String(port ?? 0), SPLICE_KEY_HOLD_CMD: join(root, "key-hold"),
      BUN: process.execPath, FAKE: join(import.meta.dir, "test", "desktop.js"),
    } });
    const gateway = intent && {
      session: "cli", priority: intent.priority, gatewayTurn: intent.gatewayTurn,
      gatewaySignature: sign(null, Buffer.from(JSON.stringify([
        intent.gatewayTurn ? "splice-cowork/v3" : "splice-cowork/v2", target, "cli", requestId, body,
        intent.tamper ? "next" : intent.priority, ...intent.gatewayTurn ? [intent.gatewayTurn] : [],
      ])), privateKey).toString("base64"),
    };
    child.stdin.end(JSON.stringify(act ? { act: raw, signature } : { text: body, signature, ...gateway }));
    let error = "";
    child.stderr.on("data", b => { error += b; });
    const output = createInterface({ input: child.stdout })[Symbol.asyncIterator]();
    const stopped = once(child, "close");
    clean.push(async () => { if (child.exitCode === null && child.signalCode === null) child.kill(); await stopped; });
    const next = async () => {
      const row = await output.next();
      if (row.done) {
        await stopped;
        throw Error("No command output: " + error);
      }
      return JSON.parse(row.value);
    };
    return Object.assign(next, {
      async crash() {
        child.kill("SIGKILL");
        await stopped;
      },
    });
  };
  const untouched = () => {
    expect(existsSync(access) ? readFileSync(access, "utf8") : "").toBe("");
    expect(shown().focus).toBe("editor");
    expect(readdirSync(state).filter(f => /\.(draft|typing)$/.test(f))).toEqual([]);
  };
  return { root, audit, view, shown, log, run, untouched, publicKey };
}

const card = { kind: "card", card: "cmsg_1234", options: ["A", "B"], option: 1 };
const decision = { type: "assistant", message: { content: "Decision " + card.card } };
const finished = { type: "result" };

for (const page of ["other", "target"]) {
  for (const option of [true, false]) {
    linux(`resting project: ${page} chat shown, ${option ? "option" : "own words"} reaches the thread once`, async () => {
      const rig = phone(true);
      rig.view({ page, focused: true, clipboard: "keep", draft: page === "other" ? "other draft" : "" });
      rig.log(start("asking"), decision, finished);
      const act = option ? card : { kind: "reply", card: card.card, text: words };
      const result = await rig.run(act)();
      expect(result).toMatchObject({ status: "delivered", ownerVerified: true });
      expect(await rig.run(act)()).toEqual(result);
      expect(rig.shown().messages).toEqual([option ? "B" : words]);
      expect(rig.shown().clipboard).toBe("keep");
      expect(rig.shown().draft).toBe("");
      rig.untouched();
    });
  }
}

for (const option of [false, true]) {
  linux(`a paused draft in this chat survives a phone ${option ? "choice" : "reply"} in its separate project thread`, async () => {
    const rig = phone(true);
    const uri = "app://localhost/cowork/" + target;
    rig.view({ uri, focused: true, draft: "still typing", clipboard: "keep" });
    rig.log(start("asking"), decision, finished);
    const act = option ? card : { kind: "reply", card: card.card, text: words };
    const receipt = await rig.run(act)();
    expect(receipt).toMatchObject({ status: "delivered" });
    expect(await rig.run(act)()).toEqual(receipt);
    expect(rig.shown()).toMatchObject({ uri, focused: true, draft: "still typing", messages: [option ? "B" : words], clipboard: "keep" });
    rig.untouched();
  });
}

linux("a thread reference hides its ID; Copy proves the signed decision and its exact parent, not the visible title", async () => {
  const rig = phone(true);
  const uri = "app://localhost/cowork/" + target;
  rig.view({ uri, focused: true, draft: "unfinished", clipboard: "keep" });
  rig.log(start("asking"), decision, finished);
  const body = "Decision: Which?\nAnswer: " + words + "\nCard: ";
  const act = { kind: "reply", card: card.card, text: body + card.card };
  const receipt = await rig.run(act)();
  expect(receipt).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(await rig.run(act)()).toEqual(receipt);
  const thread = "cmsg_space" + target.slice(6).replaceAll("-", "") + "000000000000";
  expect(rig.shown()).toMatchObject({ uri, draft: "unfinished", messages: [body + thread + "/" + card.card], clipboard: "keep" });
  rig.untouched();
});

linux("a displayed decision title with the wrong parent is never sent", async () => {
  const rig = phone(true);
  const uri = "app://localhost/cowork/" + target;
  rig.view({ uri, focused: true, draft: "unfinished", parent: "cmsg_other" });
  rig.log(start("asking"), decision, finished);
  const text = "Decision: Which?\nAnswer: " + words + "\nCard: " + card.card;
  const next = rig.run({ kind: "reply", card: card.card, text });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("reference") });
  rig.log({ ...message, message: { content: text } }, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().messages).toBeUndefined();
  expect(rig.shown()).toMatchObject({ uri, draft: "unfinished" });
  rig.untouched();
});

linux("a running chat can finish while hidden; the original signed request wakes it without another send", async () => {
  const rig = phone(true);
  rig.log(start("busy"), decision);
  const next = rig.run(card);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("open in Desktop") });
  rig.log(finished);
  expect(await next()).toMatchObject({ status: "delivered" });
  expect(rig.shown().messages).toEqual(["B"]);
  rig.untouched();
});

linux("an expiring keyboard loan after Paste submits the verified answer once, without leaving it in the box", async () => {
  const rig = phone(true);
  rig.view({ page: "other", focused: true, interrupt: "guard", clipboard: "saved" });
  rig.log(start("asking"), decision, finished);
  const act = { kind: "reply", card: card.card, text: words };
  const receipt = await rig.run(act)();
  expect(receipt).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(await rig.run(act)()).toEqual(receipt);
  expect(rig.shown()).toMatchObject({ messages: [words], draft: "", clipboard: "saved" });
  rig.untouched();
});

linux("Enter followed by a new draft as the loan expires never sends or clears the new draft", async () => {
  const rig = phone(true);
  rig.view({ page: "target", focused: true, interrupt: "next-draft", clipboard: "saved" });
  const receipt = await rig.run()();
  expect(receipt).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(await rig.run()()).toEqual(receipt);
  expect(rig.shown()).toMatchObject({ messages: [words], draft: "next draft", clipboard: "saved" });
  rig.untouched();
});

linux("a resting phone reply preserves a draft and reconciles Enter during the paste", async () => {
  const rig = phone(true);
  rig.view({ page: "target", draft: "private draft", focused: true });
  const next = rig.run();
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("draft") });
  expect(rig.shown().draft).toBe("private draft");
  rig.view({ page: "target", focused: true, interrupt: "enter" });
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().messages).toEqual([words]);
  rig.untouched();
});

linux("Send now can stop the exact hidden turn, leaving the other chat's draft and the clipboard alone", async () => {
  const rig = phone(true);
  const uri = "app://localhost/cowork/other";
  rig.view({ uri, draft: "other draft", clipboard: "other clipboard" });
  rig.log(start("working"));
  const press = { kind: "stop", turn: "working" };
  const delivered = await rig.run(press, undefined, ["--now"])();
  expect(delivered).toMatchObject({ status: "delivered", ownerVerified: true });
  expect(await rig.run(press, undefined, ["--now"])()).toEqual(delivered);
  expect(rig.shown().stopped).toEqual(["working"]);
  expect(rig.shown().drafts[uri]).toBe("other draft");
  expect(rig.shown().clipboard).toBe("other clipboard");
  rig.untouched();
});

linux("a queued Stop cannot reach a replacement turn or answer a new question", async () => {
  const rig = phone(true);
  rig.log(start("working"), { type: "result" }, start("next"), question);
  const press = { kind: "stop", turn: "working" };
  expect(await rig.run(press, undefined, ["--now"])()).toMatchObject({ status: "gone" });
  expect(rig.shown().stopped).toBeUndefined();
  rig.untouched();
});

linux("a bridge which owns steering can release the same ID to the window without a second handoff", async () => {
  const rig = phone(true);
  rig.view({ page: "target", draft: "", editable: true });
  rig.log(start("working"));
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => Response.json({ target, id, delivery: "handed" }),
  });
  clean.push(() => server.stop(true));
  expect(await rig.run(undefined, server.port, ["--window-only"])()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().submitted).toBe(words);
  rig.untouched();
});

linux("only --now skips the pause before a signed phone action", () => {
  const rig = phone();
  const look = (pause: string, idle: number) => {
    rig.view({ page: "target", idle });
    const command = Bun.spawnSync([process.execPath, join(import.meta.dir, "test/desktop.js"), "-m",
      join(import.meta.dir, "composer.js"), "123", target, "look", id, "0", pause], {
      env: { HOME: rig.root, WAYLAND_DISPLAY: "private" },
      stdin: Buffer.from(JSON.stringify({ at: "app://localhost/cowork/" + target })),
    });
    expect(command.stderr.toString()).toBe("");
    return command.exitCode;
  };
  // GJS reports 15 (wait) or 10 (the requested page is here) to the launcher.
  expect(look("own", 150)).toBe(15);
  expect(look("own", 500)).toBe(10);
  expect(look("now", 150)).toBe(10);
  rig.untouched();
});

linux("the signed service can take a reply behind another window; only the chat audit confirms delivery", async () => {
  const rig = phone();
  rig.view({ page: "other", draft: "keep this" });
  rig.log(start("first"));
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.headers.get("authorization") !== "Bearer local-fixture") return new Response(null, { status: 401 });
      const path = new URL(req.url).pathname;
      if (req.method === "POST" && path === "/api/desktop/steer") {
        const signed = await req.json() as { text: string; signature: string; id: string; target: string };
        const payload = JSON.stringify(["splice-cowork/v1", signed.target, signed.id, signed.text]);
        if (signed.text !== words || signed.target !== target || signed.id !== id ||
            !verify(null, Buffer.from(payload), rig.publicKey, Buffer.from(signed.signature, "base64"))) return new Response(null, { status: 403 });
        return Response.json({ id, target, delivery: "handed" });
      }
      if (req.method === "GET" && path === "/api/desktop/steer/" + id) return Response.json({ id, target, delivery: "entered" });
      return new Response(null, { status: 404 });
    },
  });
  clean.push(() => server.stop(true));
  const next = rig.run(undefined, server.port);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("Splice has") });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply", ownerVerified: true });
  expect(rig.shown().draft).toBe("keep this");
  rig.untouched();
});

linux("an inactive service queues behind a draft, then delivers the same signed words without changing windows", async () => {
  const rig = phone();
  rig.log(start("first"));
  rig.view({ page: "target", editable: true, draft: "unfinished" });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => Response.json({ target, id, delivery: "not_active" }),
  });
  clean.push(() => server.stop(true));
  const next = rig.run(undefined, server.port);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("draft") });
  expect(rig.shown().draft).toBe("unfinished");
  rig.view({ page: "target", editable: true });
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().submitted).toBe(words);
  rig.untouched();
});

linux("an uncertain handoff never falls through to an otherwise available composer", async () => {
  const rig = phone();
  rig.log(start("first"));
  rig.view({ page: "target", editable: true });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => Response.json({ target, id, delivery: "unknown" }),
  });
  clean.push(() => server.stop(true));
  const next = rig.run(undefined, server.port);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().inserted).toBeUndefined();
  rig.untouched();
});

linux("a request closed while waiting is gone without pressing its replacement", async () => {
  const rig = phone();
  rig.log(start("working"), question);
  const next = rig.run({ kind: "question", request: "q", answers: [{ question: "Which?", options: ["A", "B"], chosen: [0], many: false }] });
  expect(await next()).toMatchObject({ status: "waiting" });
  rig.log(answer, { ...question, uuid: "other" });
  rig.view({ page: "target" });
  expect(await next()).toMatchObject({ status: "gone" });
  expect(rig.shown().choice).toBeUndefined();
  rig.untouched();
});

linux("a prompt that Desktop allowed itself or took back is not pressed, nor is the one that took its place", () => {
  const rig = phone();
  const act = { kind: "question", request: "q", answers: [{ question: "Which?", options: ["A", "B"], chosen: [0], many: false }] };
  const press = (...later: object[]) => {
    rig.view({ page: "target" });
    writeFileSync(rig.audit, "");
    rig.log(start("working"), { type: "assistant", message: { content: [{ type: "tool_use", id: "call", name: question.tool_name }] } }, question);
    const from = statSync(rig.audit).size;
    rig.log(...later);
    const command = Bun.spawnSync([process.execPath, join(import.meta.dir, "test/desktop.js"), "-m",
      join(import.meta.dir, "composer.js"), "123", target, "press", id, "0", "background"], {
      env: { HOME: rig.root, WAYLAND_DISPLAY: "private" },
      stdin: Buffer.from(JSON.stringify({ at: "app://localhost/cowork/" + target, act, log: { path: rig.audit, from } })),
    });
    expect(command.stderr.toString()).toBe("");
    return { status: command.exitCode, choice: rig.shown().choice };
  };
  const other = { ...question, uuid: "other" };
  // 0 (pressed) or 13 (it is over).
  expect(press()).toEqual({ status: 0, choice: "A" });
  expect(press({ type: "system", subtype: "permission_auto_approved", uuid: "q" }, other)).toEqual({ status: 13, choice: undefined });
  expect(press({ type: "user", message: { content: [{ type: "tool_result", tool_use_id: "call" }] } }, other)).toEqual({ status: 13, choice: undefined });
  rig.untouched();
});

for (const [labels, pressed] of [
  [["Yes", "No"], "No"],
  [["Yes Recommended It ships today", "No It waits"], "No It waits"],
  [["A Yes", "B No"], "B No"],
] as const) {
  linux(`the signed option is pressed where Desktop names the options ${labels.join(" / ")}, and not among others`, async () => {
    const rig = phone();
    rig.log(start("working"), question);
    rig.view({ page: "target", labels: ["Yes", "Not now"] });
    const next = rig.run({ kind: "question", request: "q", answers: [{ question: "Which?", options: ["Yes (Recommended)", "No"], chosen: [1], many: false }] });
    expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("matching control") });
    expect(rig.shown().choice).toBeUndefined();
    rig.view({ page: "target", labels });
    expect(await next()).toMatchObject({ status: "delivered" });
    expect(rig.shown().choice).toBe(pressed);
    rig.untouched();
  });
}

const closing = (message_id: string, said: string) => ({ type: "assistant", message: { content: [
  { type: "text", text: said }, { type: "tool_use", name: "mcp__session_info__close_decision", input: { message_id } },
] } });
const answering = (cardId: string) => ({ type: "user", message: { content: "The user answered your decision card " + cardId + " in the app by pressing option A" } });

linux("a decision card is over once that card is closed or answered, not when the chat closes or answers another", async () => {
  const open = phone(true);
  open.log(start("asking"), decision, closing("cmsg_abc", "It is covered by " + card.card), answering(card.card + "5"), finished);
  expect(await open.run(card)()).toMatchObject({ status: "delivered" });
  expect(open.shown().messages).toEqual(["B"]);
  for (const end of [closing(card.card, "Done"), answering(card.card)]) {
    const over = phone(true);
    over.log(start("asking"), decision, end, finished);
    expect(await over.run(card)()).toMatchObject({ status: "gone" });
    expect(over.shown().messages).toBeUndefined();
  }
});

linux("a card's press is confirmed by its own option, not by one whose label only begins the same", async () => {
  const rig = phone(true);
  rig.view({ page: "target", focused: true, logged: "BC" });
  rig.log(start("asking"), decision, finished);
  const next = rig.run(card)();
  while (!readFileSync(rig.audit, "utf8").includes('Chose \\"BC')) await Bun.sleep(20);
  expect(await Promise.race([next, Bun.sleep(700)])).toBeUndefined();
  rig.log({ type: "user", message: { content: 'Chose "B" on the decision card asking "Which?"' } });
  expect(await next).toMatchObject({ status: "delivered" });
});

linux("failed restore: wait off-page, then press only the visible requested option; Enter stays in the editor", async () => {
  const rig = phone();
  rig.log(start("working"), question);
  rig.view({ page: "other", restore: "failed", draft: "draft in another chat" });
  const next = rig.run({ kind: "question", request: "q", answers: [{ question: "Which?", options: ["A", "B"], chosen: [1], many: false }] });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("open in Desktop") });
  expect(rig.shown().draft).toBe("draft in another chat");
  rig.view({ page: "target", restore: "failed", draft: "leave this" });
  expect(await next()).toMatchObject({ status: "delivered" });
  expect(rig.shown()).toMatchObject({ draft: "leave this", choice: "B", editor: "Enter" });
  rig.untouched();
});

linux("a signed answer never overwrites a draft, even --now; the same answer runs once the box is free", async () => {
  const rig = phone();
  rig.log(start("working"), question);
  rig.view({ page: "target", draft: "not mine" });
  const next = rig.run({ kind: "reply", request: "q", text: words });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("draft") });
  expect(rig.shown().draft).toBe("not mine");
  rig.view({ page: "target", editable: false });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("background text") });
  rig.view({ page: "target", editable: true });
  expect(await next()).toMatchObject({ status: "delivered" });
  expect(rig.shown()).toMatchObject({ submitted: words, editor: "Enter" });
  rig.untouched();
});

linux("hard timeout after insertion never clears a concurrent edit or resends on a delayed audit", async () => {
  const rig = phone();
  rig.log(start("working"), question);
  rig.view({ page: "target", editable: true, interrupt: "timeout" });
  const next = rig.run({ kind: "reply", request: "q", text: words });
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(answer);
  expect(await next()).toMatchObject({ status: "delivered" });
  expect(rig.shown()).toMatchObject({ draft: "later edit", editor: "Enter" });
  expect(rig.shown().submitted).toBeUndefined();
  rig.untouched();
});

linux("Enter clearing the box before Send reconciles the original reply, not a second paste", async () => {
  const rig = phone();
  rig.log(start("working"));
  rig.view({ page: "target", editable: true, interrupt: "enter" });
  const next = rig.run();
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().draft).toBe("");
  expect(rig.shown().submitted).toBeUndefined();
  rig.untouched();
});

linux("verbose GJS diagnostics cannot overflow the child pipe or obscure the action result", async () => {
  const rig = phone(true);
  rig.view({ page: "target", noisy: true, focused: true });
  rig.log(start("busy"));
  const result = await rig.run({ kind: "stop", turn: "busy" }, undefined, ["--now"], "noisy-action")();
  expect(result).toMatchObject({ status: "delivered" });
  expect(rig.shown().stopped).toEqual(["busy"]);
});

for (const page of ["target", "other"]) {
  linux(`Send now, ${page} window focused: a turn started during the window wait, then the same message lands once`, async () => {
    const rig = phone(true);
    const flags = ["--now", "--window-only"];
    rig.view({ page, focused: true, clipboard: "keep", draft: page === "target" ? "" : "other words" });
    rig.log(start("thread-update"));
    // A signed window delivery does not have authority to interrupt an arbitrary turn.
    // Give the exact blocker back to the signer before waiting on focus or touching the box.
    expect(await rig.run(undefined, undefined, flags)()).toMatchObject({ status: "busy", turn: "thread-update" });
    expect(rig.shown().submitted).toBeUndefined();
    expect(await rig.run({ kind: "stop", turn: "thread-update" }, undefined, ["--now"], "stop-thread")()).toMatchObject({ status: "delivered" });
    const sent = await rig.run(undefined, undefined, flags)();
    expect(sent).toMatchObject({ status: "delivered", uuid: "reply" });
    expect(await rig.run(undefined, undefined, flags)()).toEqual(sent);
    expect(rig.shown()).toMatchObject({ stopped: ["thread-update"], messages: [words], clipboard: "keep" });
    rig.untouched();
  });
}

for (const fault of [409, 503]) {
  linux(`a signed send keeps the same owner and words across HTTP ${fault} without a window copy`, async () => {
    const rig = phone();
    rig.log(start("first"));
    rig.view({ page: "target", editable: true });
    writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
    const attempts: string[] = [];
    const server = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        if (req.method === "GET") return Response.json({ id, target, delivery: "entered" });
        attempts.push(await req.text());
        if (attempts.length === 1) {
          const reason = fault === 409 ? { status: "ambiguous", id, target, gateway: true } : { error: "starting" };
          return Response.json(reason, { status: fault });
        }
        return Response.json({ id, target, delivery: "handed" });
      },
    });
    clean.push(() => server.stop(true));
    const next = rig.run(undefined, server.port);
    expect(await next()).toMatchObject({ id, status: "waiting" });
    expect(await next()).toMatchObject({ id, status: "waiting", reason: expect.stringContaining("Splice has") });
    expect(attempts).toHaveLength(2);
    expect(attempts[1]).toBe(attempts[0]);
    expect(JSON.parse(attempts[0]!)).toMatchObject({ id, target, text: words });
    rig.log(message, start("reply"));
    expect(await next()).toMatchObject({ id, status: "delivered", uuid: "reply" });
    expect(rig.shown().inserted).toBeUndefined();
    rig.untouched();
  });
}

linux("the gateway receives signed multiline input before any composer normalization", async () => {
  const rig = phone();
  rig.log(start("first"));
  rig.view({ page: "target", editable: true });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const exact = "  first\r\n    second  \n";
  const attempts: string[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method === "GET") return Response.json({ id, target, delivery: "entered" });
      attempts.push((await req.json() as { text: string }).text);
      return Response.json({ id, target, delivery: "handed" });
    },
  });
  clean.push(() => server.stop(true));
  const next = rig.run(undefined, server.port, ["--now"], id, exact);
  expect(await next()).toMatchObject({ id, status: "waiting", reason: expect.stringContaining("Splice has") });
  expect(attempts).toEqual([exact]);
  rig.log({ ...message, message: { content: exact } }, start("reply"));
  expect(await next()).toMatchObject({ id, status: "delivered", uuid: "reply" });
  rig.untouched();
});

linux("a conflicting steering ID stays blocked when the same bridge retries in an idle chat", async () => {
  const rig = phone(true);
  rig.log(start("working"));
  rig.view({ page: "target", focused: true, editable: true, clipboard: "keep" });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => Response.json({ error: "Check this ID’s receipt." }, { status: 409 }),
  });
  clean.push(() => server.stop(true));
  const send = () => rig.run(undefined, server.port, ["--now"])();
  await expect(send()).rejects.toThrow(/ID/);
  rig.log(finished);
  await expect(send()).rejects.toThrow(/ID/);
  expect(rig.shown().submitted).toBeUndefined();
  expect(rig.shown().messages).toBeUndefined();
  rig.untouched();
});

function retryingPhone(fault: number, duringRejection = false) {
  const rig = phone();
  rig.log(start("working"));
  rig.view({ page: "target", editable: true });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const attempts: string[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method === "GET") return Response.json({ id, target, delivery: "entered" });
      attempts.push(await req.text());
      if (attempts.length === 1) {
        if (duringRejection) rig.log({ ...message, uuid: "independent" }, start("independent"));
        const reason = fault === 409 ? { status: "ambiguous", id, target, gateway: true } : { error: "starting" };
        return Response.json(reason, { status: fault });
      }
      return Response.json({ id, target, delivery: "handed" });
    },
  });
  clean.push(() => server.stop(true));
  return { rig, server, attempts };
}

for (const fault of [409, 503]) {
  linux(`a bridge restart after HTTP ${fault} resumes the same unaccepted signed attempt`, async () => {
    const { rig, server, attempts } = retryingPhone(fault);
    const first = rig.run(undefined, server.port);
    expect(await first()).toMatchObject({ id, status: "waiting" });
    await first.crash();
    // The same words were independently sent during downtime. They cannot acknowledge a rejected POST.
    rig.log({ ...message, uuid: "independent" }, start("independent"));
    const resumed = rig.run(undefined, server.port);
    expect(await resumed()).toMatchObject({ id, status: "waiting", reason: expect.stringContaining("Splice has") });
    expect(attempts).toHaveLength(2);
    expect(attempts[1]).toBe(attempts[0]);
    rig.log(message, start("reply"));
    expect(await resumed()).toMatchObject({ id, status: "delivered", uuid: "reply" });
    expect(rig.shown().inserted).toBeUndefined();
    rig.untouched();
  });
}

linux("matching words during an ambiguous POST cannot acknowledge an unaccepted phone message", async () => {
  const { rig, server, attempts } = retryingPhone(409, true);
  const next = rig.run(undefined, server.port);
  expect(await next()).toMatchObject({ id, status: "waiting" });
  expect(await next()).toMatchObject({ id, status: "waiting", reason: expect.stringContaining("Splice has") });
  expect(attempts).toHaveLength(2);
  expect(attempts[1]).toBe(attempts[0]);
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ id, status: "delivered", uuid: "reply" });
  expect(rig.shown().inserted).toBeUndefined();
  rig.untouched();
});

for (const gatewayTurn of ["turn-a", undefined]) {
  linux(`signed gateway ${gatewayTurn ? "v3" : "v2"} promotes the same ID across bridge restarts`, async () => {
    const rig = phone();
    // A gateway waiting for a tool can outlive Desktop's last visible command.
    rig.log(start("first"), finished);
    writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
    const text = "  keep\r\n  these words  ";
    const priorities: string[] = [];
    const server = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      async fetch(req) {
        const body = await req.json() as Record<string, string>;
        const payload = [gatewayTurn ? "splice-cowork/v3" : "splice-cowork/v2", target, "cli", id, text, body.priority];
        if (gatewayTurn) payload.push(gatewayTurn);
        if (body.gatewayTurn !== gatewayTurn || body.session !== "cli" || body.id !== id || body.target !== target ||
            body.text !== text || !verify(null, Buffer.from(JSON.stringify(payload)), rig.publicKey,
              Buffer.from(body.gatewaySignature ?? "", "base64"))) return new Response(null, { status: 403 });
        priorities.push(body.priority!);
        const entered = priorities.length === 3;
        return Response.json({ target, id, gateway: true, delivery: entered ? "entered" : "handed",
          effect: entered ? "claimed" : body.priority });
      },
    });
    clean.push(() => server.stop(true));
    const send = (priority: string) => rig.run(undefined, server.port, priority === "now" ? ["--now"] : [],
      id, text, { priority, gatewayTurn })();
    expect(await send("next")).toMatchObject({ id, gateway: true, delivery: "handed", effect: "next" });
    expect(await send("now")).toMatchObject({ id, gateway: true, delivery: "handed", effect: "now" });
    expect(await send("now")).toMatchObject({ id, gateway: true, delivery: "entered" });
    expect(priorities).toEqual(["next", "now", "now"]);
    expect(rig.shown().inserted).toBeUndefined();
    rig.untouched();
  });
}

linux("an altered gateway priority never becomes an ordinary window send", async () => {
  const rig = phone(true);
  rig.view({ page: "target", editable: true, focused: true, clipboard: "keep" });
  await expect(rig.run(undefined, undefined, ["--now"], id, words,
    { priority: "now", gatewayTurn: "turn-a", tamper: true })()).rejects.toThrow(/signature/i);
  expect(rig.shown().submitted).toBeUndefined();
  rig.untouched();
});

for (const restart of [false, true]) {
  linux(`handed message recovers a confirmed miss after ${restart ? "bridge restart" : "status outage"}`, async () => {
    const rig = phone();
    rig.log(start("first"));
    rig.view({ page: "target", editable: true });
    writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
    const requests: string[] = [];
    const server = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch(req) {
        requests.push(req.method);
        if (req.method === "POST") return Response.json({ target, id, delivery: "handed" });
        if (requests.length === 2) {
          if (!restart) rig.log({ ...message, uuid: "independent" }, start("independent"));
          return new Response(null, { status: 503 });
        }
        return Response.json({ target, id, delivery: "missed" });
      },
    });
    clean.push(() => server.stop(true));
    let next = rig.run(undefined, server.port);
    expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("Splice has") });
    if (restart) {
      await next.crash();
      rig.log({ ...message, uuid: "independent" }, start("independent"));
      next = rig.run(undefined, server.port);
    }
    const recovering = await next();
    expect(recovering.status).toBe("waiting");
    expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
    expect(requests).toEqual(["POST", "GET", "GET"]);
    expect(rig.shown().submitted).toBe(words);
    rig.untouched();
  });
}

linux("a signed retry preserves a question opened while the service was starting", async () => {
  const { rig, server, attempts } = retryingPhone(503);
  const next = rig.run(undefined, server.port);
  expect(await next()).toMatchObject({ status: "waiting" });
  rig.log(question);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("prompt") });
  expect(attempts).toHaveLength(1);
  rig.log(answer);
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("Splice has") });
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(attempts).toEqual([attempts[0]!, attempts[0]!]);
  rig.untouched();
});

linux("a proven gateway non-entry releases only the separately signed window attempt", async () => {
  const rig = phone(true);
  rig.view({ page: "target", editable: true, focused: true, clipboard: "keep" });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: req => req.method === "POST"
      ? Response.json({ target, id, delivery: "not_active" })
      : new Response(null, { status: 404 }),
  });
  clean.push(() => server.stop(true));
  const offer = rig.run(undefined, server.port, ["--now"], id, words, { priority: "now", gatewayTurn: "old" });
  expect(await offer()).toMatchObject({ id, delivery: "not_active" });
  expect(rig.shown().submitted).toBeUndefined();
  const window = () => rig.run(undefined, server.port, ["--window-only", "--now"])();
  expect(await window()).toMatchObject({ id, status: "delivered", uuid: "reply" });
  expect(await window()).toMatchObject({ id, status: "delivered", uuid: "reply" });
  expect(rig.shown().messages).toEqual([words]);
  rig.untouched();
});

linux("a conflicting gateway attempt cannot inherit the other payload's receipt", async () => {
  const rig = phone();
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: req => req.method === "POST"
      ? Response.json({ error: "Check the original ID" }, { status: 409 })
      : Response.json({ target, id, delivery: "entered", gateway: true }),
  });
  clean.push(() => server.stop(true));
  const offer = rig.run(undefined, server.port, ["--now"], id, words, { priority: "now", gatewayTurn: "old" });
  await expect(offer()).rejects.toThrow(/ID/);
  await expect(rig.run(undefined, server.port)()).rejects.toThrow(/ID/);
  expect(rig.shown().inserted).toBeUndefined();
  rig.untouched();
});

linux("a late miss cannot erase a newer composer claim at the same audit position", async () => {
  const rig = phone();
  rig.log(start("first"));
  rig.view({ page: "target", editable: true, interrupt: "enter" });
  writeFileSync(join(rig.root, "mgmt-key"), "local-fixture");
  const reading = Promise.withResolvers<void>();
  const stale = Promise.withResolvers<void>();
  let reads = 0;
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method === "POST") return Response.json({ target, id, delivery: "handed" });
      if (++reads === 1) {
        reading.resolve();
        await stale.promise;
      }
      return Response.json({ target, id, delivery: "missed" });
    },
  });
  clean.push(() => { stale.resolve(); server.stop(true); });
  const first = rig.run(undefined, server.port);
  expect(await first()).toMatchObject({ status: "waiting", reason: expect.stringContaining("Splice has") });
  await reading.promise;
  const second = rig.run(undefined, server.port);
  expect(await second()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  expect(rig.shown().inserted).toBe(words);
  // Desktop took Enter, but its log hasn't advanced. The first receipt reader is now obsolete.
  stale.resolve();
  expect(await first()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(message, start("reply"));
  expect(await second()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(await first()).toMatchObject({ status: "delivered", uuid: "reply" });
  rig.untouched();
});
