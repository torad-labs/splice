import { expect, setDefaultTimeout, test } from "bun:test";
import { createHash } from "node:crypto";
import {
  chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, unlinkSync, writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { historyReply } from "./upgrade_064.ts";
import { upgradeReceipt, verifyUpgradeReceipt } from "./upgrade_064_receipt.ts";

// Most cases start the harness commands themselves, one process each.
setDefaultTimeout(60_000);

test("a historical artifact needs exactly one matching checksum on BSD and GNU hosts", () => {
  const dir = mkdtempSync(join(tmpdir(), "prior release "));
  try {
    const asset = "splice-linux-amd64.jar";
    writeFileSync(join(dir, asset), "published bytes");
    const digest = createHash("sha256").update("published bytes").digest("hex");
    const check = (manifest: string) => {
      writeFileSync(join(dir, "sha256sums.txt"), manifest);
      return Bun.spawnSync(["bash", "-euo", "pipefail", "-c",
        'source "$1"; verify_asset "$2" "$3"', "test", join(import.meta.dir, "release-assets.sh"), dir, asset],
        { stderr: "pipe" }).exitCode;
    };
    expect(check(`${digest}  ${asset}\n`)).toBe(0);
    expect(check(`${digest.toUpperCase()} *${asset}\n`)).toBe(0);
    for (const invalid of [
      `${digest}  splice.jar`, `${digest}  ${asset}\n${digest} *${asset}`,
      `${digest}  ${asset} extra`, `${"f".repeat(64)}  ${asset}`, `broken  ${asset}`,
    ]) expect(check(invalid)).not.toBe(0);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

const user = (text: string) => ({ role: "user", content: text });
const assistant = (text: string) => ({ role: "assistant", phase: "final_answer", content: text });
const first = user("Create the rehearsal record.");
const other = user("Create the unrelated record.");
const follow = user("Read the rehearsal record.");
const reply = historyReply();
const primary = reply({ input: [first] })!;
const unrelated = reply({ input: [other] })!;

test("wrong history, leaked marker, echoed prompt and a repeated session ID are not continuity", () => {
  for (const input of [
    [other, assistant(unrelated), follow],
    [first, assistant(primary), other, assistant(unrelated), follow],
    [first, user(primary), follow],
    [assistant(primary), first, follow],
    [first, follow, assistant(primary), assistant("later reply")],
    [assistant("an unrelated answer"), follow],
    [user("Read the rehearsal record. " + primary)],
    [first, assistant(primary), user("Read the rehearsal record. " + primary)],
    [user("Some other conversation."), follow],
    [user("<note>not a note alone</note> and more"), follow],
  ]) {
    expect(reply({ input })).not.toBe("H6A_RECALLED");
    expect(reply({ input })).not.toBe("H6A_EMPTY");
  }
  expect(reply({ input: [follow], instructions: primary, session_id: "old" })).toBe("H6A_INVALID");
  expect(reply({ input: [follow], session_id: "old" })).toBe("H6A_EMPTY");
  expect(reply({ input: [user("<system-reminder>\ntoday\n</system-reminder>"), follow] })).toBe("H6A_EMPTY");
});

const prior = {
  version: "0.7.2", jarAsset: "splice-linux-amd64.jar", jarSha256: "a".repeat(64),
  shimSha256: "b".repeat(64), installerSha256: "c".repeat(64),
};
const candidate = { ...prior, version: "0.7.3", jarSha256: "d".repeat(64), buildFingerprint: "e".repeat(64) };
const baseline = { ...prior, manifestSha256: "1".repeat(64) };
const expected = { prior: baseline, candidate, testedClaudeCodeVersion: "2.1.323" };
const raw = {
  kind: "splice-upgrade-064-e2e", verdict: "PASS", at: "2026-12-01T00:00:00+00:00",
  claudeCodeVersion: "2.1.323", testedClaudeCodeVersion: "2.1.323",
  steps: [
    "Claude Code version matches the splice tested pin",
    "H6a: published daemon serves all five heads on its own jar and shim",
    "H6a: seed the original session", "H6a: seed an unrelated session",
    "H6a: candidate is serving again after the second CLI handover",
    "H6a: resumed transcript grows and upstream recalls only its prior turn",
    "H6a: identical fresh prompt reaches upstream without history",
  ].map(step => ({ step, verdict: "PASS", seconds: 1, detail: "private fixture output" })),
};

test("the modern receipt reports exact files and observations, not raw shell output", () => {
  const result = upgradeReceipt(raw, baseline, candidate, 0);
  expect(result).toMatchObject({ caseId: "H6a", variant: "published-upgrade", prior, candidate, verdict: "PASS" });
  expect(JSON.stringify(result)).not.toContain("private fixture output");
  verifyUpgradeReceipt(result, expected);
  const staged = { jar: candidate.jarSha256, launcher: candidate.shimSha256, installer: candidate.installerSha256 };
  verifyUpgradeReceipt(result, expected, staged);
  expect(() => verifyUpgradeReceipt(result, expected, { ...staged, jar: prior.jarSha256 })).toThrow();
  expect(() => verifyUpgradeReceipt(result, expected, { ...staged, previousManifest: "2".repeat(64) })).toThrow();
  for (const invalid of [
    { variant: "supervisor" }, { kind: "splice-upgrade-e2e" }, { verdict: "FAIL" },
    { prior: { ...baseline, version: "0.7.1" } }, { prior: { ...baseline, manifestSha256: "3".repeat(64) } },
    { candidate: { ...candidate, jarSha256: prior.jarSha256 } },
    { candidate: { ...candidate, shimSha256: "f".repeat(64) } }, { claudeCodeVersion: "unknown" },
    { steps: result.steps.slice(0, -1) }, { steps: [...result.steps, result.steps.at(-1)] },
    { steps: result.steps.toReversed() },
  ]) expect(() => verifyUpgradeReceipt({ ...result, ...invalid }, expected)).toThrow();
});

test("a failure, recut or prerelease cannot certify migration, even with all other steps green", () => {
  expect(upgradeReceipt(raw, baseline, candidate, 1).verdict).toBe("FAIL");
  for (const bad of [
    { ...baseline, version: candidate.version }, { ...baseline, version: "0.7.2-beta" },
    { ...baseline, version: "0.7.10" }, { ...baseline, jarSha256: candidate.jarSha256 },
  ]) {
    const result = upgradeReceipt(raw, bad, candidate, 0);
    expect(() => verifyUpgradeReceipt(result, { ...expected, prior: bad })).toThrow();
  }
  const steps = raw.steps.map((step, i) => i === 3 ? { ...step, verdict: "FAIL" } : step);
  expect(() => verifyUpgradeReceipt(upgradeReceipt({ ...raw, steps }, baseline, candidate, 0), expected)).toThrow();
});

function sandbox(run: (dir: string) => void | Promise<void>): () => Promise<void> {
  return async () => {
    const dir = mkdtempSync(join(tmpdir(), "docker-harness-"));
    try {
      await run(dir);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  };
}

type Ran = { code: number; out: string };
async function ran(command: string[], options: { stdin?: string; env?: Record<string, string> } = {}): Promise<Ran> {
  const proc = Bun.spawn(command, {
    stdin: new Blob([options.stdin ?? ""]), stdout: "pipe", stderr: "pipe", env: { ...process.env, ...options.env },
  });
  const [out, err, code] = await Promise.all([proc.stdout.text(), proc.stderr.text(), proc.exited]);
  return { code, out: out + err };
}
const script = (name: string) => (args: string[], stdin?: string) => ran(["bun", join(import.meta.dir, name), ...args], { stdin });
const lib = script("lib.ts");
const topology = script("topology_checks.ts");
const upgrade = script("upgrade_064.ts");
const file = (path: string, value: unknown) => writeFileSync(path, typeof value === "string" ? value : JSON.stringify(value));

test("a launch that puts a key where it does not belong is refused, and no key is printed", sandbox(async (home) => {
  const keys = { mgmt: "mgmt-key-value-1", terminal: "terminal-key-value-2", turn: "turn-key-value-3" };
  const outsider = "some-other-bearer";
  const cfg = join(home, ".claude-claudex");
  const header = join(home, "turn-auth-header");
  mkdirSync(join(cfg, "commands"), { recursive: true });
  file(join(cfg, ".claude.json"), {});
  file(join(cfg, "commands", "login.md"), "login");
  file(join(home, "mgmt-key"), keys.mgmt);
  file(join(home, "terminal-key"), keys.terminal);
  const contract = async (change: { env?: Record<string, string | undefined>; hook?: string; bearer?: string; statusLine?: string } = {}) => {
    file(header, `Authorization: Bearer ${change.bearer ?? keys.turn}\n`);
    chmodSync(header, 0o600);
    file(join(cfg, "settings.json"), {
      statusLine: { command: change.statusLine ?? `curl -sS -H '@${header}' --data-binary @- 'http://127.0.0.1:3096/statusline/claudex'` },
      hooks: { UserPromptSubmit: [{ hooks: [{ command: change.hook ?? "splice-login-hook claudex" }] }] },
    });
    file(join(home, "recipe.json"), { unset: ["ANTHROPIC_API_KEY"], env: {
      ANTHROPIC_BASE_URL: "http://127.0.0.1:3096/door", CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "1",
      ANTHROPIC_MODEL: "pinned", CLAUDE_CODE_MAX_CONTEXT_TOKENS: "272000", ANTHROPIC_AUTH_TOKEN: keys.terminal,
      CLAUDE_CONFIG_DIR: cfg, ...change.env,
    } });
    const result = await lib(["head-contract", "claudex", "pinned", "272000", "rows", home, join(home, "recipe.json"), "3096", join(home, "mgmt-key")]);
    for (const key of [...Object.values(keys), outsider]) expect(result.out).not.toContain(key);
    return result;
  };
  expect(await contract()).toMatchObject({ code: 0 });
  for (const [change, why] of [
    [{ hook: `splice-login-hook; curl -H 'Authorization: Bearer ${keys.turn}'` }, "a key is written into settings.json"],
    [{ statusLine: `curl -sS -H 'Authorization: Bearer ${outsider}'` }, "a key is inline in the status line command"],
    [{ env: { ANTHROPIC_MODEL: keys.terminal } }, "ANTHROPIC_MODEL is [redacted]"],
    [{ env: { CLAUDE_CONFIG_DIR: undefined } }, "CLAUDE_CONFIG_DIR is undefined"],
    [{ bearer: keys.terminal }, "the header file must carry the turn key"],
    [{ bearer: keys.mgmt }, "the header file must carry the turn key"],
  ] as const) {
    const result = await contract(change);
    expect(result.out).toContain(why);
    expect(result.code).toBe(1);
  }
}));

test("the evidence verbs refuse absent, partial and unrelated evidence", sandbox(async (dir) => {
  const health = (value: object) => lib(["health-ready", "3"], JSON.stringify(value)).then((r) => r.code);
  expect(await health({ ok: true, heads: 3, readyHeads: 3, failedHeads: 0 })).toBe(0);
  for (const bad of [
    { ok: true, failedHeads: 0 }, { ok: true, heads: 0, readyHeads: 0, failedHeads: 0 },
    { ok: true, heads: 2, readyHeads: 2, failedHeads: 0 }, { ok: true, heads: 3, readyHeads: 2, failedHeads: 0 },
  ]) expect(await health(bad)).toBe(1);

  const log = join(dir, "subs.jsonl");
  const seen = async (rows: object[]) => {
    file(log, rows.map((row) => JSON.stringify({ path: "/kimi/v1/messages", ...row }) + "\n").join(""));
    return (await lib(["subs-seen", log, "1", "/kimi/v1/messages", "x_api_key=current", "identity=complete"])).code;
  };
  const good = { status: 200, x_api_key: "current", identity: "complete" };
  expect(await seen([{}, good])).toBe(0);
  expect(await seen([good])).toBe(1);
  expect(await seen([{}, { ...good, status: 401 }])).toBe(1);
  expect(await seen([{}, { ...good, identity: "partial" }, { ...good, status: 401, x_api_key: "stale" }])).toBe(1);

  const turns = async (count: number, mode: string) =>
    (await lib(["perf-served", "codex", `${mode}:${join(dir, "turns")}`], JSON.stringify({ heads: [{ key: "codex", count }] }))).code;
  expect(await turns(4, "record")).toBe(0);
  expect(await turns(4, "floor")).toBe(0);
  expect(await turns(3, "floor")).toBe(1);
  expect(await turns(0, "record")).toBe(1);

  file(join(dir, "config.json"), { maxQueued: 64 });
  expect((await upgrade(["saved-knob", join(dir, "config.json")])).code).toBe(0);
  for (const maxQueued of [640, 16, undefined]) {
    file(join(dir, "config.json"), { maxQueued });
    expect((await upgrade(["saved-knob", join(dir, "config.json")])).code).toBe(1);
  }
  for (const inherited of ["toString", "constructor", "nothing"]) {
    for (const verbs of [lib, topology]) {
      const result = await verbs([inherited]);
      expect(result).toMatchObject({ code: 2, out: expect.stringContaining(`unknown verb '${inherited}'`) });
    }
  }
}));

test("two doctor reports count as the same report only when their stable facts agree", sandbox(async (dir) => {
  const report = { schema_version: 1, generated_at: "a", splice: { version: "1.0.0" }, checks: [{ id: "java" }], perf: {} };
  const compare = async (first: unknown, second: unknown) => {
    file(join(dir, "a.json"), first);
    file(join(dir, "b.json"), second);
    return (await topology(["doctor-reports", join(dir, "a.json"), join(dir, "b.json")])).code;
  };
  expect(await compare(report, { ...report, generated_at: "b", perf: { codex: 1 } })).toBe(0);
  expect(await compare({}, {})).toBe(1);
  expect(await compare(report, [])).toBe(1);
  expect(await compare(report, { ...report, splice: { version: "2.0.0" } })).toBe(1);
  expect(await compare(report, { ...report, checks: [{ id: "java" }, { id: "curl" }] })).toBe(1);
}));

test("an example launch at another host, port or window is refused", sandbox(async (home) => {
  let env: Record<string, string> = {};
  const daemon = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: () => Response.json({ env, argv: ["claude", "--settings", "{}"] }) });
  try {
    const door = `http://127.0.0.1:${daemon.port}/door`;
    const cfg = join(home, ".claude-boreal");
    const bin = join(home, ".local", "bin");
    for (const path of [cfg, bin, join(home, ".claude", "sessions")]) mkdirSync(path, { recursive: true });
    symlinkSync(join(home, ".claude", "sessions"), join(cfg, "sessions"));
    file(join(cfg, "settings.json"), {});
    file(join(cfg, ".claude.json"), {});
    file(join(bin, "claude-boreal"), "#!/bin/sh\necho 'pipe it instead: splice key set'\n");
    chmodSync(join(bin, "claude-boreal"), 0o755);
    const launched = async (example: string, listed: object, launch: Record<string, string>) => {
      env = launch;
      file(join(home, "example.toml"), example);
      file(join(home, "listed.json"), listed);
      return ran(["bun", join(import.meta.dir, "topology_checks.ts"), "example-heads", join(home, "example.toml"),
        join(home, "listed.json"), String(daemon.port), home], { env: { MGMT_KEY: "test" } });
    };
    const own = { CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "1", CLAUDE_CODE_PROMPT_CACHE_TTL: "1h", ANTHROPIC_BASE_URL: door };
    expect(await launched("", { providers: [] }, own)).toMatchObject({ code: 0 });
    for (const url of ["http://other:1/door", "http://127.0.0.1:1/door"]) {
      expect(await launched("", { providers: [] }, { ...own, ANTHROPIC_BASE_URL: url })).toMatchObject({ code: 1 });
    }
    const example = `[providers.boreal]
auth = { kind = "api-key" }
models = [{ id = "boreal", context_window = 128000 }]
[heads.boreal]
provider = "boreal"
pinned_model = "boreal"
discovery_prefix = "claude-boreal--"
claude = { command = "claude-boreal" }
`;
    const heads = { heads: [{ key: "boreal", running: true }] };
    const head = { CLAUDE_CONFIG_DIR: cfg, ANTHROPIC_MODEL: "claude-boreal--boreal", ANTHROPIC_BASE_URL: door,
      CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "1", CLAUDE_CODE_MAX_CONTEXT_TOKENS: "128000" };
    expect(await launched(example, heads, head)).toMatchObject({ code: 0 });
    for (const bad of [{ CLAUDE_CODE_MAX_CONTEXT_TOKENS: "0" }, { CLAUDE_CODE_MAX_CONTEXT_TOKENS: "64000" }, { ANTHROPIC_BASE_URL: "http://other:1/door" }]) {
      expect(await launched(example, heads, { ...head, ...bad })).toMatchObject({ code: 1, out: expect.stringContaining("MISMATCH") });
    }
  } finally {
    await daemon.stop(true);
  }
}));

/** Run lines of shell the way a scenario does: lib.sh sourced, with stand-ins for the machine's commands on PATH. */
async function scenario(dir: string, lines: string, stand: Record<string, string> = {}): Promise<Ran> {
  const bin = join(dir, "bin");
  for (const path of [bin, join(dir, "out")]) mkdirSync(path, { recursive: true });
  for (const [name, body] of Object.entries({ claude: "echo 1.0.0", ...stand })) {
    file(join(bin, name), `#!/bin/bash\n${body}\n`);
    chmodSync(join(bin, name), 0o755);
  }
  return ran(["bash", "-uo", "pipefail", "-c", `source "$1"\n${lines}`, "scenario", join(import.meta.dir, "lib.sh")], {
    env: { HOME: dir, OUT: join(dir, "out"), PRIVATE: join(dir, "private"), SPLICE_STATE_DIR: join(dir, "state"),
      PATH: `${bin}:${process.env["PATH"]}` },
  });
}

test("a scenario that stops early or loses a step fails its receipt", sandbox(async (dir) => {
  const verdict = () => JSON.parse(readFileSync(join(dir, "out", "receipt.json"), "utf8")).verdict;
  expect((await scenario(dir, "trap finish EXIT\nstep one true")).code).toBe(0);
  expect(verdict()).toBe("PASS");
  expect((await scenario(dir, "trap finish EXIT\nstep one true\nexit 7")).code).toBe(1);
  expect(verdict()).toBe("FAIL");
  const lost = await scenario(dir, 'STEPS=$STEPS_FILE\nSTEPS_FILE=/dev/null/steps\nstep one true\nSTEPS_FILE=$STEPS\necho "FAILED=$FAILED"');
  expect(lost.out).toContain("FAILED=1");
  expect((await scenario(dir, "trap finish EXIT\nRECEIPT=/dev/null/receipt\nstep one true")).code).toBe(1);
}));

test("the shared shell checks refuse a missing key, listener, provider, prerequisite, checksum and a broken link", sandbox(async (dir) => {
  const called = join(dir, "called");
  const keyless = await scenario(dir, "curl_mgmt http://127.0.0.1:1/api/heads", { curl: `touch '${called}'` });
  expect(keyless).toMatchObject({ code: 1, out: expect.stringContaining("no mgmt-key at") });
  expect(existsSync(called)).toBe(false);

  const ss = "echo 'LISTEN 0 4096 [::ffff:127.0.0.1]:3096 *:*'";
  expect((await scenario(dir, "listening 3096", { ss })).code).toBe(0);
  expect(await scenario(dir, "listening 3096 3099", { ss })).toMatchObject({ code: 1, out: expect.stringContaining(":3099") });

  const status = (...names: string[]) => "echo '  splice 1.0.0     daemon running on 3096'\n" + names.map((n) => `echo '  ▸ ${n}   1  X  ready'`).join("\n");
  expect((await scenario(dir, "status_step", { splice: status("codex", "mockchat", "mockchat2") })).code).toBe(0);
  expect((await scenario(dir, "status_step", { splice: status("codex", "mockchat2") })).code).toBe(1);
  expect((await scenario(dir, "status_step codex kimi", { splice: status("codex") })).code).toBe(1);

  expect((await scenario(dir, "prereqs_ok '  ✓  java  21\n  ✓  claude  1\n  ✓  curl  8\n  ✓  bash  5'")).code).toBe(0);
  expect((await scenario(dir, "prereqs_ok ''")).code).toBe(1);

  const link = join(dir, ".local", "bin", "claude-mockchat");
  mkdirSync(join(dir, ".local", "bin"), { recursive: true });
  symlinkSync(join(dir, "removed"), link);
  expect(await scenario(dir, "uninstall_step", { splice: "true" })).toMatchObject({ code: 1, out: expect.stringContaining("claude-mockchat link survived") });
  unlinkSync(link);
  expect((await scenario(dir, "uninstall_step", { splice: "true" })).code).toBe(0);

  const release = join(dir, "release");
  mkdirSync(release);
  for (const name of ["splice.jar", "spliceXjar", "splice-launch"]) file(join(release, name), "published bytes");
  const digest = createHash("sha256").update("published bytes").digest("hex");
  file(join(release, "sha256sums.txt"), `${digest}  spliceXjar\n${digest}  splice-launch\n`);
  file(join(release, "install.sh"), "echo installed");
  const install = await scenario(dir, `install_step '${release}'`);
  // First: under Bun 1.4.2 toMatchObject leaves its matcher in the object it compared.
  expect(install.out).not.toContain("installed");
  expect(install).toMatchObject({ code: 1, out: expect.stringContaining("splice.jar is not covered") });
}));
