/** Host-side export for the real, network-isolated upgrade. Never archive shell output, auth
 * material, transcripts or daemon logs as release evidence. The host hashes the read-only mounts;
 * inside the guest check_serving compares the live process' open jar and installed launcher to them. */
import { readFileSync, writeFileSync } from "node:fs";
import { basename, dirname, join } from "node:path";
import { isDeepStrictEqual } from "node:util";
import { type ArtifactHashes, artifactHashes, fileDigest, journey, journeyAssets } from "../src/matrix/journey-results.ts";
import { jarFingerprint } from "../test/recut-rehearsal.ts";

export interface UpgradeArtifact {
  version: string;
  jarAsset: string;
  jarSha256: string;
  shimSha256: string;
  installerSha256: string;
}
type Prior = UpgradeArtifact & { manifestSha256: string };
type Candidate = UpgradeArtifact & { buildFingerprint: string };
type Expected = { prior: Prior; candidate: Candidate; testedClaudeCodeVersion: string };
type Step = { step: string; verdict: string; seconds: number };
type Raw = {
  kind: string; at: string; verdict: string; claudeCodeVersion: string; testedClaudeCodeVersion: string; steps: Step[];
};

const required = [
  "Claude Code version matches the splice tested pin",
  "H6a: published daemon serves all five heads on its own jar and shim",
  "H6a: seed the original session",
  "H6a: seed an unrelated session",
  "H6a: candidate is serving again after the second CLI handover",
  "H6a: resumed transcript grows and upstream recalls only its prior turn",
  "H6a: identical fresh prompt reaches upstream without history",
];

export function upgradeReceipt(raw: Raw, prior: Prior, candidate: Candidate, exitCode: number) {
  return {
    kind: raw.kind, at: raw.at, caseId: "H6a", variant: "published-upgrade",
    host: "linux", isolation: "docker-network-none", prior, candidate,
    claudeCodeVersion: raw.claudeCodeVersion, testedClaudeCodeVersion: raw.testedClaudeCodeVersion,
    verdict: exitCode === 0 && raw.verdict === "PASS" && raw.steps.every(s => s.verdict === "PASS") ? "PASS" : "FAIL",
    steps: raw.steps.map(({ step, verdict, seconds }) => ({ step, verdict, seconds })),
  };
}

/** Supply the independently selected previous stable and staged bytes, not values from the receipt. */
export function verifyUpgradeReceipt(value: unknown, expected: Expected, staged?: ArtifactHashes): void {
  const r = value as ReturnType<typeof upgradeReceipt>;
  if (r?.kind !== "splice-upgrade-064-e2e" || r.caseId !== "H6a" || r.variant !== "published-upgrade" ||
      r.host !== "linux" || r.isolation !== "docker-network-none" || r.verdict !== "PASS" ||
      !r.claudeCodeVersion || r.claudeCodeVersion !== expected.testedClaudeCodeVersion ||
      r.testedClaudeCodeVersion !== expected.testedClaudeCodeVersion) {
    throw new Error("Missing passing real H6a Docker upgrade with the pinned client");
  }
  if (!isDeepStrictEqual(r.prior, expected.prior) || !isDeepStrictEqual(r.candidate, expected.candidate) ||
      !/^\d+\.\d+\.\d+$/.test(r.prior.version) || Bun.semver.order(r.prior.version, r.candidate.version) >= 0 ||
      r.prior.jarSha256 === r.candidate.jarSha256 ||
      ![r.prior.manifestSha256, r.candidate.buildFingerprint, ...[r.prior, r.candidate].flatMap(a =>
        [a.jarSha256, a.shimSha256, a.installerSha256])].every(hash => /^[a-f0-9]{64}$/.test(hash))) {
    throw new Error("H6a requires the published earlier stable and the exact candidate artifacts");
  }
  if (staged && (staged.jar !== r.candidate.jarSha256 || staged.launcher !== r.candidate.shimSha256 ||
      staged.installer !== r.candidate.installerSha256 ||
      (staged.previousManifest !== undefined && staged.previousManifest !== r.prior.manifestSha256))) {
    throw new Error("The Docker upgrade did not exercise the worker's planned artifacts");
  }
  const observed = r.steps.map(s => s.step).filter(name => required.includes(name));
  if (!isDeepStrictEqual(observed, required) || r.steps.some(s => s.verdict !== "PASS")) {
    throw new Error("Incomplete, duplicated, out-of-order or failed H6a upgrade transitions");
  }
}

export function upgradeArtifact(version: string, jar: string, installer: string): UpgradeArtifact {
  const hashes = artifactHashes({ jar, launcher: join(dirname(jar), "splice-launch"), installer });
  return { version, jarAsset: basename(jar), jarSha256: hashes.jar, shimSha256: hashes.launcher, installerSha256: hashes.installer };
}

if (import.meta.main) {
  const [input, output, code, pin, from, oldJar, version, jar, installer] = process.argv.slice(2);
  await journey("H6a.published-upgrade", "docker-network-none", async () => {
    const prior = {
      ...upgradeArtifact(from!, oldJar!, join(dirname(oldJar!), "install.sh")),
      manifestSha256: fileDigest(join(dirname(oldJar!), "sha256sums.txt")),
    };
    const candidate = { ...upgradeArtifact(version!, jar!, installer!), buildFingerprint: await jarFingerprint(jar!) };
    const result = upgradeReceipt(JSON.parse(readFileSync(input!, "utf8")), prior, candidate, Number(code));
    try {
      const selected = journeyAssets();
      verifyUpgradeReceipt(result, { prior, candidate, testedClaudeCodeVersion: pin! }, selected && artifactHashes(selected));
    } catch (error) {
      result.verdict = "FAIL";
      throw error;
    } finally {
      // Reserve a unique result path per attempt. Never replace an earlier attempt.
      writeFileSync(output!, JSON.stringify(result, null, 1) + "\n", { flag: "wx" });
      // Staged acceptance removes its scratch directory; retain the identities with the job result.
      console.log(JSON.stringify({ caseId: result.caseId, variant: result.variant, verdict: result.verdict, prior, candidate }));
      console.log("run.sh: H6a receipt " + output);
    }
  });
}
