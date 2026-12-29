// Red-green proof that ./gradlew believes a slot marker only when it names a process that can be alive, through the real
// wrapper in a throwaway tree, with a fake `bun` that records that it was called. wrapper-slot.test.ts holds the other arms.
import { expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

/** Whether the wrapper sent a build through the slot when it was handed [marker]. */
function routed(marker: string): boolean {
  const tree = mkdtempSync(join(tmpdir(), "splice-marker-"));
  try {
    copyFileSync(join(layout().repoRoot, "gradlew"), join(tree, "gradlew"));
    mkdirSync(join(tree, "tools/gate"), { recursive: true });
    writeFileSync(join(tree, "tools/gate/index.ts"), "");
    mkdirSync(join(tree, "bin"));
    const receipt = join(tree, "called");
    writeFileSync(join(tree, "bin/bun"), `#!/bin/sh\n: > "${receipt}"\n`, { mode: 0o755 });
    spawnSync("sh", [join(tree, "gradlew"), ":app:test"], {
      cwd: tree,
      env: { ...process.env, PATH: `${join(tree, "bin")}:/usr/bin:/bin`, CI: "", SPLICE_GRADLE_SLOT: marker },
    });
    return existsSync(receipt);
  } finally {
    rmSync(tree, { recursive: true, force: true });
  }
}

test("a marker naming a live process runs gradle without a second trip through the slot", () => {
  expect(routed(`builder-a:${process.pid}`)).toBe(false);
});

// `kill -0 0` succeeds, because 0 is the caller's own process group.
for (const marker of ["label:0", "label:00", "label:", "label:bad", "label"]) {
  test(`the marker "${marker}" names no process, so the build takes the slot`, () => {
    expect(routed(marker)).toBe(true);
  });
}
