import { expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { historyReply } from "./upgrade_064.ts";
import { upgradeReceipt, verifyUpgradeReceipt } from "./upgrade_064_receipt.ts";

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

test("the same follow-up gets a different upstream answer only with this run's prior turn", () => {
  expect(primary).toMatch(/^H6A_PRIMARY_/);
  expect(unrelated).toMatch(/^H6A_OTHER_/);
  expect(reply({ input: [first, assistant(primary), follow] })).toBe("H6A_RECALLED");
  expect(reply({ input: [follow] })).toBe("H6A_EMPTY");
  expect(reply({ input: [user("Count from 1 to 3 then say END.")] })).toBeUndefined();
  expect(historyReply()({ input: [first, assistant(primary), follow] })).not.toBe("H6A_RECALLED");
});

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
  ]) {
    expect(reply({ input })).not.toBe("H6A_RECALLED");
    expect(reply({ input })).not.toBe("H6A_EMPTY");
  }
  expect(reply({ input: [follow], instructions: primary, session_id: "old" })).toBe("H6A_INVALID");
  expect(reply({ input: [follow], session_id: "old" })).toBe("H6A_EMPTY");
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
