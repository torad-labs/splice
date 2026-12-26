import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const workflow = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows/ci.yml"), "utf8")) as {
  jobs: { timing: { needs: string; permissions: Record<string, string>; "continue-on-error": boolean; if: string; steps: { uses: string; with: { script: string } }[] } };
};
const job = workflow.jobs.timing;

test("only report first-attempt green PR runs, outside the required gate and without checkout", () => {
  expect(job.needs).toBe("gate");
  expect(job["continue-on-error"]).toBe(true);
  expect(job.permissions).toEqual({ actions: "read" });
  expect(job.steps.map(s => s.uses.split("@")[0])).toEqual(["actions/github-script"]);
  const matches = new Function("github", "return " + job.if);
  const fires = (event_name: string, run_attempt: string) => matches({ event_name, run_attempt });
  expect(fires("pull_request", "1")).toBe(true);
  expect(fires("pull_request", "2")).toBe(false);
  expect(fires("push", "1")).toBe(false);
});

const at = (seconds: number) => new Date(seconds * 1000).toISOString();
function timing(name: string, queued: number, started: number, finished: number) {
  return { name, created_at: at(queued), started_at: at(started), completed_at: at(finished), conclusion: "success", steps: [] };
}

async function report(seconds: number) {
  const jobs = [
    timing("plan", 0, 3, 30),
    timing("verify (jvm-1)", 30, 32, 510),
    { ...timing("macos (packaged)", 30, 100, 520), steps: [timing("Build", 100, 100, 150), timing("Test", 150, 150, 520)] },
    { ...timing("verify (unused)", 30, 30, 530), conclusion: "skipped" },
    timing("gate", 520, 524, seconds),
  ];
  const warnings: string[] = [];
  let rows: string[][] = [];
  const summary = {
    addHeading() { return this; },
    addLink() { return this; },
    addTable(table: string[][]) { rows = table.slice(1); },
    write() {},
  };
  const run = new Function("context", "github", "core", "return (async () => {" + job.steps[0]!.with.script + "})();");
  await run({ runId: 123 },
    { rest: { actions: { getWorkflowRun: async () => ({ data: { created_at: at(0) } }) } }, paginate: async () => jobs }, { summary, warning: (s: string) => warnings.push(s) });
  return { warnings, rows };
}

test("measure wall time, not summed parallel jobs, and attribute a late finish to its queue and slow step", async () => {
  const { warnings, rows } = await report(545);
  expect(warnings).toEqual([]);
  expect(rows[1]).toEqual(["macos (packaged)", "1m 10s", "7m 00s", "8m 40s", "Test · 6m 10s"]);
  expect(rows.at(-1)?.[3]).toBe("9m 05s");
});

test("warn with thirty seconds left and mark ten minutes as a miss", async () => {
  expect((await report(569)).warnings).toEqual([]);
  expect((await report(570)).warnings[0]).toContain("Near budget: 9m 30s");
  expect((await report(600)).warnings[0]).toContain("Over budget: 10m 00s");
  expect((await report(2067)).warnings[0]).toContain("Over budget: 34m 27s");
});
