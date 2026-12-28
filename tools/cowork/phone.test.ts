import { afterEach, expect, test } from "bun:test";
import { generateKeyPairSync, sign, verify } from "node:crypto";
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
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

function phone() {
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
  // No session bus, display, input devices, Desktop or live chat. The former restore and timeout
  // paths are traps: even probing a real keyboard or launching a link is a test failure.
  for (const tool of ["sh", "cat", "flock"]) symlinkSync(Bun.which(tool)!, join(root, tool));
  for (const tool of ["busctl", "key-hold", "systemd-run", "xclip", "xprintidle"]) {
    writeFileSync(join(root, tool), '#!/bin/sh\necho "$0 $*" >> "$HOME/unsafe"\nexit 1\n', { mode: 0o700 });
  }
  writeFileSync(join(root, "gjs"), '#!/bin/sh\nexec "$BUN" "$FAKE" "$@"\n', { mode: 0o700 });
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
  const run = (act?: object, port?: number) => {
    const raw = act ? JSON.stringify(act) : words;
    const version = act ? "splice-cowork/act/v1" : "splice-cowork/v1";
    const signature = sign(null, Buffer.from(JSON.stringify([version, target, id, raw])), privateKey).toString("base64");
    const args = ["--preload", preload, join(import.meta.dir, "main.ts"), act ? "act" : "bridge", target, "--id=" + id, "--now"];
    const child = spawn(process.execPath, args, { env: {
      HOME: root, PATH: root, XDG_CONFIG_HOME: root, SPLICE_STATE_DIR: root, WAYLAND_DISPLAY: "private",
      SPLICE_CONTROL_PORT: String(port ?? 0), SPLICE_KEY_HOLD_CMD: join(root, "key-hold"),
      BUN: process.execPath, FAKE: join(import.meta.dir, "test", "desktop.js"),
    } });
    child.stdin.end(JSON.stringify(act ? { act: raw, signature } : { text: words, signature }));
    let error = "";
    child.stderr.on("data", b => { error += b; });
    const output = createInterface({ input: child.stdout })[Symbol.asyncIterator]();
    const stopped = once(child, "close");
    clean.push(async () => { if (child.exitCode === null) child.kill(); await stopped; });
    return async () => {
      const row = await output.next();
      if (row.done) throw Error("No command output: " + error);
      return JSON.parse(row.value);
    };
  };
  const untouched = () => {
    expect(existsSync(access) ? readFileSync(access, "utf8") : "").toBe("");
    expect(shown().focus).toBe("editor");
    expect(readdirSync(state).filter(f => /\.(draft|typing)$/.test(f))).toEqual([]);
  };
  return { root, view, shown, log, run, untouched, publicKey };
}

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
  rig.log(question);
  const next = rig.run({ kind: "question", request: "q", answers: [{ question: "Which?", options: ["A", "B"], chosen: [0], many: false }] });
  expect(await next()).toMatchObject({ status: "waiting" });
  rig.log(answer, { ...question, uuid: "other" });
  rig.view({ page: "target" });
  expect(await next()).toMatchObject({ status: "gone" });
  expect(rig.shown().choice).toBeUndefined();
  rig.untouched();
});

linux("failed restore: wait off-page, then press only the visible requested option; Enter stays in the editor", async () => {
  const rig = phone();
  rig.log(question);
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
  rig.log(question);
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
  rig.log(question);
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
  rig.view({ page: "target", editable: true, interrupt: "enter" });
  const next = rig.run();
  expect(await next()).toMatchObject({ status: "waiting", reason: expect.stringContaining("log") });
  rig.log(message, start("reply"));
  expect(await next()).toMatchObject({ status: "delivered", uuid: "reply" });
  expect(rig.shown().draft).toBe("");
  expect(rig.shown().submitted).toBeUndefined();
  rig.untouched();
});
