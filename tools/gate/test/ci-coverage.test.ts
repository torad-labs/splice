import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import {
  coveragePlan,
  coverageReportForTestTask,
  gradleArgumentsForShard,
} from "../src/ci-coverage/plan.ts";
import { layout } from "../src/lib/repo.ts";

const root = layout().repoRoot;
const settings = readFileSync(root + "/settings.gradle.kts", "utf8");

test("every existing additional JVM Test family stays with its module's one instrumented binary report", () => {
  expect(coverageReportForTestTask(":integrations-topology:lawTest")).toBe(
    ":integrations-topology:koverBinaryReport",
  );
  expect(coverageReportForTestTask(":features-lifecycle:lawTest")).toBe(
    ":features-lifecycle:koverBinaryReport",
  );
  expect(coverageReportForTestTask(":features-diagnostics:lawTest")).toBe(
    ":features-diagnostics:koverBinaryReport",
  );
  expect(coverageReportForTestTask(":app:lawTest")).toBe(":app:koverBinaryReport");
  expect(coverageReportForTestTask(":integrations-upstream:threadRefusalTest")).toBe(
    ":integrations-upstream:koverBinaryReport",
  );
  expect(coverageReportForTestTask(":quality-architecture:treeLawTest")).toBe(
    ":quality-architecture:koverBinaryReport",
  );
  expect(coverageReportForTestTask(":app:codeModePackagedTest")).toBe(":app:koverBinaryReport");
});

test("a changed module map fails closed until coverage ownership is declared", () => {
  const changed = settings.replace(
    '":quality-compiler-plugin",',
    '":quality-compiler-plugin", ":new-jvm-module",',
  );
  expect(() => coveragePlan(changed)).toThrow("no coverage ownership");
  const second = `${settings}\ninclude(":extra")\nproject(":extra").projectDir = file("extra")\n`;
  expect(() => coveragePlan(second)).toThrow("no coverage ownership for extra");
  expect(() => coveragePlan('include(":core")')).toThrow("missing");
});

// GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
test("each shard requests only its own instrumented binary reports without the build cache", () => {
  for (let shard = 0; shard < 4; shard++) {
    const args = gradleArgumentsForShard(shard, settings);
    expect(args).toContain("--no-build-cache");
    expect(args).toContain("--continue");
    expect(args).not.toContain(":koverBinaryReport");
    expect(args.filter((arg) => arg.endsWith(":koverBinaryReport"))).toEqual(
      [...coveragePlan(settings)[shard]!.reports],
    );
  }
});

test("main and manual runs retain full coverage without a PR workflow or write token", () => {
  const workflow = readFileSync(root + "/.github/workflows/coverage.yml", "utf8");
  type Step = { if?: string; run?: string; uses?: string; env?: Record<string, string>; with?: Record<string, unknown> };
  type Job = { needs?: string; permissions: unknown; strategy?: { matrix: unknown }; steps: Step[] };
  const { on, permissions, jobs } = Bun.YAML.parse(workflow) as { on: unknown; permissions: unknown; jobs: Record<string, Job> };
  expect(on).toEqual({ push: { branches: ["main"] }, workflow_dispatch: null });
  expect(Object.keys(jobs)).toEqual(["coverage", "report"]);
  const { coverage, report } = jobs as { coverage: Job; report: Job };
  for (const granted of [permissions, coverage.permissions, report.permissions]) expect(granted).toEqual({ contents: "read" });
  expect(coverage.strategy?.matrix).toEqual({ shard: [0, 1, 2, 3] });
  expect(report.needs).toBe("coverage");
  const artifact = (job: Job, action: "upload" | "download", key: "name" | "pattern", value: string) =>
    job.steps.findIndex((step) => step.uses?.startsWith(`actions/${action}-artifact@`) && step.with?.[key] === value);
  const runs = (job: Job, argument: string) => job.steps.findIndex((step) => step.run === `bun tools/gate/src/ci-coverage/run.ts ${argument}`);
  for (const [job, argument] of [[coverage, "${{ matrix.shard }}"], [report, "report"]] as const) {
    const step = job.steps[runs(job, argument)];
    expect(step, argument).toBeDefined();
    expect(step!.if).toBeUndefined();
    expect(step!.env).toEqual({ GITHUB_TOKEN: "", GH_TOKEN: "", ACTIONS_ID_TOKEN_REQUEST_TOKEN: "", ACTIONS_ID_TOKEN_REQUEST_URL: "" });
  }
  const kept = artifact(coverage, "upload", "name", "coverage-kover-binary-${{ matrix.shard }}");
  expect(kept).toBeGreaterThan(runs(coverage, "${{ matrix.shard }}"));
  expect(coverage.steps[kept]!.if).toBe("${{ success() }}");
  const downloaded = artifact(report, "download", "pattern", "coverage-kover-binary-*");
  expect(downloaded).toBeGreaterThanOrEqual(0);
  expect(downloaded).toBeLessThan(runs(report, "report"));
  const merged = artifact(report, "upload", "name", "coverage-kover-report");
  expect(merged).toBeGreaterThan(runs(report, "report"));
  expect(report.steps[merged]!.if).toBe("${{ !cancelled() }}");
});
