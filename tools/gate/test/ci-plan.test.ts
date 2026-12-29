import { macMatrix, shardCommand, splitJourneys } from "../src/ci/journey-shards.ts";
import { readLadder } from "../src/commands/hook.ts";
import { expect, test } from 'bun:test';
import { generateSpliceConventionMatrix } from '../../e2e/src/matrix/pict-generator.ts';
import { readRegistryKinds } from '../../e2e/src/lib/signin-registry.ts';
import { layout } from '../src/lib/repo.ts';
import { JVM_SHARDS, jvmLanes, partitionGraph, verifyReceipts, type TaskNode, type Receipt } from '../src/ci/plan.ts';
import measured from "../config/ci-task-durations.json";
const t=(path:string,deps:string[]=[],kind='task'):TaskNode=>({path,deps,kind,actions:true});
const graph=[t(':core:compileKotlin'),t(':core:compileTestKotlin',[':core:compileKotlin']),t(':core:test',[':core:compileTestKotlin'],'test'),t(':app:compileKotlin',[':core:compileKotlin']),t(':app:test',[':app:compileKotlin'],'test'),t(':app:shadowJar',[':app:compileKotlin']),t(':oracleReplay',[':app:shadowJar'],'ladder'),t(':consoleTests',[],'ladder'),t(':quality-architecture:test',[':core:compileTestKotlin'],'test'),t(':core:detekt',[],'verification'),t(':gateOfRecord',[':core:test',':app:test',':oracleReplay',':consoleTests',':quality-architecture:test',':core:detekt'],'aggregate')];
test('every selected task is executed or supplied as a dependency by independent owners, however many workers its tests fill',()=>{
 const plan=partitionGraph(graph,[],4);
 expect(plan.workers.find(w=>w.id==='architecture')?.tasks).toContain(':quality-architecture:test');
 expect(plan.workers.find(w=>w.id==='browser')?.tasks).toEqual([':consoleTests']);
 expect(plan.workers.find(w=>w.id==='packaged')?.tasks).toContain(':oracleReplay');
 const owners=plan.workers.flatMap(w=>w.tasks);
 for(const task of [':core:test',':app:test',':core:detekt',':oracleReplay',':consoleTests',':quality-architecture:test'])expect(owners).toContain(task);
 expect(plan.workers.filter(w=>w.id.startsWith('jvm-')).length).toBe(4);
  // A pull request gets as many JVM workers as its tests fill, and every test still has an owner.
  const everything = Object.keys(measured).map((path) => t(path, [], "test"));
  expect(jvmLanes(everything)).toBe(JVM_SHARDS);
  expect(jvmLanes([])).toBe(1);
  // Work of other workers fills no JVM worker, and neither does a test task with nothing to do.
  expect(jvmLanes([t(":quality-architecture:test", [], "test"), t(":consoleTests", [], "ladder"), { ...t(":app:test", [], "test"), actions: false }])).toBe(1);
  // A console asset runs a few classes of :app:test, not the suite.
  expect(jvmLanes([t(":app:test", [], "test")], new Set([":app:test"]))).toBe(1);
  let before = 1;
  for (let size = 1; size <= everything.length; size++) {
    const selected = everything.slice(0, size), lanes = jvmLanes(selected);
    expect(lanes).toBeGreaterThanOrEqual(before);
    before = lanes;
    const plan = partitionGraph(selected, [], lanes);
    const owners = plan.workers.filter((worker) => worker.id.startsWith("jvm-"));
    expect(owners).toHaveLength(lanes);
    for (const { path } of selected) {
      expect(owners.filter((worker) => worker.tasks.includes(path)), path).toHaveLength(plan.sharded.includes(path) ? lanes : 1);
    }
  }
});
test('bad dependency graphs refuse instead of dropping unknown obligations',()=>{
 expect(()=>partitionGraph([t(':a',[':missing'])],[],4)).toThrow();
 expect(()=>partitionGraph([t(':a',[':b']),t(':b',[':a'])],[],4)).toThrow();
 expect(()=>partitionGraph([t(':a'),t(':a')],[],4)).toThrow();
});
test('collector refuses missing duplicate failed or different-candidate receipts',()=>{
 const plan=partitionGraph(graph,[],4);
 const receipts:Receipt[]=plan.workers.map(w=>({worker:w.id,candidate:'sha',plan:'digest',ok:true,tasks:w.tasks,direct:w.direct}));
 expect(()=>verifyReceipts(plan,receipts,'sha','digest')).not.toThrow();
 expect(()=>verifyReceipts(plan,receipts.slice(1),'sha','digest')).toThrow();
 expect(()=>verifyReceipts(plan,[...receipts,receipts[0]!],'sha','digest')).toThrow();
 expect(()=>verifyReceipts(plan,[...receipts.slice(0,-1),receipts[0]!],'sha','digest')).toThrow(/duplicate/);
 expect(()=>verifyReceipts(plan,receipts.map((r,i)=>i? r:{...r,ok:false}),'sha','digest')).toThrow();
 expect(()=>verifyReceipts(plan,receipts,'other','digest')).toThrow();
 expect(()=>verifyReceipts(plan,receipts,'sha','stale')).toThrow();
});
test("only selected tasks incur cases, with both host inventories and separate recoveries", () => {
  expect(partitionGraph(graph, [], 1).workers.flatMap(w => w.cases ?? [])).toEqual([]);
  const plan = partitionGraph([":envE2eMatrix", ":e2eFullMatrix", ":accountJourneys", ":modClientJourney"].map(p => t(p, [], "ladder")), [], 1);
  const cases = (id: string) => plan.workers.find(w => w.id === id)!.cases!;
  const linux = cases("packaged"), mac = cases("macos");
  const rows = generateSpliceConventionMatrix().map((_, i) => "host." + i);
  for (const inventory of [linux, mac]) {
    expect(inventory.filter(c => c.id.startsWith("host.")).map(c => c.id)).toEqual(rows);
    for (const id of ["H1a", "H2a", "H3a", "H5a", "H5a.codex-blank", "H5a.codex-explicit"]) {
      expect(inventory.map(c => c.id)).toContain(id);
    }
  }
  expect(linux.find(c => c.id === "M1")?.isolation).toBe("browser");
  expect(mac.find(c => c.id === "macos.native")?.isolation).toBe("macos-disposable");
  expect(mac.find(c => c.id === "macos.linked-java")?.isolation).toBe("portable");
  expect(mac.some(c => c.isolation === "linux-systemd")).toBe(false);
  for (const id of ["H4a", "H4a.gemini", "H4b.reject", "H4b.auto", "H4b.manual", "H4b.auto.nonsocket", "H6a", "H6a.recut", "hub"]) {
    expect(linux.find(c => c.id === id)?.isolation).toBe("linux-systemd");
  }
  const e2eFull = readLadder(layout().repoRoot).find(l => l.task === "e2eFullMatrix");
  expect(e2eFull?.inputs).toContain("integrations/providers/antigravity/src/main/**");
  for (const profile of readRegistryKinds(layout().repoRoot)) {
    for (const action of ["A1", "A7"]) expect(linux.map(c => c.id)).toContain(action + "." + profile);
  }
});

