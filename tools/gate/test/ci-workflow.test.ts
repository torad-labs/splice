import {expect,test} from 'bun:test';
import {existsSync,mkdirSync,mkdtempSync,readFileSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname,join} from 'node:path';
import {layout} from '../src/lib/repo.ts';
import { macMatrix, splitJourneys } from '../src/ci/journey-shards.ts';
import { partitionGraph, verifyReceipts, type Receipt } from '../src/ci/plan.ts';
import { macLanes } from '../src/ci/platforms.ts';
import { gradleModules } from '../src/lib/modes.ts';
const workflow=Bun.YAML.parse(readFileSync(join(layout().repoRoot,'.github/workflows/ci.yml'),'utf8')) as {jobs:Record<string,any>};
test('the required gate joins all worker results without advisory workflows, and every check main requires reports on every pull request',()=>{
 expect(workflow.jobs.gate.needs).toEqual(['plan','workers','test-workers','macos']);
 expect(workflow.jobs.gate.if).toContain('!cancelled()');
 expect(workflow.jobs.workers.strategy['fail-fast']).toBe(false);
 expect(workflow.jobs['test-workers'].strategy['fail-fast']).toBe(false);
 expect(workflow.jobs['test-workers'].needs).toEqual(['plan','test-classes']);
 expect(workflow.jobs['test-workers'].steps).toEqual(workflow.jobs.workers.steps);
 expect(workflow.jobs.workers.needs).toEqual(['plan','classes']);
 expect(workflow.jobs.macos.needs).toEqual(["plan", "classes"]);
 expect(workflow.jobs.macos.steps.some((s: { run?: string }) => s.run === 'bun tools/gate ci worker "$WORKER"')).toBe(true);
 expect(workflow.jobs.macos.strategy['fail-fast']).toBe(false);
  const required = { "ci.yml": ["gate"], "codeql.yml": ["codeql-java-kotlin", "codeql-javascript-typescript"], "dependency-review.yml": ["dependency-review"] };
  for (const [file, names] of Object.entries(required)) {
    const { on, jobs } = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows", file), "utf8")) as { on: Record<string, unknown>; jobs: Record<string, any> };
    // A filtered-out workflow leaves its required checks pending forever, so none of these may have a filter.
    expect(Object.keys(on), file).toContain("pull_request");
    expect(on.pull_request, file).toBeNull();
    // A matrix job that is skipped reports under its unexpanded name, so a job that names its checks by matrix never skips.
    const reported = Object.entries(jobs).flatMap(([id, job]) => job.strategy
      ? job.if ? [] : job.strategy.matrix.include?.map((row: { language: string }) => job.name.replace("${{ matrix.language }}", row.language)) ?? []
      : [job.name ?? id]);
    for (const name of names) expect(reported, file).toContain(name);
  }
});
test("a pull request is excused from the Kotlin analysis only when it changes nothing that analysis compiles", () => {
  const { jobs } = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows/codeql.yml"), "utf8")) as { jobs: { analyze: { steps: { id?: string; if?: string; run?: string }[] } } };
  const look = jobs.analyze.steps.find((step) => step.id === "kotlin")!;
  expect(look.if).toContain("github.event_name == 'pull_request'");
  const scratch = mkdtempSync(join(tmpdir(), "codeql-paths-")), root = join(scratch, "repo"), output = join(scratch, "output");
  mkdirSync(root);
  const git = (...args: string[]) => {
    const ran = Bun.spawnSync(["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", ...args], { cwd: root });
    if (ran.exitCode !== 0) throw new Error(ran.stderr.toString());
  };
  const excused = (...paths: string[]) => {
    git("checkout", "-q", "-B", "feature", "main");
    for (const path of paths) { mkdirSync(dirname(join(root, path)), { recursive: true }); writeFileSync(join(root, path), "changed\n"); }
    git("add", "-A"); git("commit", "-qm", "change");
    git("checkout", "-q", "-B", "merge", "main"); git("merge", "-q", "--no-ff", "-m", "merge", "feature");
    writeFileSync(output, "");
    const ran = Bun.spawnSync(["bash", "-eo", "pipefail", "-c", look.run!], { cwd: root, env: { ...process.env, GITHUB_OUTPUT: output, GITHUB_STEP_SUMMARY: "/dev/null" } });
    expect(ran.exitCode, ran.stderr.toString()).toBe(0);
    return readFileSync(output, "utf8") === "unchanged=true\n";
  };
  try {
    git("init", "-qb", "main"); git("commit", "-q", "--allow-empty", "-m", "base");
    expect(excused("README.md", "docs/a.md", "tools/gate/index.ts", "app/src/test/kotlin/A.kt", "app/src/main/resources/console/a.js")).toBe(true);
    for (const path of ["app/src/main/kotlin/A.kt", "gradle/libs.versions.toml", "build.gradle.kts", "features/desktop/mods/desktoppeers/src/A.kt", ".github/workflows/codeql.yml", "new/x"]) {
      expect(excused("README.md", path), path).toBe(false);
    }
    // No module and no Kotlin source folder a module names may sit under a path the step leaves out.
    const { repoRoot } = layout();
    const modules = ["build-logic", ...gradleModules(repoRoot).map(({ dir }) => dir)];
    expect(modules.length).toBeGreaterThan(40);
    const named = modules.flatMap((dir) => {
      const script = join(repoRoot, dir, "build.gradle.kts");
      return existsSync(script) ? [...readFileSync(script, "utf8").matchAll(/\bkotlin\.srcDir\("([^"]+)"\)/g)].map((found) => `${dir}/${found[1]}`) : [];
    });
    expect(named).toContain("features/desktop/mods/desktoppeers/src");
    for (const folder of [...modules.map((dir) => `${dir}/src/main/kotlin`), ...named]) expect(excused(`${folder}/A.kt`), folder).toBe(false);
  } finally { rmSync(scratch, { recursive: true, force: true }); }
});
test("a merge lets main's running check finish, and a pull request's new push replaces its own", () => {
  for (const file of ["ci.yml", "codeql.yml", "coverage.yml", "e2e-docker.yml"]) {
    const { concurrency } = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows", file), "utf8")) as { concurrency: Record<string, string> };
    const cancels = (event_name: string) =>
      new Function("github", `return ${/^\$\{\{(.*)\}\}$/.exec(concurrency["cancel-in-progress"]!)![1]}`)({ workflow: "ci", event_name });
    expect(cancels("push"), file).toBe(false);
    expect(cancels("pull_request"), file).toBe(true);
  }
});
test("a pull request never starts from classes compiled with other build logic, and main saves new ones for each such change", () => {
  const { on, jobs } = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows/save-classes.yml"), "utf8")) as { on: { push: { paths: string[] } }; jobs: { save: { steps: Step[] } } };
  type Step = { uses?: string; with?: Record<string, string> };
  const cache = (steps: Step[], action: string) => steps.find((step) => step.uses?.startsWith(`actions/cache/${action}@`))!.with!;
  const restore = cache(workflow.jobs["test-classes"].steps, "restore");
  const key = restore.key!, sameBuild = restore["restore-keys"]!;
  expect(key.startsWith(sameBuild)).toBe(true);
  expect(cache(workflow.jobs["test-classes"].steps, "save").key).toBe(key);
  expect(cache(jobs.save.steps, "restore").key).toBe(key);
  expect(cache(jobs.save.steps, "save").key).toBe(key);
  const hashed = [...sameBuild.matchAll(/'([^']+)'/g)].map((found) => found[1]!);
  expect(hashed).toContain("build-logic/src/main/**");
  expect([...on.push.paths].sort()).toEqual([...hashed, ".github/workflows/save-classes.yml"].sort());
});
test("the macOS job and gate require planned journeys even with no extra platform lanes", () => {
  const { macos, gate } = workflow.jobs;
  const check = gate.steps[0];
  expect(check.env.MACOS_MATRIX).toBe("${{ needs.plan.outputs.macos }}");
  expect(macos.strategy.matrix).toBe("${{ fromJSON(needs.plan.outputs.macos) }}");
  const lanes = macLanes(["app/src/main/resources/console/deck.css"]);
  expect(lanes).toEqual([]);
  const plan = partitionGraph([{ path: ":e2eFullMatrix", deps: [], kind: "ladder", actions: true }], [], 1);
  splitJourneys(plan);
  const journeys = macMatrix(lanes, plan.workers);
  expect(journeys.include.map(row => row.worker).sort()).toEqual(["macos-host", "macos-matrix"]);
  const scheduled = new Function("needs", "cancelled", `return ${/^\$\{\{(.*)\}\}$/.exec(macos.if)![1]}`);
  const runs = (matrix: string) => scheduled({
    plan: { result: "success", outputs: { macos: matrix } },
    classes: { result: "success" },
  }, () => false);
  const empty = JSON.stringify(macMatrix(lanes, []));
  const selected = JSON.stringify(journeys);
  expect(runs(empty)).toBe(false);
  expect(runs(selected)).toBe(true);

  function passes(overrides: Record<string, string>) {
    const env = { GITHUB_EVENT_NAME: "pull_request", PLAN: "success", WORKERS: "success",
      TESTS: '{"include":[{"worker":"jvm-0"}]}', TEST_WORKERS: "success",
      MACOS_MATRIX: empty, MACOS: "skipped", ...overrides };
    return Bun.spawnSync(["bash", "-ec", check.run], { env }).exitCode === 0;
  }
  expect(passes({})).toBe(true);
  expect(passes({ MACOS_MATRIX: selected })).toBe(false);
  expect(passes({ MACOS_MATRIX: selected, MACOS: "success" })).toBe(true);
  for (const job of ["PLAN", "WORKERS", "TEST_WORKERS", "MACOS"]) {
    for (const result of ["failure", "cancelled", "skipped", ""]) {
      expect(passes({ MACOS_MATRIX: selected, MACOS: "success", [job]: result }), `${job}=${result}`).toBe(false);
      if (job !== "MACOS") expect(passes({ [job]: result }), `${job}=${result} without macOS`).toBe(false);
    }
  }
  expect(passes({ TESTS: '{"include":[]}', TEST_WORKERS: "skipped" })).toBe(true);
  expect(passes({ TESTS: "", TEST_WORKERS: "skipped" })).toBe(false);
  expect(passes({ MACOS_MATRIX: "" })).toBe(false);
  expect(passes({ MACOS_MATRIX: JSON.stringify(macMatrix(["portable"], [])) })).toBe(false);
  expect(passes({ MACOS_MATRIX: JSON.stringify(macMatrix(["packaged"], [])), MACOS: "failure" })).toBe(false);
  expect(passes({ GITHUB_EVENT_NAME: "push" })).toBe(false);
  expect(passes({ GITHUB_EVENT_NAME: "push", MACOS_MATRIX: JSON.stringify(macMatrix(["all"], [])), MACOS: "success" })).toBe(true);
});
test('verified main artifacts are retained only after receipt reconciliation',()=>{
 const steps=workflow.jobs.gate.steps as {name?:string;run?:string;uses?:string;if?:string;'continue-on-error'?:boolean;with?:Record<string,string>}[];
 const collect=steps.findIndex(s=>s.run==='bun tools/gate ci collect .ci/receipts');
 const retained=steps.findIndex(s=>s.with?.name==='splice-jar');
 expect(collect).toBeGreaterThan(0);expect(retained).toBeGreaterThan(collect);
 // A failed collection fails the job, and a step runs after a failure only when its condition asks for it by name.
 expect(steps[collect]!.if).toBeUndefined();
 expect(steps[collect]!['continue-on-error']).toBeUndefined();
 expect(workflow.jobs.gate['continue-on-error']).toBeUndefined();
 expect(steps[retained]!.if).toBe("${{ github.event_name == 'push' && github.ref == 'refs/heads/main' }}");
});

type Transfer = {
  uses?: string;
  if?: string;
  "continue-on-error"?: boolean;
  with?: { path: string; name?: string; pattern?: string; overwrite?: string | boolean; "merge-multiple"?: boolean; "if-no-files-found"?: string };
};

function artifact(job: string, action: "upload" | "download", path?: string) {
  const steps: Transfer[] = workflow.jobs[job].steps;
  const step = steps.find(s => s.uses?.startsWith(`actions/${action}-artifact@`) && (!path || s.with?.path === path));
  if (!step?.with) throw new Error(`No ${action} for ${job} ${path ?? ""}`);
  expect(step["continue-on-error"] ?? false).toBe(false);
  return { condition: step.if, ...step.with };
}

test("failed-only and gate-only reruns use the producer's plan and the latest result, not the last success", () => {
  const planUpload = artifact("plan", "upload");
  const planDownloads = ["workers", "gate", "macos"].map(job => artifact(job, "download", ".ci"));
  const upload = artifact("workers", "upload", ".ci/out/${{ matrix.worker }}/");
  const download = artifact("gate", "download", ".ci/receipts");
  expect(artifact("macos", "upload", ".ci/out/${{ matrix.worker }}/").name).toBe(upload.name);
  expect(upload.condition).toContain("!cancelled()");
  expect(upload["if-no-files-found"]).toBe("error");
  expect(upload.overwrite).toBe("${{ github.run_attempt != needs.plan.outputs.attempt }}");
  expect(download["merge-multiple"]).toBe(false);

  // GitHub preserves completed job outputs while github.run_attempt advances.
  function attempt(producer: number, current: number) {
    const produced = (s: string) => s.replaceAll("${{ github.run_attempt }}", String(producer));
    const render = (s: string) => s
      .replaceAll("${{ github.run_attempt }}", String(current))
      .replaceAll("${{ needs.plan.outputs.attempt }}", produced(workflow.jobs.plan.outputs.attempt ?? ""));
    const plan = produced(planUpload.name!);
    for (const input of planDownloads) expect(render(input.name!)).toBe(plan);
    return {
      plan,
      receipt: (worker: string) => render(upload.name!).replaceAll("${{ matrix.worker }}", worker),
      receipts: new Bun.Glob(render(download.pattern!)),
    };
  }

  const first = attempt(1, 1), retry = attempt(1, 2), gate = attempt(1, 3);
  const workers = ["source", "jvm-0"].map(id => ({ id, tasks: [`:${id}:test`], direct: [] }));
  const plan = { workers, obligations: workers.flatMap(w => w.tasks), sharded: [], discovery: false };
  // download-artifact lists the latest ID per name before applying the pattern.
  const latest = new Map<string, Receipt>();
  function publish(run: ReturnType<typeof attempt>, index: number, ok: boolean) {
    const { id: worker, tasks, direct } = workers[index]!;
    latest.set(run.receipt(worker), { worker, tasks, direct, ok, candidate: "sha", plan: "digest" });
  }
  function collect(run: ReturnType<typeof attempt>) {
    const selected = [...latest].filter(([name]) => run.receipts.match(name)).map(([, receipt]) => receipt);
    verifyReceipts(plan, selected, "sha", "digest");
  }
  publish(first, 0, true);
  publish(first, 1, false);
  expect(() => collect(first)).toThrow(/Failed/);
  publish(retry, 1, true);
  expect(() => collect(retry)).not.toThrow();
  expect(() => collect(gate)).not.toThrow();

  // Even identical SHA and digest must not let plan 1 fill in for plan 10.
  const full = attempt(10, 10);
  expect(full.plan).not.toBe(first.plan);
  publish(full, 1, true);
  expect(() => collect(full)).toThrow(/Missing/);
  publish(full, 0, true);
  expect(() => collect(full)).not.toThrow();
  publish(attempt(10, 11), 0, false);
  const afterFailure = attempt(10, 12);
  expect(() => collect(afterFailure)).toThrow(/Failed/);
  latest.delete(full.receipt("source")); // expired; no other plan can supply it
  const afterExpiry = attempt(10, 13);
  expect(() => collect(afterExpiry)).toThrow(/Missing/);
});

