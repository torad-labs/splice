// A reporter, not a runner. Local tests keep their normal pass/throw semantics. Only the
// owning worker provides an attempt-local sink; child diagnostics never become receipt data.
import { appendFileSync, closeSync, existsSync, openSync, readFileSync, readSync } from "node:fs";
import { createHash } from "node:crypto";

export interface ArtifactPaths {
  jar: string;
  launcher: string;
  installer: string;
  front?: string;
  holder?: string;
  previousManifest?: string;
}
export type ArtifactHashes = { [K in keyof ArtifactPaths]: string };
export interface JourneyContext extends ArtifactPaths {
  cases?: { id: string; seed: string; expected: string }[];
  worker: string;
  candidate: string;
  plan: string;
  file: string;
}
export interface JourneyResult {
  id: string;
  seed: string;
  expected: string;
  isolation: string;
  platform: string;
  worker: string;
  candidate: string;
  plan: string;
  artifacts?: ArtifactHashes;
  status: "passed" | "failed" | "blocked";
  phase: "complete" | "assertion" | "prerequisite";
}

export function fileDigest(path: string): string {
  const hash = createHash("sha256");
  const chunk = Buffer.allocUnsafe(1024 * 1024);
  const fd = openSync(path, "r");
  try {
    for (let n = readSync(fd, chunk); n; n = readSync(fd, chunk)) hash.update(chunk.subarray(0, n));
    return hash.digest("hex");
  } finally {
    closeSync(fd);
  }
}

export function artifactHashes(paths: ArtifactPaths): ArtifactHashes {
  return {
    jar: fileDigest(paths.jar), launcher: fileDigest(paths.launcher), installer: fileDigest(paths.installer),
    ...(paths.previousManifest ? { previousManifest: fileDigest(paths.previousManifest) } : {}),
    ...(paths.front && paths.holder ? { front: fileDigest(paths.front), holder: fileDigest(paths.holder) } : {}),
  };
}

const context: JourneyContext | undefined = process.env.SPLICE_CI_JOURNEYS
  ? JSON.parse(process.env.SPLICE_CI_JOURNEYS) : undefined;
export function ownsJourney(id: string): boolean {
  return context?.cases?.some(row => row.id === id) ?? true;
}

let fingerprints: ArtifactHashes | undefined;

// Called at the fixture's artifact selection point, not inferred from a successful test.
export function journeyAssets(): ArtifactPaths | undefined {
  if (!context) return undefined;
  if (existsSync(context.jar)) fingerprints ??= artifactHashes(context);
  return context;
}

export function journeyJar(local: string): string {
  return journeyAssets()?.jar ?? local;
}

function record(id: string, isolation: string, status: JourneyResult["status"], seed: string = id): void {
  if (!context) return;
  const { worker, candidate, plan, file } = context;
  if (status === "passed" && !fingerprints) throw new Error("Journey did not select a candidate jar");
  const item = context.cases?.find(c => c.id === id);
  const result: JourneyResult = {
    worker, candidate, plan, id, isolation, platform: process.platform,
    seed, expected: item?.expected ?? id,
    ...(fingerprints ? { artifacts: fingerprints } : {}), status,
    phase: status === "passed" ? "complete" : status === "failed" ? "assertion" : "prerequisite",
  };
  appendFileSync(file, JSON.stringify(result) + "\n");
}

export function readJourneyResults(file: string): JourneyResult[] {
  const text = existsSync(file) ? readFileSync(file, "utf8").trim() : "";
  return text ? text.split("\n").map(line => JSON.parse(line) as JourneyResult) : [];
}

export async function journey<T>(id: string, isolation: string, run: () => Promise<T>, seed: string = id): Promise<T> {
  let value: T;
  try {
    value = await run();
  } catch (error) {
    record(id, isolation, "failed", seed);
    throw error;
  }
  record(id, isolation, "passed", seed);
  return value;
}

export function unavailable(id: string, isolation: string, _reason: string): void {
  // The isolation identifies the missing capability. Reasons may include private paths or URLs.
  record(id, isolation, "blocked");
}