test("a full gate cannot quietly drop an entire journey leg from the graph", () => {
  expect(() => partitionGraph([t(":envE2eMatrix", [], "ladder"), t(":gateOfRecord", [":envE2eMatrix"], "aggregate")], [], 1, new Set(), true)).toThrow(/e2eFullMatrix/);
});

test("green workers cannot mask missing, duplicate, failed, misattributed or stale case results", () => {
  const plan = partitionGraph([t(":envE2eMatrix", [], "ladder")], [], 1);
  const artifacts = { jar: "a".repeat(64), launcher: "b".repeat(64), installer: "c".repeat(64) };
  const receipts: Receipt[] = plan.workers.map(({ id: worker, tasks, direct, cases }) => ({
    worker, tasks, direct, ok: true, candidate: "sha", plan: "digest",
    buildFingerprint: "e".repeat(64), artifacts, results: cases?.map(c => ({
      ...c, worker, artifacts, candidate: "sha", plan: "digest", status: "passed" as const, phase: "complete" as const,
    })),
  }));
  const verify = () => verifyReceipts(plan, receipts, "sha", "digest");
  expect(verify).not.toThrow();
  plan.staged = {
    buildFingerprint: "e".repeat(64), "splice-launch": artifacts.launcher, "install.sh": artifacts.installer,
    "splice-linux-amd64.jar": artifacts.jar, "splice-darwin-aarch64.jar": artifacts.jar,
  };
  expect(verify).not.toThrow();
  plan.staged.buildFingerprint = "0".repeat(64);
  expect(verify).toThrow(/fingerprint/);
  plan.staged.buildFingerprint = "e".repeat(64);
  plan.staged["splice-linux-amd64.jar"] = "f".repeat(64);
  expect(verify).toThrow(/splice-linux-amd64/);
  plan.staged["splice-linux-amd64.jar"] = artifacts.jar;
  // The launcher and installer a worker ran are the accepted ones too, on every host: a source copy is another build.
  for (const name of ["splice-launch", "install.sh"]) {
    const accepted = plan.staged[name]!;
    plan.staged[name] = "0".repeat(64);
    expect(verify, name).toThrow(new RegExp(name.replace(".", "\\.")));
    plan.staged[name] = accepted;
  }
  delete plan.staged["splice-darwin-aarch64.jar"];
  expect(verify).toThrow(/splice-darwin/);
  delete plan.staged;
  const receipt = receipts.find(r => r.worker === "packaged")!;
  const first = receipt.results![0]!;
  expect(first.id).toBe("H1a");
  const original = receipt.results!;
  for (const patch of [
    { status: "blocked" }, { status: "failed" }, { status: "unsupported" }, { status: "skipped" },
    { seed: "other" }, { candidate: "other" }, { plan: "old" }, { worker: "macos" }, { platform: "darwin" },
    { isolation: "portable" }, { id: "unknown" }, { phase: "start" },
    { artifacts: { ...artifacts, jar: "d".repeat(64) } },
  ]) {
    receipt.results = [Object.assign({}, first, patch), ...original.slice(1)];
    expect(verify, JSON.stringify(patch)).toThrow();
  }
  receipt.results = [...original, first];
  expect(verify).toThrow(/duplicate/i);
  receipt.results = original.slice(1);
  expect(verify).toThrow(/H1a/);
  delete receipt.results;
  expect(verify).toThrow(/H1a/);
});

