// A sleeping Project thread with Desktop closed: the command itself, started as the bridge starts it, with a seatd
// that keeps its seats in a folder and a launcher that writes the thread's transcript as Claude Code does. Nothing of
// the window's may be touched: each of those tools fails and leaves a mark.
import { afterEach, expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { generateKeyPairSync, sign } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { text } from "node:stream/consumers";

const linux = test.skipIf(process.platform !== "linux");
const clean: (() => void)[] = [];
afterEach(() => { while (clean.length) clean.pop()!(); });

const local = "12345678-0000-4000-8000-000000000000";
const target = "local_" + local;
const cli = "0a1b2c3d-1111-4222-8333-444455556666";
const words = "  Count the harbor boats\n second line  ";

// seatd as this command uses it: one program to a seat name, listed while it runs.
const SEATD = `#!/bin/sh
seats="$HOME/seats"; mkdir -p "$seats"
case "$1" in
  list)
    rows=""
    for f in "$seats"/*.pid; do
      [ -e "$f" ] || continue
      if kill -0 "$(cat "$f")" 2>/dev/null; then name=$(basename "$f" .pid); rows="$rows\${rows:+,}{\\"seat\\":\\"$name\\"}"; fi
    done
    echo "{\\"ok\\":true,\\"command\\":\\"list\\",\\"result\\":{\\"seats\\":[$rows]}}" ;;
  spawn) exec "@bun@" "$HOME/spawn.ts" ;;
  *) echo '{"ok":false,"error":"UNKNOWN"}'; exit 2 ;;
esac
`;
const SPAWN = `
import { spawn } from "node:child_process";
import { appendFileSync, existsSync, openSync, readFileSync, writeFileSync } from "node:fs";
const home = process.env.HOME;
const request = JSON.parse(await Bun.stdin.text());
appendFileSync(home + "/spawned.jsonl", JSON.stringify(request) + "\\n");
const pid = home + "/seats/" + request.seat + ".pid";
let running = false;
try { running = existsSync(pid) && (process.kill(Number(readFileSync(pid, "utf8")), 0), true); } catch {}
if (running) {
  console.log(JSON.stringify({ ok: false, command: "spawn", error: "SPAWN_FAILED", reason: "seat already spawned: " + request.seat }));
  process.exit(4);
}
const log = openSync(request.outputLog, "a");
const child = spawn(request.provider, request.extraArgs, { cwd: request.workDir, env: request.env, detached: true, stdio: ["ignore", log, log] });
child.unref();
writeFileSync(pid, String(child.pid));
console.log(JSON.stringify({ ok: true, command: "spawn", result: { seat: request.seat, pid: child.pid } }));
`;
// Claude Code on Splice's launcher, as far as this command can see it: it reads one message, writes it to the
// session's transcript under the message's own id, answers, and ends.
const LAUNCHER = `
import { appendFileSync, existsSync } from "node:fs";
const args = process.argv.slice(2);
const session = args[args.indexOf("--resume") + 1];
const file = process.env.CLAUDE_CONFIG_DIR + "/projects/" + process.env.CLAUDE_CODE_PROJECT_DIR_NAME + "/" + session + ".jsonl";
const line = (await Bun.stdin.text()).split("\\n")[0];
if (existsSync(process.env.HOME + "/fail-start")) { console.error("Not signed in. Run /login."); process.exit(1); }
const message = JSON.parse(line);
while (existsSync(process.env.HOME + "/hold")) await Bun.sleep(20);
appendFileSync(file, JSON.stringify({ type: "user", uuid: message.uuid, sessionId: session, message: message.message }) + "\\n");
await Bun.sleep(Number(process.env.TURN_MS ?? 0));
appendFileSync(file, JSON.stringify({ type: "assistant", sessionId: session, message: { content: [{ type: "text", text: "Four boats." }] } }) + "\\n");
console.log(JSON.stringify({ type: "result" }));
`;

function thread(record: object = {}, project: object = {}) {
  const root = mkdtempSync(join(tmpdir(), "cowork-seat-"));
  clean.push(() => rmSync(root, { recursive: true }));
  const profile = join(root, "claude-splice", "Claude-3p");
  const chats = join(profile, "local-agent-mode-sessions", "account", "org");
  const dir = join(chats, local.slice(0, 8));
  const state = join(profile, "splice-wake");
  const work = join(root, "work");
  for (const folder of [join(dir, "host-cwd"), join(dir, ".claude", "projects", "session"), state, work, join(root, "bin")]) mkdirSync(folder, { recursive: true });
  const transcript = join(dir, ".claude", "projects", "session", cli + ".jsonl");
  const earlier = JSON.stringify({ type: "user", uuid: "earlier", sessionId: cli, message: { role: "user", content: "Count the harbor lights" } }) + "\n";
  writeFileSync(transcript, earlier);
  writeFileSync(join(dir, "audit.jsonl"), "");
  writeFileSync(join(chats, "spaces.json"), JSON.stringify({ spaces: [
    { id: "space", name: "Harbor", description: "Tide tables.", instructions: "Answer briefly.", ...project },
    { id: "other", name: "Other", instructions: "Never say this." },
  ] }));
  writeFileSync(join(chats, target + ".json"), JSON.stringify({
    sessionId: target, cliSessionId: cli, spaceId: "space", hostLoopMode: true, isArchived: false, mainChatSessionId: "local_main",
    model: "claude-harbor--mock-chat", effortOverride: "high", permissionMode: "acceptEdits", userSelectedFolders: [work, join(root, "gone")],
    // What Desktop wrote when the chat last ran: the project's instructions have changed since.
    systemPromptRendererAppends: ["<project_instructions>\nAnswer at length.\n</project_instructions>"],
    ...record,
  }));
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(state, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  const bin = join(root, "bin");
  for (const tool of ["sh", "cat", "flock", "kill", "basename", "mkdir", "rm"]) symlinkSync(Bun.which(tool)!, join(bin, tool));
  // Whatever could open a window, move the keyboard or read the clipboard fails and says so.
  for (const tool of ["systemd-run", "gjs", "busctl", "xclip", "xprintidle", "wl-copy", "wl-paste"]) {
    writeFileSync(join(bin, tool), '#!/bin/sh\necho "$0 $*" >> "$HOME/desktop-called"\nexit 1\n', { mode: 0o700 });
  }
  // A seat gets the environment this command names for it and no more, so the stand-ins name their own runtime.
  writeFileSync(join(bin, "seatd"), SEATD.replace("@bun@", process.execPath), { mode: 0o700 });
  writeFileSync(join(root, "spawn.ts"), SPAWN);
  writeFileSync(join(root, "launcher.ts"), LAUNCHER);
  writeFileSync(join(bin, "claude-splice"), `#!/bin/sh\nexec "${process.execPath}" "$HOME/launcher.ts" "$@"\n`, { mode: 0o700 });
  const env = { HOME: root, PATH: bin, XDG_CONFIG_HOME: root, SPLICE_STATE_DIR: join(root, "state") };
  // As the bridge sends: it owns the signed handoff itself, and asks for the seat.
  const send = (id: string, body = words, flags = ["--window-only", "--seat"]) => {
    const version = flags.includes("--window-only") ? "splice-cowork/window/v1" : "splice-cowork/v1";
    const signature = sign(null, Buffer.from(JSON.stringify([version, target, id, body])), privateKey).toString("base64");
    const child = spawn(process.execPath, [join(import.meta.dir, "main.ts"), "bridge", target, "--id=" + id, ...flags], { env });
    clean.push(() => { if (child.exitCode === null) child.kill("SIGKILL"); });
    child.stdin.end(JSON.stringify({ text: body, signature }));
    const ended = new Promise<number | null>(resolve => child.once("close", resolve));
    const said = text(child.stdout).then(out => out.trim().split("\n").filter(Boolean).map(line => JSON.parse(line)));
    return { child, said, error: text(child.stderr), ended };
  };
  const rows = () => readFileSync(transcript, "utf8").trim().split("\n").map(line => JSON.parse(line));
  const spawned = () => existsSync(join(root, "spawned.jsonl")) ? readFileSync(join(root, "spawned.jsonl"), "utf8").trim().split("\n").map(line => JSON.parse(line)) : [];
  const untouched = () => expect(existsSync(join(root, "desktop-called")) ? readFileSync(join(root, "desktop-called"), "utf8") : "").toBe("");
  return { root, dir, work, state, chats, transcript, send, rows, spawned, untouched };
}

linux("Desktop closed: a sleeping Project thread takes the message in its own session and folders, and answers", async () => {
  const rig = thread();
  const first = rig.send("phone-1");
  const said = await first.said;
  expect(await first.ended).toBe(0);
  const done = said.at(-1);
  expect(done).toMatchObject({ session: target, id: "phone-1", status: "delivered", ownerVerified: true });
  expect(done.in).toBe("transcript");
  expect(said.slice(0, -1).every(row => row.status === "waiting")).toBe(true);
  // His words as he wrote them, once, under the id the receipt names, after what the thread held before.
  const rows = rig.rows();
  expect(rows.map(row => row.uuid ?? row.type)).toEqual(["earlier", done.uuid, "assistant"]);
  expect(rows[1].message).toEqual({ role: "user", content: words });
  expect(rows.every(row => row.sessionId === cli)).toBe(true);
  expect(rows[2].message.content[0].text).toBe("Four boats.");
  // One seat, named after the chat, in the chat's own folder and Claude folder, as Desktop last ran it.
  const [start] = rig.spawned();
  expect(rig.spawned()).toHaveLength(1);
  expect(start).toMatchObject({ seat: "project-" + local, workDir: join(rig.dir, "host-cwd") });
  expect(start.env).toMatchObject({ CLAUDE_CONFIG_DIR: join(rig.dir, ".claude"), CLAUDE_CODE_PROJECT_DIR_NAME: "session", HOME: rig.root });
  const options = start.extraArgs.slice(3);
  const value = (name: string) => options[options.indexOf(name) + 1];
  expect([value("--resume"), value("--model"), value("--effort"), value("--permission-mode"), value("--add-dir")])
    .toEqual([cli, "claude-harbor--mock-chat", "high", "acceptEdits", rig.work]);
  expect(options.filter((option: string) => option === "--add-dir")).toHaveLength(1);
  // The project's instructions as they are now, and no other project's.
  expect(value("--append-system-prompt")).toStartWith(
    '<project_instructions>\nThis conversation is a thread of the project "Harbor". Tide tables.\n\n' +
    "The person's instructions for this project:\n\nAnswer briefly.\n</project_instructions>\n\n");
  expect(value("--append-system-prompt")).not.toMatch(/Answer at length|Never say this/);
  expect(value("--system-prompt-snapshot")).toBe("off");
  // Nothing of it is left for another program to read, and no window, keyboard or clipboard was touched.
  expect(readdirSync(rig.state).filter(name => name.endsWith(".in"))).toEqual([]);
  rig.untouched();
  // Asked again, the same request answers its receipt and starts nothing.
  const again = rig.send("phone-1");
  expect((await again.said).at(-1)).toEqual(done);
  expect(rig.spawned()).toHaveLength(1);
  expect(rig.rows()).toHaveLength(3);
});

linux("a second message waits for the thread's turn to end, then goes in after it: never two writers", async () => {
  const rig = thread();
  writeFileSync(join(rig.root, "hold"), "");
  const first = rig.send("phone-1", "one");
  while (rig.spawned().length < 1) await Bun.sleep(20);
  const second = rig.send("phone-2", "two");
  // Long enough for the second to start a program of its own, if it would.
  await Bun.sleep(1500);
  expect(rig.spawned().map(row => row.seat)).toEqual(["project-" + local]);
  rmSync(join(rig.root, "hold"));
  const [a, b] = [(await first.said).at(-1), (await second.said).at(-1)];
  expect([a.status, b.status]).toEqual(["delivered", "delivered"]);
  expect(rig.rows().filter(row => row.type === "user").map(row => row.message.content)).toEqual(["Count the harbor lights", "one", "two"]);
  expect(rig.spawned()).toHaveLength(2);
  rig.untouched();
});

linux("a bridge that dies while the thread works leaves one message: the same request reads its receipt", async () => {
  const rig = thread();
  writeFileSync(join(rig.root, "hold"), "");
  const first = rig.send("phone-1");
  while (rig.spawned().length < 1) await Bun.sleep(20);
  first.child.kill("SIGKILL");
  await first.ended;
  const again = rig.send("phone-1");
  await Bun.sleep(600);
  rmSync(join(rig.root, "hold"));
  expect((await again.said).at(-1)).toMatchObject({ status: "delivered" });
  expect(rig.spawned()).toHaveLength(1);
  expect(rig.rows().filter(row => row.type === "user")).toHaveLength(2);
  rig.untouched();
});

linux("a start that takes no message says what the program said, and the same request can start it again", async () => {
  const rig = thread();
  writeFileSync(join(rig.root, "fail-start"), "");
  const failed = rig.send("phone-1");
  expect(await failed.ended).toBe(1);
  expect(await failed.error).toContain("Not signed in. Run /login.");
  expect(rig.rows()).toHaveLength(1);
  rmSync(join(rig.root, "fail-start"));
  const again = rig.send("phone-1");
  expect((await again.said).at(-1)).toMatchObject({ status: "delivered" });
  expect(rig.rows().filter(row => row.type === "user").map(row => row.message.content)).toEqual(["Count the harbor lights", words]);
  rig.untouched();
});

linux("what Desktop's log left open when it closed holds nothing back, and a prompt's answer is never started here", async () => {
  const rig = thread();
  // A turn and a permission request that were open when Desktop went away.
  writeFileSync(join(rig.dir, "audit.jsonl"), [
    { type: "command_lifecycle", state: "started", command_uuid: "cut-off" },
    { type: "system", subtype: "permission_request", uuid: "asked", tool_name: "Bash", tool_input: { command: "ls" } },
  ].map(row => JSON.stringify(row) + "\n").join(""));
  expect((await rig.send("phone-1").said).at(-1)).toMatchObject({ status: "delivered" });
  expect(rig.rows().filter(row => row.type === "user").map(row => row.message.content)).toEqual(["Count the harbor lights", words]);
  rig.untouched();
});

linux("without --seat nothing starts: the message waits for Desktop as it always did", async () => {
  const rig = thread();
  const waiting = rig.send("phone-1", words, ["--window-only"]);
  const first = await new Promise<string>(resolve => waiting.child.stdout.once("data", chunk => resolve(String(chunk))));
  expect(JSON.parse(first.split("\n")[0]!)).toMatchObject({ status: "waiting", reason: expect.stringContaining("Waiting for Desktop to run") });
  expect(rig.spawned()).toEqual([]);
  expect(rig.rows()).toHaveLength(1);
  rig.untouched();
});

linux("a thread set to skip every permission asks before each call here: a seat never starts one that way", async () => {
  const rig = thread({ permissionMode: "bypassPermissions" });
  expect((await rig.send("phone-1").said).at(-1)).toMatchObject({ status: "delivered" });
  const options = rig.spawned()[0].extraArgs;
  expect(options[options.indexOf("--permission-mode") + 1]).toBe("default");
  expect(options.join(" ")).not.toMatch(/skip-permissions|bypass/);
});

for (const [why, record, project, reason] of [
  ["a Gemini thread", { model: "claude-antigravity--gem-4-carbon" }, {}, "runs on Gemini"],
  ["a thread with no conversation here", { cliSessionId: "ffffffff-1111-4222-8333-444455556666" }, {}, "has no conversation on this computer"],
  ["a chat Desktop runs in no host loop", { hostLoopMode: false }, {}, "is no Project thread"],
  ["a thread of an archived project", {}, { archivedAt: 1 }, "project is archived or gone"],
] as const) {
  linux(`${why} is not started: the message waits for Desktop and says why`, async () => {
    const rig = thread(record, project);
    const waiting = rig.send("phone-1");
    const first = await new Promise<string>(resolve => waiting.child.stdout.once("data", chunk => resolve(String(chunk))));
    expect(JSON.parse(first.split("\n")[0]!)).toMatchObject({ status: "waiting", reason: expect.stringContaining(reason) });
    expect(rig.spawned()).toEqual([]);
    expect(rig.rows()).toHaveLength(1);
    rig.untouched();
  });
}

linux("a thread whose own program still runs is never given a second one", async () => {
  const rig = thread();
  // Claude Code's registration of a live process on this session: this test's own, by its start time.
  const registry = join(rig.dir, ".claude", "sessions");
  mkdirSync(registry);
  const procStart = readFileSync("/proc/self/stat", "utf8").split(") ").at(-1)!.split(" ")[19];
  writeFileSync(join(registry, process.pid + ".json"), JSON.stringify({ pid: process.pid, sessionId: cli, procStart }));
  const waiting = rig.send("phone-1");
  const first = await new Promise<string>(resolve => waiting.child.stdout.once("data", chunk => resolve(String(chunk))));
  expect(JSON.parse(first.split("\n")[0]!)).toMatchObject({ status: "waiting", reason: expect.stringContaining("a program of this thread runs outside a seat") });
  expect(rig.spawned()).toEqual([]);
  rig.untouched();
});

linux("the command says it can start a sleeping Project thread", async () => {
  const child = spawn(process.execPath, [join(import.meta.dir, "main.ts"), "features"]);
  expect(JSON.parse(await text(child.stdout)).features).toContain("project-seat");
});
