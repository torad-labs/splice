// Red-green proof for gradle/fork-home/bin/java, the java the app tests launch: each JVM gets a fresh home of its own, or
// none starts. The real script runs with a fake JAVA_HOME whose java prints the home it was given and its arguments.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const root = mkdtempSync(join(tmpdir(), "splice-fork-home-"));
afterAll(() => rmSync(root, { recursive: true, force: true }));
mkdirSync(join(root, "jdk/bin"), { recursive: true });
writeFileSync(join(root, "jdk/bin/java"), '#!/bin/sh\necho "$HOME"\nfor a in "$@"; do echo "$a"; done\n', { mode: 0o755 });

function launch(base: string) {
  const script = join(layout().repoRoot, "gradle/fork-home/bin/java");
  return spawnSync(script, ["-Duser.home=/home/someone", "Main", "two words"], {
    encoding: "utf8",
    env: { ...process.env, JAVA_HOME: join(root, "jdk"), SPLICE_FORK_HOME_BASE: base },
  });
}

test("each launch gets a home of its own, as HOME and as user.home, and keeps its other arguments", () => {
  const homes = [launch(root), launch(root)].map((run) => {
    const [home = "", ...args] = run.stdout.trimEnd().split("\n");
    expect(args).toEqual([`-Duser.home=${home}`, "Main", "two words"]);
    expect(existsSync(home)).toBe(true);
    return home;
  });
  expect(new Set(homes).size).toBe(2);
});

test("RED: java does not start when no home can be made", () => {
  const file = join(root, "not-a-folder");
  writeFileSync(file, "");
  const run = launch(file);
  expect(run.status).not.toBe(0);
  expect(run.stdout).toBe("");
  expect(run.stderr).toContain(file);
});
