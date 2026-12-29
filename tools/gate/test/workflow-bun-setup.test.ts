// A workflow job that runs `bun` puts it on the runner first: GitHub's images do not ship it.
import { expect, test } from "bun:test";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";
import { commandsOf } from "./workflow-commands.ts";

type Step = { id?: string; name?: string; run?: string; uses?: string };
type Workflow = { jobs?: Record<string, { steps?: Step[] }> };

const workflows = join(layout().repoRoot, ".github/workflows");
const parsed = (file: string) => Bun.YAML.parse(readFileSync(join(workflows, file), "utf8")) as Workflow;
const jobs = readdirSync(workflows).filter((file) => /\.ya?ml$/.test(file)).flatMap((file) =>
  Object.entries(parsed(file).jobs ?? {}).map(([name, job]) => ({ where: `${file} ${name}`, steps: job.steps ?? [] })));
const runsBun = (step: Step) => commandsOf(step.run).some((command) => /^bunx?\s/.test(command));
const bringsBun = (step: Step) => step.uses === "./.github/actions/ci-setup" || step.uses?.startsWith("oven-sh/setup-bun@") === true;

test("every job that runs bun sets it up in an earlier step", () => {
  for (const run of ["bun test", "cd tools && bun test", "if ! bunx tsc; then exit 1; fi", "CI=1 bun test"]) expect(runsBun({ run }), run).toBe(true);
  for (const run of ["# bun test", "echo 'bun test'", "bundle install"]) expect(runsBun({ run }), run).toBe(false);
  const running = jobs.filter((job) => job.steps.some(runsBun));
  expect(running.map((job) => job.where)).toContain("ci.yml gate");
  for (const { where, steps } of running) {
    const setup = steps.findIndex(bringsBun);
    expect(setup, where).toBeGreaterThanOrEqual(0);
    expect(setup, where).toBeLessThan(steps.findIndex(runsBun));
  }
});
