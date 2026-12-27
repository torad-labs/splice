import { expect, test } from "bun:test";
import { platformLanes } from "../src/ci/platforms.ts";

test("only PRs narrow or parallelize platform work", () => {
  expect(platformLanes()).toEqual({ macos: ["all"], docker: ["all"] });
  expect(platformLanes([])).toEqual({ macos: ["portable", "packaged"], docker: ["fresh", "upgrade"] });
  expect(platformLanes(["quality/detekt/detekt.yml", ".editorconfig", "core/.editorconfig"])).toEqual({ macos: [], docker: [] });
  expect(platformLanes(["README.md", "docs/example.md", "tools/gate/test/ci-plan.test.ts",
    "app/src/main/resources/console/view.js", "tools/console/accounts.test.ts"])).toEqual({ macos: [], docker: [] });
});

test("platform and test changes select only affected lanes", () => {
  expect(platformLanes(["tools/e2e/docker/run.sh"])).toEqual({ macos: [], docker: ["fresh", "upgrade"] });
  expect(platformLanes(["tools/e2e/test/env-e2e.test.ts"])).toEqual({ macos: ["packaged"], docker: [] });
  expect(platformLanes(["core/src/test/kotlin/splice/core/process/LaunchOwnersTest.kt"]))
    .toEqual({ macos: ["portable"], docker: [] });
});

test("mixed diffs, shared inputs and unknown paths retain every affected platform", () => {
  for (const path of ["app/src/main/kotlin/Main.kt", "gradle.properties", "new-module/x",
    "tools/gate/src/ci/platforms.ts", ".github/workflows/platforms.yml", "build-logic/src/main/plugin.kt", "tools/console/deck-stub.ts"]) {
    expect(platformLanes(["README.md", path])).toEqual({ macos: ["portable", "packaged"], docker: ["fresh", "upgrade"] });
  }
  expect(platformLanes(["docs/setup.md", "install.sh"])).toEqual({ macos: ["packaged"], docker: ["fresh", "upgrade"] });
  const owner = "core/src/main/kotlin/splice/core/config/Knob.kt";
  expect(platformLanes([owner], new Set([owner])).macos).toContain("packaged");
  expect(platformLanes([".editorconfig", "app/src/main/resources/manager-home/.editorconfig"]).docker).toEqual(["fresh", "upgrade"]);
});
