// The consoleTests row (tools/gate/config/ladder.json) and `release accept`'s sign-in rehearsal (`tools/e2e signin`)
// launch Chromium. Every workflow job that runs either one — CI's `browser` and `rehearsal` workers (which `release.yml`
// also calls via `uses: ./.github/workflows/ci.yml`), `release.yml`'s `build` job (which runs `bun tools/release accept`),
// and any job that invokes the full gate directly — must install Playwright's Chromium before execution.
import { describe, expect, test } from "bun:test";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

type Step = { name?: string; run?: string; uses?: string; if?: string; with?: Record<string, string> };
type Job = { uses?: string; steps?: Step[] };
type Workflow = { jobs?: Record<string, Job> };

const { repoRoot } = layout();
const workflows = join(repoRoot, ".github/workflows");
// the whole gate, not npm run gate:rules or gate:audit, which run one leg and launch no browser (round 2's suggestion)
const runsGate = (step: Step) => /(?:^|\s)(?:npm run gate|bun tools\/gate run)(?=\s|$)/m.test(step.run ?? "");
const runsReleaseAccept = (step: Step) => /\bbun tools\/release accept\b/.test(step.run ?? "");
const installsChromium = (step: Step) => /\bplaywright install(?!-)\b.*\bchromium\b/.test(step.run ?? "");

const jobs = readdirSync(workflows)
  .filter((file) => /\.ya?ml$/.test(file))
  .flatMap((file) => {
    const parsed = Bun.YAML.parse(readFileSync(join(workflows, file), "utf8")) as Workflow;
    return Object.entries(parsed.jobs ?? {}).map(([name, job]) => ({
      where: `${file} ${name}`,
      uses: job.uses,
      steps: job.steps ?? [],
    }));
  });
const browserJobs = jobs.filter((job) => job.steps.some((step) => runsGate(step) || runsReleaseAccept(step)));

describe("every workflow job that runs browser-backed console or release checks has Chromium", () => {
  test("release.yml delegates repository gating to ci.yml and installs Chromium before release accept", () => {
    const releaseGate = jobs.find((job) => job.where === "release.yml gate");
    expect(releaseGate?.uses).toBe("./.github/workflows/ci.yml");
    expect(browserJobs.map((job) => job.where)).toContain("release.yml build");

    const worker = jobs.find((job) => job.where === "ci.yml workers")!;
    const setup = worker.steps.findIndex((step) => step.uses === "./.github/actions/ci-setup");
    const execute = worker.steps.findIndex((step) => step.run?.includes("ci worker"));
    expect(setup).toBeGreaterThanOrEqual(0);
    expect(execute).toBeGreaterThan(setup);
    expect(worker.steps[setup]!.with?.browser).toBe("${{ matrix.worker == 'browser' || matrix.worker == 'rehearsal' || matrix.browser }}");
    const action = Bun.YAML.parse(readFileSync(join(repoRoot, ".github/actions/ci-setup/action.yml"), "utf8")) as {
      runs: { steps: Step[] };
    };
    const install = action.runs.steps.find(installsChromium);
    expect(install).toBeDefined();
    expect(install!.if).toBe("inputs.browser == 'true'");
  });

  // install-deps lays down only the OS libraries, so a job whose one Chromium step is that has no browser to launch
  // (PR 456's review, round 3)
  test("a step that installs only Chromium's OS libraries does not count as installing Chromium", () => {
    expect(installsChromium({ run: "bunx playwright install-deps chromium" })).toBe(false);
    expect(installsChromium({ run: "bunx playwright install --with-deps chromium" })).toBe(true);
    expect(installsChromium({ run: "bunx playwright install chromium" })).toBe(true);
  });

  test("each installs Playwright's Chromium before its first browser-backed step", () => {
    for (const job of browserJobs) {
      const firstNeeded = job.steps.findIndex((step) => runsGate(step) || runsReleaseAccept(step));
      const browser = job.steps.findIndex(installsChromium);
      expect(browser, `${job.where} installs Chromium`).toBeGreaterThanOrEqual(0);
      expect(browser, `${job.where} installs it before running`).toBeLessThan(firstNeeded);
    }
  });
});