test('generated task graphs retain every terminal action and use acyclic prerequisites',()=>{
 for(let size=1;size<35;size++){
  const tasks=Array.from({length:size},(_,i)=>t(`:m${i}:custom`,Array.from({length:i},(_,j)=>j).filter(j=>(j+i)%3===0).map(j=>`:m${j}:custom`)));
  const plan=partitionGraph(tasks,[],4),owned=new Set(plan.workers.flatMap(w=>w.tasks));
  const reached=new Set<string>();const visit=(id:string)=>{if(reached.has(id))return;reached.add(id);for(const d of tasks.find(t=>t.path===id)!.deps)visit(d);};for(const id of owned)visit(id);
  expect([...reached].sort()).toEqual(tasks.map(t=>t.path).sort());
 }
});

test("split journeys cover the same cases and ladder files exactly once, except the split systemd, convention and install files", () => {
  const legs = ["envE2eMatrix", "e2eFullMatrix", "accountJourneys", "modClientJourney"];
  const plan = partitionGraph(legs.map(leg => t(":" + leg, [], "ladder")), [], 1);
  const allCases = () => plan.workers.flatMap(w => w.cases ?? []).map(c => JSON.stringify(c)).sort();
  const expected = allCases();
  splitJourneys(plan);
  expect(allCases()).toEqual(expected);
  for (const platform of ["macos", "packaged"]) {
    const rows = (suffix: string) => plan.workers.find(w => w.id === platform + "-" + suffix)!.cases!.map(c => c.id);
    expect(rows("install")).toEqual(["H1a"]);
    expect(rows("fresh")).toContain("H1a.recut");
  }
  expect(plan.workers.find(w => w.id === "packaged-transitions")!.cases!.map(c => c.id)).toEqual(["H2a", "H3a"]);
  const { include } = macMatrix(["portable", "packaged"], plan.workers);
  expect(include.filter(row => row.convention)).toHaveLength(0);
  expect(include.filter(row => row.lane !== "portable").map(row => row.worker).sort())
    .toEqual(["macos-fresh", "macos-host", "macos-install", "macos-matrix"]);
  // Main has one Mac lane: it takes the host journeys, and the others get a worker each.
  expect(macMatrix(["all"], plan.workers).include.map(row => row.worker).sort())
    .toEqual(["macos-fresh", "macos-host", "macos-install", "macos-matrix"]);
  for (const mac of [false, true]) {
    for (const leg of readLadder(layout().repoRoot).filter(l => ["envE2eMatrix", "e2eFullMatrix"].includes(l.task))) {
      const owners = plan.workers.filter(w => mac ? w.direct.includes(leg.task) : w.tasks.includes(":" + leg.task));
      const files = owners.flatMap(w => shardCommand(w, leg.task, leg.command).slice(2));
      for (const file of leg.command.slice(2)) {
        const splitFile = file.endsWith("/env-e2e.test.ts") || (!mac && file.endsWith("/convention-matrix.test.ts"));
        const count = file.endsWith("/systemd-supervisor-e2e.test.ts") ? mac ? 0 : 7 : splitFile ? 2 : 1;
        expect(files.filter(path => path === file)).toHaveLength(count);
      }
    }
  }
  for (const worker of plan.workers.filter(w => w.tasks.includes(":accountJourneys"))) {
    const profiles = (action: string) => worker.cases!.filter(c => c.id.startsWith(action)).map(c => c.seed).sort();
    expect(profiles("A1.").length, worker.id).toBeGreaterThan(0);
    expect(profiles("A7."), worker.id).toEqual(profiles("A1."));
  }
});

test("PRs without full journeys and release calls still run a standalone Mac matrix", () => {
  for (const lanes of [["portable"], ["packaged"], ["portable", "packaged"], ["all"]]) {
    expect(macMatrix(lanes, []).include.filter(row => row.convention)).toHaveLength(1);
  }
});
