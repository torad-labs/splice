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
import { readFileSync } from "node:fs";
import { basename, dirname } from "node:path";
import { files, json } from "./files.ts";
import { HEAVY, type TaskNode } from "./plan.ts";

export interface Calibration { tasks: Record<string, number>; classes: Record<string, number>; }
interface CalibrationPlan { main: boolean; graph: (TaskNode & { reports?: string })[]; workers: { id: string; tasks: string[] }[]; }

const UNIT: Record<string, number> = { h: 3600, m: 60, s: 1 };
const seconds = (text: string) => [...text.matchAll(/([0-9.]+)([hms])/g)].reduce((sum, [, value, unit]) => sum + Number(value) * UNIT[unit!]!, 0);
const RECEIPT = /\/ci-receipt-[^/]+-jvm-\d+\//;
const RECEIPT_REPORT = /\/ci-receipt-[^/]+-jvm-\d+\/reports\/(.+\.xml)$/;
const round = (value: number) => Math.round(value * 1000) / 1000;
const sorted = (record: Record<string, number>) => Object.fromEntries(Object.entries(record).sort(([a], [b]) => a.localeCompare(b)).map(([key, value]) => [key, round(value)]));

export function calibrate(directory: string): Calibration {
  const all = files(directory);
  const plans = all.filter((file) => basename(file) === "plan.json");
  if (plans.length !== 1) throw new Error(`Expected one plan.json, found ${plans.length}`);
  const plan = json(plans[0]!) as CalibrationPlan;
  if (!plan.main) throw new Error("Calibrate from a full main run, not a pull request's selection");
  const jvm = plan.workers.filter((worker) => worker.id.startsWith("jvm-"));
  const profiles = all.filter((file) => /\/gate-timings-[^/]+-jvm-\d+\//.test(file) && file.endsWith(".html"));
  if (profiles.length !== jvm.length) throw new Error(`Expected ${jvm.length} JVM profiles, found ${profiles.length}`);
  const tests = new Map(plan.graph.filter((task) => task.kind === "test").map((task) => [task.path, task]));
  const tasks: Record<string, number> = {};
  for (const profile of profiles) {
    for (const [, path, time] of readFileSync(profile, "utf8").matchAll(/<td class="indentPath">(:[^<]+)<\/td>\s*<td class="numeric">([^<]+)<\/td>/g)) {
      if (tests.has(path!)) tasks[path!] = (tasks[path!] ?? 0) + seconds(time!);
    }
  }
  const owned = [...new Set(jvm.flatMap((worker) => worker.tasks.filter((task) => tests.has(task))))];
  const unmeasured = owned.filter((task) => tasks[task] === undefined);
  if (unmeasured.length) throw new Error(`No profile time for ${unmeasured.join(", ")}`);

  const classes: Record<string, number> = {};
  const receipts = all.filter((file) => RECEIPT.test(file));
  for (const task of HEAVY) {
    const reports = tests.get(task)?.reports;
    if (!reports) continue;
    const manifests = receipts.filter((file) => file.endsWith(`/shards/${task.replaceAll(":", "_")}.json`));
    for (const manifest of manifests) for (const name of (json(manifest) as { candidates: string[] }).candidates) classes[name] ??= 0;
    const seen = new Set<string>();
    for (const file of receipts.filter((path) => path.endsWith(".xml"))) {
      const report = file.match(RECEIPT_REPORT)?.[1];
      if (!report) continue;
      if (dirname(report) !== reports || seen.has(report)) continue;
      seen.add(report);
      const suite = readFileSync(file, "utf8").match(/<testsuite name="([^"]+)"[^>]*\stime="([0-9.]+)"/);
      if (!suite) throw new Error(`Unreadable JUnit report ${report}`);
      const owner = suite[1]!.split("$")[0]!;
      classes[owner] = (classes[owner] ?? 0) + Number(suite[2]);
    }
    if (!seen.size) throw new Error(`No JUnit reports for ${task}`);
  }
  return { tasks: sorted(tasks), classes: sorted(classes) };
}
