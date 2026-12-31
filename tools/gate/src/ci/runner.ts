import { hostedCompiler } from "../../../lib/hosted-compiler.ts";
import { macMatrix, splitJourneys, shardCommand } from "./journey-shards.ts";
import { dockerLanes, macLanes } from "./platforms.ts";
import { randomUUID } from "node:crypto";
import { artifactHashes, readJourneyResults, type JourneyContext } from "../../../e2e/src/matrix/journey-results.ts";
import { jarFingerprint } from "../../../e2e/test/recut-rehearsal.ts";
import { stagedJourneyJar } from "../../../release/src/commands/accept.ts";
import { SHIM_RELATIVE } from "../../../release/src/lib/shim.ts";
import { hostJar, verifyArtifacts, verifyCases, type StagedAssets } from "./journeys.ts";
import { existsSync, mkdirSync, readFileSync, copyFileSync, appendFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { readLadder, runDirectLegs } from "../commands/hook.ts";
import { ciChanges, ciSelection } from "../lib/ci-selection.ts";
import { CONSOLE_JVM, hasConsoleJvm } from "../lib/console-assets.ts";
import { layout } from "../lib/repo.ts";
import { runUnderSlot } from "../lib/slot.ts";
import { dropOldest, files, hash, json, safePath, save } from "./files.ts";
import { JVM_SHARDS, classShards, jvmLanes, partitionGraph, joinReceipts, verifyReceipts, type Plan, type Receipt, type TaskNode } from "./plan.ts";

interface CandidatePlan extends Plan { candidate: string; digest: string; main: boolean; graph: TaskNode[]; consoleJvm: boolean; }
export interface FileRecord { path: string; hash: string; }
export interface WorkerReceipt extends Receipt { files: FileRecord[]; products?: FileRecord[]; }
const PRODUCTS = ["app/build/libs/app-all.jar", "app/src/main/dist/bin/splice-launch", "integrations/mcp-hub/build/bin/linuxX64/holderReleaseExecutable/splice-mcp-holder.kexe", "integrations/mcp-hub/build/bin/linuxX64/frontReleaseExecutable/splice-mcp-front.kexe"];
// What `release verify` reads beyond the built jar: the installer, the launcher, the release workflow and the release
// tooling. A pull request that changes one of them runs the rehearsal, as every push to main does. Until Nov 13, 2026 it
// ran on main only: a pull request changed which jar install.sh takes under green checks (#552), and the rehearsal
// failed on main through the nine merges after it before anyone read it.
const REHEARSAL_INPUTS = ["install.sh", "app/src/main/dist/bin/splice-launch", ".github/workflows/release.yml"];
const rehearsalInput = (path: string) => REHEARSAL_INPUTS.includes(path) || path.startsWith("tools/release/");
// The plan names its JVM workers, so workers and the collector split by the count the plan was made with.
const shardCount = (plan: Plan) => plan.workers.filter((worker) => worker.id.startsWith("jvm-")).length;
const root = () => layout().repoRoot;
const location = () => join(root(), ".ci", "plan.json");
const sha = () => {
  const result = Bun.spawnSync(["git", "rev-parse", "HEAD"], { cwd: root() });
  if (result.exitCode !== 0) throw new Error("Cannot bind candidate");
  return result.stdout.toString().trim();
};
// C1-only startup cuts JDK 21's code cache to 48 MiB. Keep its normal 240 MiB reservation
// for a cold PR graph, which compiles the build plugins and needs room for method adapters.
const PLAN_JVM = "-Xmx1536m -XX:MaxMetaspaceSize=512m -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=240m";
// The dry run builds the plugins and the classes job compiles the commit. Workers get only that output, never cached checks.
const gradle = (args: string[], env: Record<string,string> = {}) => runUnderSlot({
  layout: layout(), label: "ci-partition",
  args: ["--build-cache", "--no-configuration-cache", "--console=plain", "--continue",
    ...(env.SPLICE_CI_GRAPH && ["pull_request", "merge_group"].includes(process.env.GITHUB_EVENT_NAME ?? "")
      ? ["-Dorg.gradle.jvmargs=" + PLAN_JVM,
         "-Pkotlin.daemon.jvmargs=" + PLAN_JVM] : []), ...args],
  env: { ...env, SPLICE_CI_ROOT: root() },
});
function stagedAssets(): StagedAssets | undefined {
  const raw = process.env.SPLICE_CI_STAGED;
  if (!raw) {
    if (process.env.GITHUB_REF === "refs/heads/prod") throw new Error("Missing accepted release checksums");
    return undefined;
  }
  const assets = JSON.parse(raw) as StagedAssets;
  if (!assets["sha256sums.txt"]) throw new Error("No accepted release manifest");
  return assets;
}
const planRead = (): CandidatePlan => {
  const plan = json(location()) as CandidatePlan;
  const { digest, ...body } = plan;
  if (hash(JSON.stringify(body)) !== digest || plan.candidate !== sha()) throw new Error("Stale or corrupt candidate plan");
  if (JSON.stringify(plan.staged) !== JSON.stringify(stagedAssets())) throw new Error("Stale release bundle");
  return plan;
};

// One whole compile with its tests is 53 MB (Dec 27, 2026). A pull request's next push adds what it recompiles.
const KEPT_CLASSES = 200 * 1024 * 1024;
/** Compiles every module's main and fixture classes once, and with [tests] its tests, for the build cache each worker of
 *  the run reads. Until Dec 26, 2026 all 27 workers of a pull request compiled the same 52 modules, 2.5 to 4 minutes each. */
export const compileClasses = (tests: boolean): Promise<number> => {
  dropOldest(join(root(), ".ci", "plugins"), KEPT_CLASSES);
  return gradle(["-I", "tools/gate/ci.init.gradle", "classes", "testFixturesClasses", ...(tests ? ["testClasses"] : [])], { SPLICE_CI_CLASSES: "1" });
};


/** A worker that runs a module's Kotlin tests, so it waits for the tests' classes: the JVM workers, and the packaged
 *  worker for :app:codeModePackagedTest. */
export const runsKotlinTests = (worker: string): boolean => worker.startsWith("jvm-") || worker === "packaged";

export async function prepare(base?: string): Promise<number> {
  const main = base === undefined;
  const diff = base === undefined ? undefined : ciChanges(root(), base);
  const changed = diff?.changed;
  const scope = diff && ciSelection(root(), diff.changed, diff.comments);
  const tasks = scope ? [...scope.gradle] : ["gateOfRecord"];
  const graphPath = join(root(), ".ci", "graph.json");
  let graph: TaskNode[] = [];
  if (tasks.length) {
    const rc = await gradle(["-I", "tools/gate/ci.init.gradle", "--dry-run", ...tasks], { SPLICE_CI_GRAPH: graphPath });
    if (rc !== 0) return rc;
    graph = json(graphPath) as TaskNode[];
    if (!graph.length) throw new Error("Selected Gradle tasks produced no graph");
  }
  // Included-build tasks are a separate Gradle graph, not root subproject nodes.
  const external = main ? ["build-logic:test", "build-logic:detekt", "build-logic:ktlintCheck"] : tasks.filter((task) => task.startsWith("build-logic:"));
  const consoleJvm = hasConsoleJvm(tasks);
  const narrowed = consoleJvm ? new Set([":app:test"]) : undefined;
  const plan = partitionGraph(graph, scope?.direct.map((leg) => leg.task) ?? [], main ? JVM_SHARDS : jvmLanes(graph, narrowed), narrowed, main);
  const staged = stagedAssets();
  // A release runs its journeys on the one accepted package. Main ran them in one line until Dec 26, 2026, and that
  // worker ended last in 30 of 31 runs, at 29 minutes, with every other worker done by minute 20.
  if (!staged) splitJourneys(plan);
  if (!main) {
    // Direct legs have no Gradle prerequisites. In run 51905145678 they added
    // another 75 seconds after the source worker finished its last Gradle task.
    const source = plan.workers.find(w => w.id === "source")!;
    if (source.direct.length) plan.workers.push({ id: "direct", tasks: [], direct: source.direct.splice(0) });
  }
  plan.workers.find((worker) => worker.id === "source")!.tasks.push(...external);
  if (changed === undefined || changed.some(rehearsalInput)) plan.workers.push({ id: "rehearsal", tasks: [], direct: [] });
  const attempt = randomUUID();
  const body = { ...plan, candidate: sha(), main, graph, consoleJvm, staged, attempt };
  const bound = { ...body, digest: hash(JSON.stringify(body)) };
  save(location(), bound);
  const active = plan.workers.filter((worker) => worker.tasks.length || worker.direct.length || worker.id === "rehearsal");
  // Inactive workers still have explicit receipts, written here and checked by the collector.
  const empty = join(root(), ".ci", "empty");
  for (const previous of files(empty)) {
    if (!previous.endsWith("/receipt.json")) throw new Error("Unexpected file in generated empty receipts");
  }
  rmSync(empty, { recursive: true, force: true });
  for (const worker of plan.workers.filter((entry) => !active.includes(entry))) save(join(root(), ".ci", "empty", worker.id, "receipt.json"), { ...worker, worker: worker.id, candidate: body.candidate, plan: bound.digest, ok: true, files: [] });
  const include = active.filter(w => !w.id.startsWith("macos")).map(({ id, cases }) => ({
    worker: id,
    previous: cases?.some(c => c.id === "H6a") ?? false,
    browser: id.startsWith("pages") || (cases?.some(c => c.isolation === "browser") ?? false),
  }));
  const macos = macMatrix(macLanes(changed, diff?.comments), active);
  if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, `macos=${JSON.stringify(macos)}\ndocker=${JSON.stringify(dockerLanes(changed))}\nmatrix=${JSON.stringify({ include: include.filter(({ worker }) => !runsKotlinTests(worker)) })}\n` +
    `tests=${JSON.stringify({ include: include.filter(({ worker }) => runsKotlinTests(worker)) })}\n`);
  console.log(JSON.stringify({ workers: active.map((worker) => worker.id), selectedTasks: graph.length, obligations: plan.obligations.length }));
  if (staged) {
    const supported = new Set<string>(Object.values(hostJar));
    const unsupported = Object.keys(staged).filter(name => /^splice-.*\.jar$/.test(name) && !supported.has(name));
    console.log(JSON.stringify({ journeyPackages: hostJar, universal: "sign-in only", unsupported,
      reason: "No native journey worker for these platform packages" }));
  }
  return 0;
}

