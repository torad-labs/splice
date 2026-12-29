// `gate ci worker` and `gate ci collect`, started as the workflow starts them, with a stand-in for Gradle: a worker passes only
// on what this attempt ran, uploads only its own reports, and the collector takes each class shard from the worker that ran it.
import { afterAll, expect, test } from "bun:test";
import { existsSync, readFileSync, rmSync } from "node:fs";
import { join } from "node:path";
import { hash, save } from "../src/ci/files.ts";
import { commit, gateCheckout, put } from "./gate-checkout.ts";

const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

const testTask = (path: string, reports: string) => ({ path, deps: [], kind: "test", actions: true, reports });
const CORE = testTask(":core:test", "core/build/test-results/test");
const APP = testTask(":app:test", "app/build/test-results/test");
/** A check that is no test, as ktlint's report tasks are. */
const REPORT = { path: ":core:ktlintMainSourceSetCheck", deps: [], kind: "verification", actions: true };

interface Owner { id: string; tasks: string[]; direct: string[] }

/** A checkout with a plan for [workers]. Its gradle writes one core report and says of its tasks what [gate] is told. */
function checkout(workers: Owner[], sharded: string[] = []) {
  const dir = gateCheckout({
    gradlew: `#!/bin/sh\nprintf '%s' "$ROWS" >> "$SPLICE_CI_TRACE"\nmkdir -p ${CORE.reports}\necho '<testsuite/>' > ${CORE.reports}/TEST-New.xml\n`,
  });
  folders.push(dir);
  const candidate = commit(dir);
  const body = { workers, obligations: [...new Set(workers.flatMap((worker) => worker.tasks))], sharded, discovery: false, candidate, main: false, graph: [CORE, APP, REPORT], consoleJvm: false };
  const digest = hash(JSON.stringify(body));
  save(join(dir, ".ci/plan.json"), { ...body, digest });
  const gate = (args: string[], outcomes: Record<string, string | null> = {}) => {
    const ROWS = Object.entries(outcomes).map(([path, skipped]) => `${JSON.stringify({ path, failed: false, skipped })}\n`).join("");
    const ran = Bun.spawnSync([process.execPath, join(dir, "tools/gate/index.ts"), "ci", ...args], {
      cwd: dir, env: { PATH: "/usr/bin:/bin", HOME: dir, CI: "1", ROWS },
    });
    return { status: ran.exitCode, stdout: ran.stdout.toString(), stderr: ran.stderr.toString() };
  };
  return { dir, candidate, digest, gate };
}

test("a worker passes only when this attempt ran its tests: a skipped test and an earlier attempt's trace prove nothing", () => {
  const { gate } = checkout([{ id: "jvm-0", tasks: [":core:test", REPORT.path], direct: [] }]);
  for (const outcome of [null, "UP-TO-DATE", "FROM-CACHE", "NO-SOURCE"]) {
    const ran = gate(["worker", "jvm-0"], { ":core:test": outcome, [REPORT.path]: "SKIPPED" });
    expect(ran.status, `${outcome}: ${ran.stderr}`).toBe(0);
  }
  const skipped = gate(["worker", "jvm-0"], { ":core:test": "SKIPPED", [REPORT.path]: null });
  expect(skipped.status).toBe(1);
  expect(skipped.stderr).toContain("Worker did not execute :core:test: SKIPPED");
  const nothing = gate(["worker", "jvm-0"]);
  expect(nothing.status, "the attempts before this one ran :core:test").toBe(1);
  expect(nothing.stderr).toContain("Worker did not execute :core:test");
}, 60_000);

test("a worker uploads the reports its own tasks wrote, not another task's or an earlier build's", () => {
  const { dir, gate } = checkout([{ id: "jvm-0", tasks: [":core:test"], direct: [] }, { id: "jvm-1", tasks: [":app:test"], direct: [] }]);
  put(dir, { [`${CORE.reports}/TEST-Old.xml`]: "<testsuite/>", [`${APP.reports}/TEST-Other.xml`]: "<testsuite/>" });
  const ran = gate(["worker", "jvm-0"], { ":core:test": null });
  expect(ran.status, ran.stderr).toBe(0);
  const receipt = JSON.parse(readFileSync(join(dir, ".ci/out/jvm-0/receipt.json"), "utf8")) as { files: { path: string }[] };
  expect(receipt.files.map(({ path }) => path)).toEqual([`${CORE.reports}/TEST-New.xml`]);
  expect(existsSync(join(dir, ".ci/out/jvm-0/reports", APP.reports))).toBe(false);
}, 60_000);

test("the collector takes class shard N from worker jvm-N alone", () => {
  const workers = [0, 1].map((index) => ({ id: `jvm-${index}`, tasks: [":app:test"], direct: [] }));
  const { dir, candidate, digest, gate } = checkout(workers, [":app:test"]);
  const collect = (shards: { task?: string; index: number; selected: string[] }[]) => {
    rmSync(join(dir, ".ci/receipts"), { recursive: true, force: true });
    workers.forEach((worker, at) => {
      const folder = join(dir, `.ci/receipts/ci-receipt-1-${worker.id}`);
      save(join(folder, "receipt.json"), { ...worker, worker: worker.id, candidate, plan: digest, ok: true, files: [] });
      save(join(folder, "shards/_app_test.json"), { task: ":app:test", candidates: ["A", "B"], count: 2, ...shards[at] });
    });
    return gate(["collect", ".ci/receipts"]);
  };
  const complete = collect([{ index: 0, selected: ["A"] }, { index: 1, selected: ["B"] }]);
  expect(complete.status, complete.stderr).toBe(0);
  expect(complete.stdout).toContain("GATE: PASS");
  // Two distinct indices that together name every class, and still not the shards these workers were given.
  expect(collect([{ index: 1, selected: ["A"] }, { index: 2, selected: ["B"] }]).stderr).toContain("Wrong class shard 0 of :app:test");
  expect(collect([{ index: 1, selected: ["A"] }, { index: 0, selected: ["B"] }]).status).toBe(1);
  expect(collect([{ index: 0, selected: ["A"] }, { index: 1, selected: ["B"], task: ":core:test" }]).status).toBe(1);
  expect(collect([{ index: 0, selected: ["A"] }, { index: 1, selected: ["A"] }]).stderr).toContain("Incomplete class partition :app:test");
}, 60_000);
