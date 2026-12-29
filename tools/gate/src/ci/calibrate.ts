// `ci calibrate <artifacts>` — the JVM shard weights, measured again from one successful full main run.
//
// The planner balances JVM workers with tools/gate/config/ci-task-durations.json and splits the HEAVY suites by class
// with ci-test-durations.json. Nothing refreshed them after Nov 23, 2026: by Dec 17 :features-server:test took 357 s
// while the planner, having no weight for it, counted 30 s, and one PR's slowest shard ran twice as long as the
// fastest. Download the run's plan, JVM receipts and JVM timings into one directory, then run this:
//   gh run download <run> -p 'ci-plan-*' -p 'ci-receipt-*-jvm-*' -p 'gate-timings-*-jvm-*' -D <artifacts>
//   bun tools/gate ci calibrate <artifacts>
// Task weights are the profile's task times, summed over the shards of a split suite. Class weights charge each JUnit
// suite (nested classes included) to its top-level class. A class the run's shard manifests list without a result
// is a helper and weighs zero; a class neither seen nor listed keeps the planner's fallback.
import { existsSync, readFileSync } from "node:fs";
import { basename, dirname, join } from "node:path";
import { durationSeconds } from "../lib/prepush-timing.ts";
import { files, json } from "./files.ts";
import { classShards, HEAVY, type TaskNode } from "./plan.ts";
import type { WorkerReceipt } from "./runner.ts";

export interface Calibration { tasks: Record<string, number>; classes: Record<string, number>; }
interface CalibrationPlan { main: boolean; graph: TaskNode[]; workers: { id: string; tasks: string[] }[]; }

const PROFILE = /\/gate-timings-[^/]+-(jvm-\d+)\/.*\.html$/;
const RECEIPT = /\/ci-receipt-[^/]+-(jvm-\d+)\/receipt\.json$/;
const round = (value: number) => Math.round(value * 1000) / 1000;
const sorted = (record: Record<string, number>) => Object.fromEntries(Object.entries(record).sort(([a], [b]) => a.localeCompare(b)).map(([key, value]) => [key, round(value)]));

/** The file each planned JVM worker uploaded, in the plan's order. One worker's second copy never stands in for another's. */
function ofEachWorker(what: string, workers: readonly { id: string }[], all: readonly string[], pattern: RegExp): string[] {
  const found = all.flatMap((file) => {
    const id = pattern.exec(file)?.[1];
    return id === undefined ? [] : [{ id, file }];
  });
  const planned = workers.map(({ id }) => id);
  if (found.map(({ id }) => id).sort().join() !== [...planned].sort().join()) {
    throw new Error(`Expected one ${what} from each of ${planned.join(", ")}, found ${found.map(({ id }) => id).join(", ") || "none"}`);
  }
  return planned.map((id) => found.find((one) => one.id === id)!.file);
}

/** The folder of one worker's receipt and the reports it lists, all of them there: a class with no report is a helper only then. */
function receiptOf(file: string): { folder: string; reports: string[] } {
  const folder = dirname(file), { worker, ok, files: listed } = json(file) as WorkerReceipt;
  if (!ok) throw new Error(`${worker} failed, so this run's times are not complete`);
  const reports = listed.map(({ path }) => path);
  const missing = reports.find((path) => !existsSync(join(folder, "reports", path)));
  if (missing) throw new Error(`Missing JUnit report ${missing} of ${worker}`);
  return { folder, reports };
}

export function calibrate(directory: string): Calibration {
  const all = files(directory);
  const plans = all.filter((file) => basename(file) === "plan.json");
  if (plans.length !== 1) throw new Error(`Expected one plan.json, found ${plans.length}`);
  const plan = json(plans[0]!) as CalibrationPlan;
  if (!plan.main) throw new Error("Calibrate from a full main run, not a pull request's selection");
  const jvm = plan.workers.filter((worker) => worker.id.startsWith("jvm-"));
  const tests = new Map(plan.graph.filter((task) => task.kind === "test").map((task) => [task.path, task]));
  const tasks: Record<string, number> = {};
  for (const profile of ofEachWorker("profile", jvm, all, PROFILE)) {
    for (const [, path, time] of readFileSync(profile, "utf8").matchAll(/<td class="indentPath">(:[^<]+)<\/td>\s*<td class="numeric">([^<]+)<\/td>/g)) {
      if (!tests.has(path!)) continue;
      const seconds = durationSeconds(time!);
      if (seconds === null) throw new Error(`Unreadable profile time "${time}" for ${path}`);
      tasks[path!] = (tasks[path!] ?? 0) + seconds;
    }
  }
  const owned = [...new Set(jvm.flatMap((worker) => worker.tasks.filter((task) => tests.has(task))))];
  const unmeasured = owned.filter((task) => tasks[task] === undefined);
  if (unmeasured.length) throw new Error(`No profile time for ${unmeasured.join(", ")}`);

  const classes: Record<string, number> = {};
  const receipts = ofEachWorker("receipt", jvm, all, RECEIPT).map(receiptOf);
  for (const task of HEAVY) {
    const reports = tests.get(task)?.reports;
    if (!reports) continue;
    for (const name of classShards(task, receipts.map(({ folder }) => folder))[0]!.candidates) classes[name] ??= 0;
    const ran = receipts.flatMap(({ folder, reports: paths }) => paths.filter((path) => dirname(path) === reports).map((path) => ({ folder, report: path })));
    for (const { folder, report } of ran) {
      const suite = readFileSync(join(folder, "reports", report), "utf8").match(/<testsuite name="([^"]+)"[^>]*\stime="([0-9.]+)"/);
      if (!suite) throw new Error(`Unreadable JUnit report ${report}`);
      const owner = suite[1]!.split("$")[0]!;
      classes[owner] = (classes[owner] ?? 0) + Number(suite[2]);
    }
    if (!ran.length) throw new Error(`No JUnit reports for ${task}`);
  }
  return { tasks: sorted(tasks), classes: sorted(classes) };
}