function journeyContext(plan: CandidatePlan, worker: string, hub: boolean): JourneyContext {
  const platform = worker.startsWith("macos") ? "darwin" : "linux";
  if (process.platform !== platform || process.arch !== (platform === "linux" ? "x64" : "arm64")) {
    throw new Error(`Unsupported host for ${worker} journeys: ${process.platform}/${process.arch}`);
  }
  const stage = join(root(), ".ci/staged");
  const binaries = plan.staged ? stage : join(root(), "tools/release/mcp-hub");
  return {
    worker, candidate: plan.candidate, plan: plan.digest,
    file: join(root(), ".ci", `cases-${randomUUID()}.jsonl`),
    jar: plan.staged ? stagedJourneyJar(stage, plan.staged, platform) : join(root(), PRODUCTS[0]!),
    launcher: plan.staged ? join(stage, "splice-launch") : join(root(), SHIM_RELATIVE),
    installer: join(plan.staged ? stage : root(), "install.sh"),
    ...(hub ? { front: join(binaries, "splice-mcp-front"), holder: join(binaries, "splice-mcp-holder") } : {}),
  };
}

/** The worker's own test and ladder tasks have to run: a task Gradle skipped (its onlyIf said no, or it is disabled) proves nothing.
 *  Up to date, from the cache and no source are Gradle's own verdicts. The other checks may be skipped: ktlint's report tasks
 *  are, for a source set that holds nothing to report. */
