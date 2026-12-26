// Starting a session: `splice launch claude` as a person or an agent types it, the packaged program run as a command.
// What it starts is what is compared, as the programs it starts were given it: seatd, and Splice's own launcher.
import { afterAll, beforeEach, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { journeyJar } from "../src/matrix/journey-results.ts";

interface Started {
  readonly program: string;
  readonly args: string[];
  readonly cwd: string;
  readonly head: string | null;
}

const root = realpathSync(mkdtempSync(join(tmpdir(), "splice-start-")));
const home = join(root, "home");
const work = join(root, "my-project");
const bin = join(home, ".local/bin");
const launcher = join(home, ".local/share/splice/splice-launch");
const starts = join(root, "starts.jsonl");
const java = realpathSync(Bun.which("java") ?? "java");
const TEST_MS = 60_000;

/** What the daemon says of peers and of the logins that are open; each test sets what its story needs. */
let sendsBeforeItListens = 0;
let sent: { by: string; to: string; text: string }[] = [];
let availability: object | undefined;
const daemon = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  async fetch(request) {
    const { pathname } = new URL(request.url);
    if (pathname === "/api/peers") return Response.json({ peers: [] });
    if (pathname === "/api/accounts/availability" && availability) return Response.json(availability);
    if (pathname !== "/api/peers/self/send") return new Response("not found", { status: 404 });
    if (sendsBeforeItListens-- > 0) return Response.json({ error: "unknown peer" }, { status: 404 });
    sent.push({ by: request.headers.get("authorization") ?? "", ...((await request.json()) as { to: string; text: string }) });
    return Response.json({ msgId: "msg-1" });
  },
});

afterAll(() => {
  daemon.stop(true);
  rmSync(root, { recursive: true });
});

/** A program that writes down how it was started, prints [says], and ends with [code]. */
function program(path: string, says = "", code = 0): void {
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, `#!${process.execPath}
require("node:fs").appendFileSync(${JSON.stringify(starts)}, JSON.stringify({ program: ${JSON.stringify(path)}, args: process.argv.slice(2), cwd: process.cwd(), head: process.env.SPLICE_HEAD ?? null }) + "\\n");
${code === 0 ? "process.stdout" : "process.stderr"}.write(${JSON.stringify(says)});
process.exitCode = ${code};
`);
  chmodSync(path, 0o755);
}

const seatd = join(bin, "seatd");
const installSeatd = (says = JSON.stringify({ ok: true, command: "start", result: { pid: 5511 } }), code = 0): void => {
  program(seatd, says, code);
  program(join(bin, "seatd-pipe"));
};

beforeEach(() => {
  rmSync(home, { recursive: true, force: true });
  rmSync(starts, { force: true });
  mkdirSync(work, { recursive: true });
  mkdirSync(join(home, "state"), { recursive: true });
  writeFileSync(join(home, "state/mgmt-key"), "manager", { mode: 0o600 });
  writeFileSync(join(home, "peer.key"), "my-own-key", { mode: 0o600 });
  writeFileSync(join(home, "splice.toml"), `[daemon]\ncontrol_port = ${daemon.port}\n[launch.profiles.work]\nmodel = "claude-codex--gpt"\n`);
  program(launcher);
  [sendsBeforeItListens, sent, availability] = [0, [], undefined];
});

async function launch(args: string[], env: Record<string, string> = {}): Promise<{ code: number; out: string; err: string; started: Started[] }> {
  const child = Bun.spawn([java, "-XX:TieredStopAtLevel=1", `-Duser.home=${home}`, "-jar", journeyJar(join(layout().buildRoot, "app/build/libs/app-all.jar")), "launch", "claude", ...args], {
    cwd: work,
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    env: {
      HOME: home, PATH: `${bin}:/usr/bin:/bin`, SPLICE_SYSTEM_ROOT: join(root, "nothing"), SPLICE_STATE_DIR: join(home, "state"), SPLICE_CONFIG: join(home, "splice.toml"), ...env,
    },
  });
  const [out, err, code] = await Promise.all([new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited]);
  const started = existsSync(starts) ? readFileSync(starts, "utf8").trim().split("\n").map((line) => JSON.parse(line) as Started) : [];
  return { code, out, err, started };
}

