import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { macLanes } from "../src/ci/platforms.ts";
import { layout } from "../src/lib/repo.ts";

const docker = Bun.YAML.parse(readFileSync(join(layout().repoRoot, ".github/workflows/e2e-docker.yml"), "utf8")) as {
  on: { push: Record<string, unknown>; pull_request: { paths: string[] } };
  jobs: Record<string, { needs?: string; if?: string; strategy?: { matrix: { lane: string } } }>;
};

/** As GitHub reads `paths`: of the patterns a file matches, the last one decides, and one file is enough. */
const startsDocker = (changed: string[]) => changed.some((path) =>
  docker.on.pull_request.paths.reduce((runs, pattern) =>
    new Bun.Glob(pattern.replace(/^!/, "")).match(path) ? !pattern.startsWith("!") : runs, false));

test("only PRs narrow or parallelize platform work", () => {
  expect(macLanes()).toEqual(["all"]);
  expect(macLanes([])).toEqual(["portable", "packaged"]);
  expect(macLanes(["quality/detekt/detekt.yml", ".editorconfig", "core/.editorconfig"])).toEqual([]);
  const inert = ["README.md", "docs/example.md", "tools/gate/test/ci-plan.test.ts",
    "app/src/main/resources/console/view.js", "tools/console/accounts.test.ts"];
  expect(macLanes(inert)).toEqual([]);
  expect(startsDocker(inert)).toBe(false);
  // Main has no filter: whatever a pull request skipped runs there.
  expect(docker.on.push).toEqual({ branches: ["main"] });
  const lanes = new Function("github", "fromJSON", `return ${/^\$\{\{(.*)\}\}$/.exec(docker.jobs["docker-e2e"]!.strategy!.matrix.lane)![1]}`);
  expect(lanes({ event_name: "pull_request" }, JSON.parse)).toEqual(["fresh", "upgrade", "sessions"]);
  for (const event_name of ["push", "workflow_dispatch"]) expect(lanes({ event_name }, JSON.parse)).toEqual(["all"]);
});

test("platform and test changes select only affected lanes", () => {
  for (const path of ["tools/e2e/docker/run.sh", ".github/workflows/e2e-docker.yml"]) {
    expect(macLanes([path])).toEqual([]);
    expect(startsDocker([path])).toBe(true);
  }
  expect(macLanes(["tools/e2e/test/env-e2e.test.ts"])).toEqual(["packaged"]);
  expect(startsDocker(["tools/e2e/test/env-e2e.test.ts"])).toBe(false);
  const unit = "core/src/test/kotlin/splice/core/process/LaunchOwnersTest.kt";
  expect(macLanes([unit])).toEqual(["portable"]);
  expect(startsDocker([unit])).toBe(false);
});

test("mixed diffs, shared inputs and unknown paths retain every affected platform", () => {
  for (const path of ["app/src/main/kotlin/Main.kt", "gradle.properties", "new-module/x",
    "tools/gate/src/ci/platforms.ts", ".github/workflows/ci.yml", "build-logic/src/main/plugin.kt", "tools/console/deck-stub.ts"]) {
    expect(macLanes(["README.md", path])).toEqual(["portable", "packaged"]);
    expect(startsDocker(["README.md", path]), path).toBe(true);
  }
  expect(macLanes(["docs/setup.md", "install.sh"])).toEqual(["packaged"]);
  expect(startsDocker(["docs/setup.md", "install.sh"])).toBe(true);
  const owner = "core/src/main/kotlin/splice/core/config/Knob.kt";
  expect(macLanes([owner], new Set([owner]))).toContain("packaged");
  expect(startsDocker([".editorconfig", "app/src/main/resources/manager-home/.editorconfig"])).toBe(true);
});
