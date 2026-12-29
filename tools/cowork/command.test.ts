// The command at rest on GNOME Wayland, without the lender extension. Its helpers are stand-ins that say what the real
// ones do; no display, clipboard, device, bus or Desktop is touched.
import { afterEach, expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { generateKeyPairSync, sign } from "node:crypto";
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { text } from "node:stream/consumers";

const linux = test.skipIf(process.platform !== "linux");
const clean: (() => void)[] = [];
afterEach(() => { while (clean.length) clean.pop()!(); });

const target = "local_12345678-0000-0000-0000-000000000000";
const words = "Ship it";
const sent = [{ type: "user", uuid: "u1", message: { content: words } }, { type: "command_lifecycle", state: "started", command_uuid: "u1" }]
  .map(row => JSON.stringify(row) + "\n").join("");

const CLIPBOARD = "while read -r line; do echo ok; done";
const HOLD = "echo grabbed; read -r line; echo released";

function rest() {
  const root = mkdtempSync(join(tmpdir(), "cowork-rest-"));
  clean.push(() => rmSync(root, { recursive: true }));
  const profile = join(root, "claude-splice", "Claude-3p");
  const chats = join(profile, "local-agent-mode-sessions", "account", "org");
  const state = join(profile, "splice-wake");
  mkdirSync(join(chats, "12345678"), { recursive: true });
  mkdirSync(state);
  writeFileSync(join(chats, target + ".json"), JSON.stringify({ sessionId: target, cliSessionId: "cli", spaceId: "space" }));
  writeFileSync(join(chats, "12345678", "audit.jsonl"), "");
  symlinkSync("fixture-" + process.pid, join(profile, "SingletonLock"));
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  writeFileSync(join(state, "torad-code.pub"), publicKey.export({ type: "spki", format: "pem" }));
  for (const tool of ["sh", "cat", "flock", "rm"]) symlinkSync(Bun.which(tool)!, join(root, tool));
  const tool = (name: string, script: string) => writeFileSync(join(root, name), "#!/bin/sh\n" + script + "\n", { mode: 0o700 });
  writeFileSync(join(root, "sent"), sent);
  tool("busctl", "exit 1");
  tool("systemd-run", "exit 0");
  const hold = (held: string) => tool("key-hold", `if [ "$1" = check ]; then echo ok; else ${held}; fi`);
  hold(HOLD);
  const clipboard = (serve: string) => tool("gjs", `
    script=\${2##*/}; shift 2
    echo "$script $*" >> "$HOME/calls"
    case "$script" in
      composer.js) cat > "$HOME/given"; if [ "$3" = submit ]; then cat "$HOME/sent" >> '${join(chats, "12345678", "audit.jsonl")}'; fi ;;
      clipboard.js) ${serve} ;;
      remote-keyboard.js) case "$1" in
        check) echo elsewhere ;;
        active) echo 0 ;;
        lend) echo "lent 1"; read -r line; echo "returned 2" ;;
        *) echo "returned 2" ;;
      esac ;;
    esac`);
  clipboard(CLIPBOARD);
  const preload = join(root, "identity.ts");
  writeFileSync(preload, `import fs from "node:fs";
    import { mock } from "bun:test";
    const real = fs.realpathSync;
    mock.module("node:fs", () => ({ ...fs, realpathSync: path =>
      path === "/usr/lib/claude-desktop/claude-desktop" ? real(process.execPath) : real(path) }));`);
  const signature = sign(null, Buffer.from(JSON.stringify(["splice-cowork/v1", target, "42", words])), privateKey).toString("base64");
  const run = async (...options: string[]) => {
    const child = spawn(process.execPath, ["--preload", preload, join(import.meta.dir, "main.ts"), "bridge", target, "--id=42", ...options], {
      env: { HOME: root, PATH: root, XDG_CONFIG_HOME: root, SPLICE_STATE_DIR: root, WAYLAND_DISPLAY: "private", SPLICE_KEY_HOLD_CMD: join(root, "key-hold") },
    });
    clean.push(() => void child.kill("SIGKILL"));
    child.stdin.end(JSON.stringify({ text: words, signature }));
    const ended = new Promise<number | null>(done => child.once("exit", done));
    const [said, error, status] = await Promise.all([text(child.stdout), text(child.stderr), ended]);
    return { said: said.split("\n").filter(Boolean).map(row => JSON.parse(row)), error, status };
  };
  const calls = () => readFileSync(join(root, "calls"), "utf8").split("\n");
  /** What a request leaves beside the key and the lock: its claim, and the mark of words that stand unsent. */
  const claims = () => readdirSync(state).filter(name => name !== "torad-code.pub" && name !== "composer.lock");
  return { tool, hold, clipboard, run, calls, claims };
}
const delivered = { status: 0, said: [{ status: "delivered", uuid: "u1" }] };

linux("a key holder that can't be started does not keep the reply back", async () => {
  const rig = rest();
  rig.tool("key-hold", 'echo ok; rm "$0"');
  expect(await rig.run()).toMatchObject(delivered);
});

linux("a keyboard helper that can't be started ends the request with a reason and no words marked as unsent", async () => {
  const rig = rest();
  // The second hold is the one around the paste.
  rig.hold(`if [ -e "$HOME/held" ]; then rm "$HOME/gjs"; fi; : > "$HOME/held"; ${HOLD}`);
  const ended = await rig.run();
  expect(ended).toMatchObject({ status: 1, said: [], error: expect.stringContaining("Desktop takes words only while its window has the keyboard") });
  expect(rig.claims().filter(name => name.endsWith(".typing"))).toEqual([]);
});

linux("a clipboard helper that dies still leaves the keyboard given back and the window free for the next request", async () => {
  const rig = rest();
  rig.clipboard('while read -r line; do case "$line" in *back*) exit ;; esac; echo ok; done');
  expect(await rig.run()).toMatchObject({ status: 1, error: expect.stringContaining("Could not use the clipboard") });
  expect(rig.calls().filter(call => call.startsWith("remote-keyboard.js restore"))).toHaveLength(1);
  // It was sent before that: the same ID finds it.
  expect(await rig.run()).toMatchObject(delivered);
});

linux("a link that Desktop had no room for is asked for again, and the reply goes once", async () => {
  const rig = rest();
  rig.tool("systemd-run", 'if [ -e "$HOME/asked" ]; then exit 0; fi; : > "$HOME/asked"; exit 1');
  const { said, status } = await rig.run();
  expect(status).toBe(0);
  expect(said).toMatchObject([{ status: "waiting", reason: expect.stringContaining("link") }, { status: "delivered", uuid: "u1" }]);
  expect(rig.calls().filter(call => call.includes(" submit "))).toHaveLength(1);
});

linux("keys that could not be typed back are said, and the reply still goes", async () => {
  const rig = rest();
  rig.hold(HOLD.replace("released", "incomplete"));
  expect(await rig.run()).toMatchObject({ ...delivered, error: expect.stringContaining("could not be typed back") });
});

linux("a copy that can't be read stops the paste before it begins, and the same ID goes once it may be discarded", async () => {
  const rig = rest();
  rig.clipboard('while read -r line; do case "$1 $line" in " "*text*) echo unread ;; *) echo ok ;; esac; done');
  expect(await rig.run()).toMatchObject({ status: 1, said: [], error: expect.stringContaining("--replace-clipboard") });
  expect(rig.claims()).toEqual([]);
  expect(rig.calls().filter(call => call.includes(" paste-piece "))).toEqual([]);
  expect(await rig.run("--replace-clipboard")).toMatchObject(delivered);
}, 20_000);
