// Verifies that the zero-override E2E convention & systemd supervisor matrix (`e2eFullMatrix`)
// is routed to the `packaged` CI worker, that `ci-setup` installs `bubblewrap` and
// `dbus-user-session` before `packaged` / `rehearsal` runs, that `ci.yml`'s disposable `macos`
// job runs the zero-override host convention suite, and that `e2e-docker.yml` runs `drift-matrix`.

import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { partitionGraph, type TaskNode } from "../src/ci/plan.ts";
import { layout } from "../src/lib/repo.ts";

type Step = { name?: string; run?: string; uses?: string; if?: string; env?: Record<string, string>; with?: Record<string, string> };
type Job = { steps?: Step[] };
type Workflow = { jobs?: Record<string, Job> };

const { repoRoot } = layout();

describe("e2eFullMatrix CI routing and zero-override sandbox prerequisites", () => {
  test("e2eFullMatrix is registered in ladder.json depending on :app:shadowJar and routed to packaged worker", () => {
    const ladder = JSON.parse(readFileSync(join(repoRoot, "tools/gate/config/ladder.json"), "utf8")) as {
      legs: Array<{ task: string; dependsOn?: string[]; command: string[]; inputs?: string[] }>;
    };
    const leg = ladder.legs.find((l) => l.task === "e2eFullMatrix");
    expect(leg).toBeDefined();
    expect(leg!.dependsOn).toEqual([":app:shadowJar"]);
    expect(leg!.command).toContain("tools/e2e/test/convention-matrix.test.ts");
    expect(leg!.command).toContain("tools/e2e/test/systemd-supervisor-e2e.test.ts");
    expect(leg!.inputs).toContain("features/lifecycle/src/main/**");
    expect(leg!.inputs).toContain("core/src/main/kotlin/splice/core/config/**");
    expect(leg!.inputs).toContain("mods/**");

    const t = (path: string, deps: string[] = [], kind = "task"): TaskNode => ({
      path,
      deps,
      kind,
      actions: true,
    });
    const plan = partitionGraph(
      [
        t(":app:shadowJar"),
        t(":e2eFullMatrix", [":app:shadowJar"], "ladder"),
      ],
      [],
      4,
    );
    expect(plan.workers.find((w) => w.id === "packaged")?.tasks).toContain(":e2eFullMatrix");
  });

  test("ci.yml installs bubblewrap and dbus-user-session for packaged and rehearsal workers and runs disposable macOS checks", () => {
    const ci = Bun.YAML.parse(readFileSync(join(repoRoot, ".github/workflows/ci.yml"), "utf8")) as Workflow;
    const workerSteps = ci.jobs?.workers?.steps ?? [];
    const setupStep = workerSteps.find((s) => s.uses === "./.github/actions/ci-setup");
    expect(setupStep?.with?.sandbox).toBe("${{ startsWith(matrix.worker, 'packaged') || matrix.worker == 'rehearsal' }}");

    const action = Bun.YAML.parse(
      readFileSync(join(repoRoot, ".github/actions/ci-setup/action.yml"), "utf8"),
    ) as { inputs?: Record<string, unknown>; runs?: { steps?: Step[] } };
    expect(action.inputs?.sandbox).toBeDefined();
    const sandboxInstall = (action.runs?.steps ?? []).find(
      (s) => /\bbubblewrap\b/.test(s.run ?? "") && /\bdbus-user-session\b/.test(s.run ?? ""),
    );
    expect(sandboxInstall).toBeDefined();
    expect(sandboxInstall!.if).toContain("inputs.sandbox == 'true'");

    const macSteps = ci.jobs?.macos?.steps ?? [];
    const macDisposable = macSteps.find((s) => s.run === 'bun tools/gate ci worker "$WORKER"');
    const mac = partitionGraph([{ path: ":e2eFullMatrix", kind: "ladder", deps: [], actions: true }], [], 1)
      .workers.find(worker => worker.id === "macos");
    expect(mac?.direct).toContain("e2eFullMatrix");
    const ladder = JSON.parse(readFileSync(join(repoRoot, "tools/gate/config/ladder.json"), "utf8"));
    const matrix = ladder.legs.find((leg: { task: string }) => leg.task === "e2eFullMatrix");
    expect(matrix.command).toContain("tools/e2e/test/macos-host-conventions.test.ts");
    expect(macDisposable).toBeDefined();
    expect(macDisposable!.env?.SPLICE_E2E_DISPOSABLE_MACOS).toBe("1");
  });

  test("e2e-docker.yml executes the real Claude Code drift-matrix scenario", () => {
    const dockerWf = Bun.YAML.parse(
      readFileSync(join(repoRoot, ".github/workflows/e2e-docker.yml"), "utf8"),
    ) as Workflow;
    const steps = dockerWf.jobs?.["docker-e2e"]?.steps ?? [];
    const driftStep = steps.find((s) => (s.run ?? "").includes("--scenario drift-matrix"));
    expect(driftStep).toBeDefined();
  });
});