function requireExecuted(trace: string, tasks: readonly string[], graph: readonly TaskNode[]): void {
  const rows = readFileSync(trace, "utf8").split("\n").filter(Boolean).map((line) => JSON.parse(line) as { path: string; skipped: string | null });
  const outcomes = new Map(rows.map(({ path, skipped }) => [path, skipped]));
  for (const task of tasks) {
    const outcome = outcomes.get(task);
    const mustRun = ["test", "ladder"].includes(graph.find(({ path }) => path === task)?.kind ?? "");
    if (outcome === undefined || (mustRun && outcome === "SKIPPED")) throw new Error(`Worker did not execute ${task}${outcome ? `: ${outcome}` : ""}`);
  }
}

export async function execute(id: string): Promise<number> {
  const plan = planRead();
  if (plan.main && process.env.GITHUB_ACTIONS !== "true") throw new Error("Main CI workers require the fresh checkout of an Actions runner; a local tree holds other builds' output");
  const worker = plan.workers.find((entry) => entry.id === id);
  if (!worker) throw new Error(`Unknown worker ${id}`);
  const output = join(root(), ".ci", "out", id), records: FileRecord[] = [];
  mkdirSync(output, { recursive: true });
  // Every Test task has one owner, or one for each class of a split suite. A worker answers for the reports of its own tasks,
  // in the directories Gradle exported, and starts without an earlier build's.
  const reports = plan.graph.flatMap((task) => task.reports && worker.tasks.includes(task.path) ? [safePath(root(), task.reports)] : []);
  for (const directory of reports) rmSync(directory, { recursive: true, force: true });
  let ok = false;
  let context: JourneyContext | undefined;
  try {
    let rc = 0;
    const env: Record<string,string> = {};
    if (worker.cases?.length) {
      context = journeyContext(plan, id, worker.cases.some(c => c.id === "hub"));
      context.cases = worker.cases;
      const previous = process.env.SPLICE_E2E_PREVIOUS_STABLE_DIR;
      if (previous && worker.cases.some(c => c.id === "H6a")) context.previousManifest = join(previous, "sha256sums.txt");
      // Only the jar was checked above. The launcher, installer and hub binaries come out of the same downloaded folder,
      // and a Mac's native installer is the one a person runs: none of them may be the source tree's or another build's.
      if (plan.staged) verifyArtifacts(worker, artifactHashes(context), plan.staged);
      env.SPLICE_CI_JOURNEYS = JSON.stringify(context);
      if (id.startsWith("packaged-")) {
        const rows = readLadder(root()).filter(row => worker.tasks.includes(":" + row.task) &&
          ["envE2eMatrix", "e2eFullMatrix"].includes(row.task));
        env.SPLICE_CI_COMMANDS = JSON.stringify(Object.fromEntries(rows.map(row =>
          [row.task, shardCommand(worker, row.task, row.command)])));
      }
    }
    if (id.startsWith("macos")) {
      // The disposable job already built the jar. Use the selected ladder commands, excluding
      // the Linux user-manager fixture rather than treating its skips as macOS successes.
      for (const name of worker.direct) {
        const row = readLadder(root()).find(leg => leg.task === name);
        if (!row) throw new Error(`Unknown macOS journey leg ${name}`);
        const args = shardCommand(worker, name, row.command);
        const child = Bun.spawn(args, { cwd: root(), env: { ...Bun.env, ...env }, stdout: "inherit", stderr: "inherit" });
        if (await child.exited !== 0) rc = 1;
      }
    } else if (id === "rehearsal") {
      const child = Bun.spawn(["bun", "tools/release", "verify"], { cwd: root(), stdout: "inherit", stderr: "inherit" });
      rc = await child.exited;
    } else {
      const excluded = plan.obligations.filter((task) => !worker.tasks.includes(task));
      const shardTasks = worker.tasks.filter((task) => plan.sharded.includes(task));
      if (shardTasks.length) {
        const shardFile = join(root(), ".ci", "shard.json");
        const weightsFile = join(root(), "tools/gate/config/ci-test-durations.json");
        save(shardFile, { tasks: shardTasks, index: Number(id.slice(4)), count: shardCount(plan), weights: existsSync(weightsFile) ? json(weightsFile) : {}, output: join(output, "shards") });
        env.SPLICE_CI_SHARDS = shardFile;
      }
      const trace = join(output, "tasks.jsonl"); env.SPLICE_CI_TRACE = trace;
      // Gradle appends to it, so an earlier attempt's rows would answer for this one.
      writeFileSync(trace, "");
      if (worker.tasks.length) {
        // Parallel app and test compilations share one Kotlin daemon. The local 1536 MiB
        // default exhausted its heap on a hosted JVM shard before tests could finish.
        const compiler = process.env.GITHUB_ACTIONS === "true" && id.startsWith("jvm-")
          ? [hostedCompiler]
          : [];
        rc = await gradle(["-I", "tools/gate/ci.init.gradle", "--profile", ...compiler,
          ...worker.tasks.flatMap((task) => plan.consoleJvm && task === ":app:test" ? CONSOLE_JVM : [task]),
          ...excluded.flatMap((task) => ["-x", task])], env);
        if (rc === 0) requireExecuted(trace, worker.tasks.filter((task) => !task.startsWith("build-logic:")), plan.graph);
      }
      const legs = readLadder(root()).filter((leg) => worker.direct.includes(leg.task));
      if (legs.length !== worker.direct.length) throw new Error("Direct-leg inventory changed");
      const failed = await runDirectLegs(root(), legs);
      if (failed.length) rc = 1;
    }
    ok = rc === 0;
    return rc;
  } finally {
    for (const file of reports.flatMap(files).filter((path) => path.endsWith(".xml"))) {
      const path = relative(root(), file), dest = safePath(join(output, "reports"), path);
      mkdirSync(dirname(dest), { recursive: true }); copyFileSync(file, dest); records.push({ path, hash: hash(readFileSync(file)) });
    }
    const products: FileRecord[] = [];
    if (plan.main && ok && (id === "packaged" || id === "native")) {
      for (const path of PRODUCTS.filter((path) => (id === "packaged") === path.startsWith("app/"))) {
        const file = safePath(root(), path), dest = safePath(join(output,"products"),path);
        if (!existsSync(file)) { ok = false; break; }
        mkdirSync(dirname(dest), { recursive:true }); copyFileSync(file,dest); products.push({path,hash:hash(readFileSync(file))});
      }
    }
    const results = context ? readJourneyResults(context.file) : [];
    const artifacts = context && existsSync(context.jar) ? artifactHashes(context) : undefined;
    const receipt: WorkerReceipt = {
      worker: id, candidate: plan.candidate, plan: plan.digest, ok, tasks: worker.tasks, direct: worker.direct,
      files: records, products, artifacts, results,
      buildFingerprint: context && ok ? await jarFingerprint(context.jar) : undefined,
    };
    save(join(output, "receipt.json"), receipt);
    if (ok) verifyCases(worker, receipt, plan.staged);
    if (plan.main && (id === "packaged" || id === "native") && products.length !== 2) throw new Error(`Missing main products from ${id}`);
  }
}

