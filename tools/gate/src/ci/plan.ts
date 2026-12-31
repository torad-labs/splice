import type { ArtifactHashes, JourneyResult } from "../../../e2e/src/matrix/journey-results.ts";
import { inventory, verifyCases, type JourneyCase, type StagedAssets } from "./journeys.ts";
import { existsSync } from "node:fs";
import { join } from "node:path";
import { json } from "./files.ts";
import observedDurations from "../../config/ci-task-durations.json";

/** One task of the graph Gradle exported. [reports] is where a Test task writes its JUnit XML, as Gradle itself says. */
export interface TaskNode { path: string; deps: string[]; kind: string; actions: boolean; reports?: string; }
export interface Worker { id: string; tasks: string[]; direct: string[]; cases?: JourneyCase[]; }
export interface Plan { workers: Worker[]; obligations: string[]; sharded: string[]; discovery: boolean; staged?: StagedAssets; }
export interface Receipt { worker: string; candidate: string; plan: string; ok: boolean; tasks: string[]; direct: string[]; results?: JourneyResult[]; artifacts?: ArtifactHashes; buildFingerprint?: string; }
// Suites split by class across every JVM worker. :features-server:test joined on Dec 17, 2026: at 357 s it was
// larger than a balanced share of a pull request's selection, so whichever worker took it whole finished last.
export const HEAVY = new Set([":app:test", ":features-turns:test", ":features-server:test"]);
// Main run 51903750044 measured 3439 s of test tasks; ten workers bring the target share from 430 s at eight to 344 s.
// Main had six until Dec 29, 2026, while each of its workers still compiled the commit for itself.
export const JVM_SHARDS = 10;
/** The measured test seconds one JVM worker takes: the share each has when all ten run everything. On Dec 29, 2026 a worker
 *  spent 67 s beside its tests (checkout, tools, Gradle's start), and ten of them split 737 s of tests. */
export const LANE_SECONDS = 240;
const JOURNEYS = [":envE2eMatrix", ":e2eFullMatrix", ":accountJourneys", ":modClientJourney"];
const PACKAGED = new Set([":oracleReplay", ":conformance", ":launchOwnerPackagedProof", ":loginRenewalPackaged", ...JOURNEYS, ":codeModePackagedMock", ":app:codeModePackagedTest"]);
const TOOLING = new Set([":releaseTests", ":codeModeQualificationGuards", ":toolsLibTests"]);

const PAGES = ["pagesServer", "pagesHarness", "pagesModes", "pagesGateway", "pagesConsole", "pagesSignin"];

const durations: Record<string, number> = observedDurations;
const seconds = (path: string) => durations[path] ?? 30;

/** The worker a boundary runs on. `jvm` stands for whichever JVM worker the balance picks. */
function group(path: string, kind: string): string {
  if (path === ":consoleTests") return "browser";
  // Each row of page checks boots its own daemons for minutes, so each has a worker to itself.
  if (path.startsWith(":pages")) return path.slice(1);
  if (TOOLING.has(path)) return "tooling";
  // Alone since Dec 27, 2026: 291 s of a tooling worker whose other suites were done in 94.
  if (path === ":gateTests") return "gate-tests";
  if (path.startsWith(":quality-architecture:")) return "architecture";
  if (path.startsWith(":integrations-mcp-hub:") || path === ":mcpHubBinaries") return "native";
  if (PACKAGED.has(path) || path === ":app:shadowJar") return "packaged";
  return kind === "test" ? "jvm" : "source";
}

/** How many JVM workers the selected tests fill, so a pull request that reaches few of them asks for few runners. A
 *  suite in [narrowed] runs a few of its classes, so it counts as an unmeasured one. */
export function jvmLanes(tasks: readonly TaskNode[], narrowed: ReadonlySet<string> = new Set()): number {
  const load = tasks.filter((task) => task.actions && task.kind === "test" && group(task.path, task.kind) === "jvm")
    .reduce((sum, task) => sum + (narrowed.has(task.path) ? 30 : seconds(task.path)), 0);
  return Math.min(JVM_SHARDS, Math.max(1, Math.ceil(load / LANE_SECONDS)));
}

