// The claude-code-*.ts probes as commands, with a made-up client and daemon in place of Claude Code and Splice
// (testing/claude.ts, testing/java.ts): what each verdict says of a sound client and of one that is not.
import { expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const canSandbox = Bun.spawnSync(["sh", "-c", "bwrap --unshare-net --ro-bind / / true"]).exitCode === 0;
const sandboxed = test.skipIf(!canSandbox);
const TIMEOUT = 60_000;

interface Standins { client?: string; daemon?: string; noisy?: boolean }

/** Runs [probe] with [args] after the client's path. The stand-ins are outside /tmp, which is empty in the sandbox. */
async function run(probe: string, { client = "sound", daemon = "sound", noisy = false }: Standins, ...args: string[]) {
  const dir = mkdtempSync("/var/tmp/claude-code-probes-");
  try {
    const standin = (name: string, behaviour: string, before = "") => {
      writeFileSync(join(dir, name),
        `#!/bin/sh\n${before}exec "${process.execPath}" "${join(import.meta.dir, "testing", `${name}.ts`)}" ${behaviour} "$@"\n`, { mode: 0o755 });
      return join(dir, name);
    };
    const claude = standin("claude", client, noisy ? "head -c 1048576 /dev/zero | tr '\\0' x >&2\n" : "");
    standin("java", daemon);
    const child = Bun.spawn([process.execPath, join(import.meta.dir, probe), claude, ...args.map((arg) => (arg === "JAR" ? join(dir, "java") : arg))],
      { env: { PATH: `${dir}:${process.env.PATH}` }, stdout: "pipe", stderr: "pipe" });
    const [out, err, code] = await Promise.all([child.stdout.text(), child.stderr.text(), child.exited]);
    if (out === "") throw new Error(`${probe} printed no verdict: ${err}`);
    return { code, report: JSON.parse(out) };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

sandboxed("compaction: a sound client passes every case, however much it writes to stderr", async () => {
  const { code, report } = await run("claude-code-compaction.ts", { noisy: true });
  expect(report.checks.map(({ mode, pass }: { mode: string; pass: boolean }) => [mode, pass])).toEqual(
    [["prompt_too_long", true], ["unrelated_400", true], ["first_exchange", true], ["in_band_overflow", true]]);
  expect(report.verdict).toBe("PASS");
  expect(code).toBe(0);
}, TIMEOUT);

test.each(["hangs-on-error", "ignores-term"])("compaction: a client that %s fails the case and keeps its diagnostics", async (client) => {
  const { report } = await run("claude-code-compaction.ts", { client }, "first_exchange", "--isolated", "3000");
  expect(report).toMatchObject({ mode: "first_exchange", pass: false, replies: [400], timedOut: true });
}, TIMEOUT);

sandboxed("peer note: a client that is slow with its first turn is sent the note after it", async () => {
  const { code, report } = await run("claude-code-peer-note.ts", { client: "slow-first-turn" });
  expect(report.checks).toMatchObject([
    { arm: "accepted", pass: true, noteInSecondRequest: true },
    { arm: "mutant", pass: true, controlTurn: true, noteInSecondRequest: false },
  ]);
  expect(code).toBe(0);
}, TIMEOUT);

sandboxed("peer note: a client that hangs on the unknown frame did not ignore it", async () => {
  const { code, report } = await run("claude-code-peer-note.ts", { client: "hangs-on-frame" });
  expect(report.checks).toMatchObject([
    { arm: "accepted", pass: true },
    { arm: "mutant", pass: false, firstTurn: true, wrote: true, controlTurn: false },
  ]);
  expect(code).toBe(1);
}, TIMEOUT);

sandboxed("peer note: a client that leaves at once is reported with its exit", async () => {
  const { code, report } = await run("claude-code-peer-note.ts", { client: "leaves" });
  expect(report.checks).toMatchObject(["accepted", "mutant"].map((arm) => ({ arm, pass: false, firstTurn: false, clientExit: 3, timedOut: false })));
  expect(code).toBe(1);
}, TIMEOUT);

sandboxed("resume smaller: a sound client and daemon pass, with the corrupted original caught", async () => {
  const { code, report } = await run("claude-code-resume-smaller.ts", {}, "JAR");
  expect(report.checks.at(-1)).toMatchObject({ mode: "corrupt_original", verdict: "FAIL", keptBefore: true, originalChanged: true, originalKept: false });
  expect(report.checks.map(({ controlPass }: { controlPass: boolean }) => controlPass)).toEqual([true, true, true, true]);
  expect(report.verdict).toBe("PASS");
  expect(code).toBe(0);
}, TIMEOUT);

sandboxed("resume smaller: the corruption control needs an original to corrupt", async () => {
  const { code, report } = await run("claude-code-resume-smaller.ts", { daemon: "loses-originals" }, "JAR");
  expect(report.checks.at(-1)).toMatchObject({ mode: "corrupt_original", recoveryObserved: true, keptBefore: false, controlPass: false });
  expect(code).toBe(1);
}, TIMEOUT);

sandboxed("resume smaller: a killed daemon ends the wait, also when its port takes the health request and is silent", async () => {
  const { report } = await run("claude-code-resume-smaller.ts", { daemon: "dies-behind-a-stall" }, "JAR");
  expect(report.checks).toHaveLength(4);
  for (const check of report.checks) {
    expect(check).toMatchObject({ phase: "daemon boot", signal: "SIGKILL", diagnostic: "fixture daemon exited before readiness" });
  }
}, TIMEOUT);

sandboxed("tool overflow: a killed daemon ends the wait, also when its port takes the health request and is silent", async () => {
  const { code, report } = await run("claude-code-tool-overflow.ts", { daemon: "dies-behind-a-stall" }, "JAR", "JAR", "0", "reserve");
  expect(report.failure).toStartWith("Error: daemon exited");
  expect(code).toBe(1);
}, TIMEOUT);

sandboxed("tool overflow: a compacted loop passes when its turn ends well", async () => {
  const { code, report } = await run("claude-code-tool-overflow.ts", {}, "JAR", "JAR", "0", "reserve");
  expect(report).toMatchObject({ compactBoundary: true, resultError: false, resultText: "RECOVERED", clientExit: 0 });
  expect(code).toBe(0);
}, TIMEOUT);

sandboxed("tool overflow: a compacted loop fails when its turn ends as an error", async () => {
  const { code, report } = await run("claude-code-tool-overflow.ts", { client: "fails-at-the-end" }, "JAR", "JAR", "0", "reserve");
  expect(report).toMatchObject({ compactBoundary: true, resultError: true, clientExit: 1 });
  expect(code).toBe(1);
}, TIMEOUT);
