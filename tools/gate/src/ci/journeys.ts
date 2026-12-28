import { readRegistryKinds } from "../../../e2e/src/lib/signin-registry.ts";
import { generateSpliceConventionMatrix } from "../../../e2e/src/matrix/pict-generator.ts";
import type { ArtifactHashes } from "../../../e2e/src/matrix/journey-results.ts";
import { layout } from "../lib/repo.ts";
import type { Receipt, Worker } from "./plan.ts";

export type Platform = "linux" | "darwin";
export interface JourneyCase {
  id: string;
  platform: Platform;
  isolation: "linux-private" | "linux-systemd" | "portable" | "macos-disposable" | "packaged" | "browser" | "docker-network-none";
  seed: string;
  expected: string;
}

export const hostJar = { linux: "splice-linux-amd64.jar", darwin: "splice-darwin-aarch64.jar" } as const;
export type StagedAssets = Record<string, string>;

// Scope comes from actual task ownership, never from the emitted observations. Each host
// owes its own rows: a redirected macOS cell is not evidence of native Linux isolation.
export function inventory(tasks: string[], platform: Platform): JourneyCase[] {
  const cases: JourneyCase[] = [];
  const add = (id: string, isolation: JourneyCase["isolation"], expected: string, seed = id) =>
    cases.push({ id, platform, isolation, expected, seed });
  if (tasks.includes(":envE2eMatrix")) {
    add("H1a", "packaged", "CLI and Console keys follow the selected topology");
    add("H1a.recut", "packaged", "verified recut refreshes consented seatd once");
    add("H5a", "packaged", "Desktop changes survive relaunch and undo preserves neighbors");
    for (const home of ["blank", "explicit"]) add("H5a.codex-" + home, "packaged", "peer uses selected home");
  }
  if (tasks.includes(":e2eFullMatrix")) {
    generateSpliceConventionMatrix().forEach((row, i) =>
      add("host." + i, platform === "linux" ? "linux-private" : "portable", row.surface, JSON.stringify(row)));
    add("H2a", platform === "linux" ? "linux-private" : "macos-disposable", "CLI and launcher agree on state and listener");
    add("H3a", "packaged", "live and saved values obey scope and restart precedence");
    if (platform === "darwin") {
      add("macos.linked-java", "portable", "linked Java launches and removal preserves the user installation");
      add("macos.native", "macos-disposable", "native launcher honors protected system policy");
    } else {
      const managed = (id: string, outcome: string) => add(id, "linux-systemd", outcome);
      managed("H4a", "successor answers before stream completes");
      managed("H4a.gemini", "Desktop Gemini stream completes across handover and resumes on successor");
      managed("H4a.stale", "foreign collision refused and compatible owner replaced");
      managed("H4a.queued", "queued turn served once");
      for (const suffix of ["", ".nonsocket"]) {
        managed("H4b.reject" + suffix, "invalid download refused before activation");
        managed("H4b.auto" + suffix, "failed start automatically restores serving build");
        managed("H4b.manual" + suffix, "manual rollback after successful activation");
      }
      managed("H6a", "published stable session resumes with isolated history");
      managed("H6a.recut", "recut changes serving artifact and retains history");
      managed("hub", "HTTP activates the installed front");
      managed("systemd.uninstall", "managed units and listeners retired");
    }
  }
  if (tasks.includes(":accountJourneys")) {
    for (const profile of readRegistryKinds(layout().repoRoot)) {
      add("A1." + profile, "browser", "both identities serve after Add", profile);
      add("A7." + profile, "browser", "removed identity cannot serve after replacement", profile);
    }
  }
  if (tasks.includes(":publishedUpgrade")) add("H6a.published-upgrade", "docker-network-none", "pinned client resumes the published session after upgrade");
  if (tasks.includes(":modClientJourney")) add("M1", "browser", "rendered action persists and disabled Mod collects nothing");
  return cases;
}

// Judges the bytes a worker is about to run, or has run, against the accepted bundle. The runner asks before the first
// journey starts, so a launcher or installer that is not the accepted one stops the worker at once, not after all
// its journeys have run and are then refused; the collector asks again of the receipt.
export function verifyArtifacts(worker: Worker, hashes?: ArtifactHashes, staged?: StagedAssets): void {
  const platform = worker.cases![0]!.platform;
  const roles: [keyof ArtifactHashes, string][] = [
    ["jar", hostJar[platform]], ["launcher", "splice-launch"], ["installer", "install.sh"],
  ];
  if (worker.cases!.some(c => c.id === "H6a") &&
      (!/^[a-f0-9]{64}$/.test(hashes?.previousManifest ?? "") || (staged && staged.previousManifest !== hashes?.previousManifest))) {
    throw new Error("H6a requires the published predecessor's manifest");
  }
  if (worker.cases!.some(c => c.id === "hub")) roles.push(["front", "splice-mcp-front"], ["holder", "splice-mcp-holder"]);
  for (const [role, asset] of roles) {
    const hash = hashes?.[role];
    if (!hash || !/^[a-f0-9]{64}$/.test(hash) || (staged && hash !== staged[asset])) {
      throw new Error(`Missing or wrong ${asset} for ${worker.id}`);
    }
  }
}

export function verifyCases(worker: Worker, receipt: Receipt, staged?: StagedAssets): void {
  const expected = new Map(worker.cases?.map(c => [c.id, c]));
  if (expected.size) {
    verifyArtifacts(worker, receipt.artifacts, staged);
    if (!receipt.buildFingerprint || !/^[a-f0-9]{64}$/.test(receipt.buildFingerprint) ||
        (staged && staged.buildFingerprint !== receipt.buildFingerprint)) {
      throw new Error(`Wrong build fingerprint for ${worker.id}`);
    }
  }
  for (const result of receipt.results ?? []) {
    const item = expected.get(result.id);
    if (!item) throw new Error(`Unexpected or duplicate case on ${worker.id}`);
    if (result.worker !== worker.id || result.candidate !== receipt.candidate || result.plan !== receipt.plan ||
        result.platform !== item.platform || result.isolation !== item.isolation ||
        result.seed !== item.seed || result.expected !== item.expected ||
        JSON.stringify(result.artifacts) !== JSON.stringify(receipt.artifacts)) {
      throw new Error(`Stale or misattributed result for ${item.id}`);
    }
    if (result.status !== "passed" || result.phase !== "complete") throw new Error(`Unproven ${item.id}: ${result.status}`);
    expected.delete(item.id);
  }
  if (expected.size) throw new Error(`Missing ${worker.id} results: ${[...expected.keys()].join(", ")}`);
}
