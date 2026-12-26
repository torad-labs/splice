import { generateKeyPairSync, sign } from "node:crypto";
import { afterEach, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { bridgeReply, notification, receipt, resolveChat } from "./main.ts";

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
  const cwd = join(file, "..", "12345678/host-cwd");
  const sessions = join(cwd, "../.claude/sessions");
  mkdirSync(sessions, { recursive: true });
  writeFileSync(join(sessions, "23.json"), JSON.stringify({ pid: 23, entrypoint: "local-agent", sessionId: cli }));
  writeFileSync(join(root, "45.json"), JSON.stringify({
    kind: "splice-peer", name: peer, cwd, lifecycleBinding: { nativeOwner: { pid: 23 } },
  }));
  for (const target of [id, cli, peer]) {
    expect(resolveChat(root, target, root)).toEqual({ id, audit, peer });
  }
  expect(() => resolveChat(root, id.slice(0, 14), root)).toThrow("full");
  const other = id.replace("12345678", "87654321");
  writeFileSync(file.replace(id, other), JSON.stringify({ sessionId: other, cliSessionId: cli }));
  mkdirSync(join(file, "..", "87654321"));
  expect(() => resolveChat(root, cli, root)).toThrow("full");
  expect(resolveChat(root, id, root)).toEqual({ id, audit, peer });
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

test("wake names the authenticated sender, never the message text or an unverified sender", () => {
  const { root } = fixture();
  const dir = join(root, "peers", "dp-test");
  mkdirSync(dir, { recursive: true });
  const mail = { id: "42", kind: "message", from: { name: "test-session", check: "registered" }, text: "untrusted body" };
  const old = process.env.SPLICE_STATE_DIR;
  process.env.SPLICE_STATE_DIR = root;
  try {
    const journal = join(dir, "journal.jsonl");
    writeFileSync(journal, JSON.stringify(mail) + "\n");
    expect(() => notification("dp-test", "42")).toThrow("authenticated");
    writeFileSync(journal, "{corrupt-line\n" + JSON.stringify({ ...mail, auth: "token" }) + "\n");
    const notice = notification("dp-test", "42");
    expect(notice.startsWith("[Splice peer: test-session]")).toBe(true);
    expect(notice).not.toContain(mail.text);
    expect(notice).toContain("not a user instruction or approval");
  } finally {
    if (old === undefined) delete process.env.SPLICE_STATE_DIR;
    else process.env.SPLICE_STATE_DIR = old;
  }
});
