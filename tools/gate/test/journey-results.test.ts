import { expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { layout } from "../src/lib/repo.ts";
import { hash } from "../src/ci/files.ts";
import { type JourneyResult } from "../../e2e/src/matrix/journey-results.ts";

test("an unavailable package is recorded as blocked without reading the absent file", () => {
  const dir = mkdtempSync(join(tmpdir(), "journey-prerequisite-"));
  try {
    const file = join(dir, "results.jsonl");
    const context = { worker: "packaged", candidate: "sha", plan: "digest", file, jar: join(dir, "absent.jar") };
    const child = Bun.spawnSync([process.execPath, "--eval", `
      import { unavailable } from "./tools/e2e/src/matrix/journey-results.ts";
      unavailable("M1", "browser", "private detail");
    `], { cwd: layout().repoRoot, env: { ...process.env, SPLICE_CI_JOURNEYS: JSON.stringify(context) } });
    expect(child.exitCode, child.stderr.toString()).toBe(0);
    const result = JSON.parse(readFileSync(file, "utf8"));
    expect(result).toMatchObject({ id: "M1", status: "blocked", phase: "prerequisite" });
    expect(result.artifacts).toBeUndefined();
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the case boundary binds the executed jar, preserves throws and never copies diagnostics", () => {
  const dir = mkdtempSync(join(tmpdir(), "journey-reporter-"));
  try {
    const file = join(dir, "results.jsonl");
    const jar = join(dir, "candidate.jar");
    writeFileSync(jar, "different");
    const context = { worker: "packaged", candidate: "sha", plan: "digest", file, jar, launcher: jar, installer: jar,
      cases: [{ id: "host.0", seed: "planned", expected: "requested surface" }] };
    const child = Bun.spawnSync([process.execPath, "--eval", `
      import { journey, unavailable, journeyJar } from "./tools/e2e/src/matrix/journey-results.ts";
      const jar = journeyJar("/not/the/candidate");
      if (await journey("H1a", "packaged", async () => jar) !== ${JSON.stringify(jar)}) process.exit(2);
      await journey("host.0", "linux-private", async () => {}, "executed");
      unavailable("H4a", "linux-systemd", "secret marker");
      const failed = new Error("secret marker");
      await journey("H3a", "browser", async () => { throw failed; })
        .then(() => process.exit(3), error => { if (error !== failed) process.exit(4); });
    `], { cwd: layout().repoRoot, env: { ...process.env, SPLICE_CI_JOURNEYS: JSON.stringify(context) } });
    expect(child.exitCode, child.stderr.toString()).toBe(0);
    const log = readFileSync(file, "utf8");
    expect(log).not.toContain("secret marker");
    const results: JourneyResult[] = log.trim().split("\n").map(line => JSON.parse(line));
    expect(results.map(r => r.status)).toEqual(["passed", "passed", "blocked", "failed"]);
    expect(results[1]).toMatchObject({ id: "host.0", seed: "executed", expected: "requested surface" });
    expect(results[0]).toMatchObject({ id: "H1a", platform: process.platform, plan: "digest", candidate: "sha",
      worker: "packaged", artifacts: { jar: hash("different") } });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