test("a person starts a session to run on its own, with what it should do", async () => {
  installSeatd();
  symlinkSync(launcher, join(bin, "claude"));
  const { code, out, started } = await launch(["--name", "builder-1", "--model", "gpt", "--detach", "--brief", "- add; feature 'X'", "--json"]);
  expect(started).toEqual([{ program: seatd, args: expect.any(Array), cwd: work, head: null }]);
  const { args } = started[0]!;
  expect(args.slice(0, 8)).toEqual(["start", "builder-1", "--provider", "claude", "--work-dir", work, "--model", "gpt"]);
  expect(args).toContain("SPLICE_HEAD=claude-splice");
  expect(args.slice(args.indexOf("--"))).toEqual(["--", "--", "- add; feature 'X'"]);
  expect(JSON.parse(out)).toMatchObject({ ok: true, seat: "builder-1", pid: 5511, briefSent: true, briefChannel: "prompt" });
  expect(code).toBe(0);
}, TEST_MS);

test("an agent's words reach the session it started, as that agent's, once the session listens", async () => {
  installSeatd();
  sendsBeforeItListens = 2;
  const { code, out, started } = await launch(["--name", "worker-2", "--detach", "--brief", "review it", "--json"], { SPLICE_PEER_KEY_FILE: join(home, "peer.key") });
  expect(sent).toEqual([{ by: "Bearer my-own-key", to: "worker-2", text: "review it" }]);
  expect(started).toHaveLength(1);
  expect(started[0]!.args).not.toContain("review it");
  expect(JSON.parse(out)).toMatchObject({ ok: true, briefSent: true, briefChannel: "peer", briefMsgId: "msg-1" });
  expect(code).toBe(0);
}, TEST_MS);

test("where the person's own claude is not Splice's, theirs is left alone and the profile and model still apply", async () => {
  installSeatd("");
  program(join(bin, "claude"));
  const { code, started } = await launch(["--profile", "work", "--model", "m1", "-p", "hi"]);
  expect(started.map((it) => it.program)).toEqual([seatd]);
  const { args } = started[0]!;
  expect(args[args.indexOf("--provider") + 1]).toBe(launcher);
  expect(args).toContain("--attach");
  expect(args).toContain("SPLICE_LAUNCH_PROFILE=work");
  expect(args.slice(args.indexOf("--") + 1)).toEqual(["--profile", "work", "--model", "m1", "-p", "hi"]);
  expect(code).toBe(0);
}, TEST_MS);

for (const [what, flags, hasSeatd] of [["asked to run here", ["--direct"], true], ["with no seatd", [], false]] as const) {
  test(`${what}, the session runs in this terminal with every argument, and its exit code is the answer`, async () => {
    if (hasSeatd) installSeatd();
    program(launcher, "", 3);
    const { code, started } = await launch([...flags, "-p", "hi there", "--output-format", "text"]);
    expect(started).toEqual([{ program: launcher, args: ["-p", "hi there", "--output-format", "text"], cwd: work, head: "claude-splice" }]);
    expect(code).toBe(3);
  }, TEST_MS);
}

test("seatd says why it could not start, and so does the command", async () => {
  installSeatd("no room for another session", 4);
  const { code, err } = await launch(["--name", "s1", "--detach"]);
  expect(err).toContain("no room for another session");
  expect(code).toBe(4);
}, TEST_MS);

test("a spent login is said with what works instead, and starts anyway unless told not to", async () => {
  installSeatd();
  const reason = "0 of 6 logins open";
  availability = {
    version: 1, default_model: "claude-opus-5-5", available_models: ["claude-codex--gpt"],
    providers: [
      { provider: "claude", status: "exhausted", open_accounts: 0, total_accounts: 6, ready_models: [], held_models: [], earliest_reset_epoch_seconds: 4_102_444_800, reason, accounts: [] },
      { provider: "codex", status: "available", open_accounts: 1, total_accounts: 1, ready_models: ["claude-codex--gpt"], held_models: [], earliest_reset_epoch_seconds: null, reason: "", accounts: [] },
    ],
    unavailable_providers: [{ provider: "claude", status: "exhausted", earliest_reset_epoch_seconds: 4_102_444_800, reason }],
  };
  const told = await launch(["--name", "w2", "--detach", "--json", "--fail-if-exhausted"]);
  expect(told.started).toEqual([]);
  expect(JSON.parse(told.out)).toMatchObject({ ok: false, availableModels: ["claude-codex--gpt"] });
  expect(told.code).toBe(1);

  const anyway = await launch(["--name", "w1", "--detach", "--json"]);
  expect(anyway.err).toMatch(/0 of 6 logins open.*claude-codex--gpt/);
  expect(anyway.started).toHaveLength(1);
  expect(JSON.parse(anyway.out)).toMatchObject({ ok: true, seat: "w1" });
  expect(anyway.code).toBe(0);
}, TEST_MS);