/** Every Linux worker that ran a journey built its own jar from the one commit. The journeys prove a package only when
 *  those jars are the same bytes, and on main the bytes that are kept. */
export function sameJar(receipts: readonly WorkerReceipt[], kept?: readonly FileRecord[]): void {
  const ran = receipts.filter(({ worker, results }) => worker.startsWith("packaged") && results?.length);
  const product = (path: string) => kept?.find((item) => item.path === path)?.hash;
  const jar = kept ? product(PRODUCTS[0]!) : ran[0]?.artifacts?.jar;
  const launcher = kept ? product(SHIM_RELATIVE) : ran[0]?.artifacts?.launcher;
  for (const { worker, artifacts } of ran) {
    if (!artifacts || artifacts.jar !== jar || artifacts.launcher !== launcher) {
      throw new Error(`Packaged cases of ${worker} did not run on ${kept ? "the retained products" : "the same package as the others"}`);
    }
  }
}

export async function collect(directory: string): Promise<number> {
  const plan = planRead();
  const read = (from: string) => files(from).filter((file) => file.endsWith("/receipt.json")).map((path) => ({ path, receipt: json(path) as WorkerReceipt }));
  const joined = joinReceipts(read(resolve(directory)), read(join(root(), ".ci", "empty")));
  const paths = joined.map(({ path }) => path);
  const receipts = joined.map(({ receipt }) => receipt);
  verifyReceipts(plan, receipts, sha(), plan.digest);
  const kept = receipts.find(({ worker }) => worker === "packaged")?.products ?? [];
  if (!plan.staged) sameJar(receipts, plan.main ? kept : undefined);
  for (const receipt of receipts) {
    if (receipt.results?.length) console.log(JSON.stringify({ worker: receipt.worker, buildFingerprint: receipt.buildFingerprint, results: receipt.results }));
  }
  const copied = new Map<string,string>(), productPaths = new Set<string>();
  for (let i=0;i<paths.length;i++) {
    const receipt = receipts[i]!, from = dirname(paths[i]!);
    for (const item of receipt.products ?? []) {
      if (!PRODUCTS.includes(item.path) || productPaths.has(item.path)) throw new Error("Unknown or duplicate build product");
      const input=safePath(join(from,"products"),item.path), content=readFileSync(input);
      if(hash(content)!==item.hash)throw new Error("Build product digest mismatch");
      const dest=safePath(root(),item.path);mkdirSync(dirname(dest),{recursive:true});copyFileSync(input,dest);productPaths.add(item.path);
    }
    for (const item of receipt.files) {
      if (!/\/build\/test-results\/.+\.xml$/.test(item.path)) throw new Error("Unexpected report path");
      const content = readFileSync(safePath(join(from, "reports"), item.path));
      if (hash(content) !== item.hash) throw new Error("Report digest mismatch");
      if (copied.has(item.path) && copied.get(item.path) !== item.hash) throw new Error(`Conflicting test report ${item.path}`);
      copied.set(item.path,item.hash);
      const dest = safePath(root(),item.path); mkdirSync(dirname(dest),{recursive:true}); copyFileSync(safePath(join(from,"reports"),item.path),dest);
    }
  }
  if(plan.main&&PRODUCTS.some(path=>!productPaths.has(path)))throw new Error("Incomplete main product inventory");
  const jvm = Array.from({ length: shardCount(plan) }, (_, index) => dirname(paths[receipts.findIndex(({ worker }) => worker === `jvm-${index}`)]!));
  for (const task of plan.sharded) classShards(task, jvm);
  if (plan.discovery) {
    // All producers were checked above and their same-candidate XML restored. Run the
    // existing discovery implementation without repeating its producer tasks.
    const tests=plan.graph.filter(task=>task.kind==='test').map(task=>task.path);
    const rc=await gradle(["-I", "tools/gate/ci.init.gradle", "verifyTestDiscovery",...tests.flatMap(task=>["-x",task])]);
    if(rc!==0)return rc;
  }
  console.log(`GATE: PASS — ${receipts.length} exact-candidate worker receipts; ${copied.size} test reports`);
  return 0;
}