/** Partition the REAL selected task closure, retaining new/unrecognized terminal actions. */
export function partitionGraph(
  tasks: TaskNode[],
  direct: string[],
  count: number,
  unsharded: ReadonlySet<string> = new Set(),
  full = false,
): Plan {
  if (!Number.isInteger(count) || count < 1 || count > JVM_SHARDS) throw new Error("Invalid JVM worker count");
  const byPath = new Map(tasks.map((task) => [task.path, task]));
  if (byPath.size !== tasks.length) throw new Error("Duplicate task identity");
  const visiting = new Set<string>(), ancestors = new Map<string, Set<string>>();
  const dependencies = (id: string): Set<string> => {
    const cached = ancestors.get(id); if (cached) return cached;
    const task = byPath.get(id); if (!task) throw new Error(`Unknown task dependency ${id}`);
    if (visiting.has(id)) throw new Error("Cyclic task dependencies");
    visiting.add(id);
    const result = new Set(task.deps.flatMap((dep) => [dep, ...dependencies(dep)]));
    visiting.delete(id); ancestors.set(id, result); return result;
  };
  for (const task of tasks) dependencies(task.path);
  const actions = tasks.filter((task) => task.actions && task.kind !== "aggregate" && task.path !== ":verifyTestDiscovery");
  const prerequisites = new Set(actions.flatMap((task) => [...dependencies(task.path)]));
  const obligations = actions.filter((task) => ["test", "ladder", "verification"].includes(task.kind) || !prerequisites.has(task.path));
  const ids = ["source", "tooling", "gate-tests", "browser", "architecture", "native", "packaged", ...PAGES, ...Array.from({ length: count }, (_, i) => `jvm-${i}`)];
  const workers: Worker[] = ids.map((id) => ({ id, tasks: [], direct: [] }));
  const owner = (id: string) => workers.find((worker) => worker.id === id)!;
  const loads = Array.from({ length: count }, () => 0);
  const assignJvm = (path: string) => {
    const index = loads.indexOf(Math.min(...loads));
    loads[index]! += seconds(path);
    return `jvm-${index}`;
  };
  const sharded: string[] = [];
  const place = (path: string, kind: string): string => {
    const id = group(path, kind);
    return id === "jvm" ? assignJvm(path) : id;
  };
  for (const task of obligations.sort((a,b) => seconds(b.path) - seconds(a.path) || a.path.localeCompare(b.path))) {
    if (task.kind === "test" && HEAVY.has(task.path) && !unsharded.has(task.path)) {
      sharded.push(task.path);
      for (let i = 0; i < count; i++) { owner(`jvm-${i}`).tasks.push(task.path); loads[i]! += seconds(task.path) / count; }
    } else owner(place(task.path, task.kind)).tasks.push(task.path);
  }
  for (const leg of direct) owner(place(`:${leg}`, "ladder")).direct.push(leg);
  // Every selected executable task is either an obligation or an input of one.
  const covered = new Set(obligations.flatMap((task) => [task.path, ...dependencies(task.path)]));
  for (const task of actions) if (!covered.has(task.path)) throw new Error(`Unowned task ${task.path}`);
  const packaged = owner("packaged");
  if (full) {
    const absent = JOURNEYS.filter(task => !packaged.tasks.includes(task));
    if (absent.length) throw new Error(`Missing required journey legs: ${absent.join(", ")}`);
  }
  packaged.cases = inventory(packaged.tasks, "linux");
  const mac = packaged.tasks.filter(task => task === ":envE2eMatrix" || task === ":e2eFullMatrix");
  workers.push({ id: "macos", tasks: [], direct: mac.map(task => task.slice(1)), cases: inventory(mac, "darwin") });
  return { workers, obligations: obligations.map((task) => task.path), sharded, discovery: byPath.has(":verifyTestDiscovery") };
}

/** What ci.init.gradle writes beside a JVM worker's receipt: the classes of a split suite it found, and those it ran. */
interface ClassShard { task: string; candidates: string[]; selected: string[]; index: number; count: number; }

/** The class partition of [task], read from the JVM workers' own receipt folders in worker order: worker jvm-N ran shard N,
 *  every worker found the same classes, and each class ran on one of them. */
export function classShards(task: string, receipts: readonly string[]): ClassShard[] {
  const shards = receipts.map((folder, index) => {
    const manifest = join(folder, "shards", `${task.replaceAll(":", "_")}.json`);
    if (!existsSync(manifest)) throw new Error(`Missing class shard ${index} of ${task}`);
    const shard = json(manifest) as ClassShard;
    if (shard.task !== task || shard.index !== index || shard.count !== receipts.length) throw new Error(`Wrong class shard ${index} of ${task}`);
    return shard;
  });
  const inventory = JSON.stringify(shards[0]!.candidates);
  if (shards.some((shard) => JSON.stringify(shard.candidates) !== inventory) || JSON.stringify(shards.flatMap((shard) => shard.selected).sort()) !== inventory) {
    throw new Error(`Incomplete class partition ${task}`);
  }
  return shards;
}

/** The uploaded receipts, plus the plan's own empty ones for workers that uploaded none. The macOS job runs its worker
 *  whenever its lane is selected, even when the plan gave that worker nothing, so both exist for it; the one from the
 *  job that ran is kept, and [verifyReceipts] still holds it to the plan. */
export function joinReceipts<T extends { receipt: Pick<Receipt, "worker"> }>(uploaded: T[], empty: T[]): T[] {
  const ran = new Set(uploaded.map(({ receipt }) => receipt.worker));
  return [...uploaded, ...empty.filter(({ receipt }) => !ran.has(receipt.worker))];
}

export function verifyReceipts(plan: Plan, receipts: Receipt[], candidate: string, digest: string): void {
  if (receipts.length !== plan.workers.length) throw new Error("Missing or extra worker receipts");
  const seen = new Set<string>();
  for (const receipt of receipts) {
    const worker = plan.workers.find((entry) => entry.id === receipt.worker);
    if (!worker || seen.has(receipt.worker)) throw new Error("Unknown or duplicate worker receipt");
    seen.add(receipt.worker);
    if (receipt.ok !== true || receipt.candidate !== candidate || receipt.plan !== digest) throw new Error(`Failed or stale worker ${receipt.worker}`);
    if (JSON.stringify(receipt.tasks) !== JSON.stringify(worker.tasks) || JSON.stringify(receipt.direct) !== JSON.stringify(worker.direct)) throw new Error(`Wrong ownership for ${receipt.worker}`);
    verifyCases(worker, receipt, plan.staged);
  }
}
