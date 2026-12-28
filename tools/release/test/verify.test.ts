// `release verify`'s wiring. Its legs are proven in dist/workflow/launcher/accept; what is pinned
// here is that the release path SPELLS these verbs — release.yml and package.json are where a port
// silently leaves the old entry behind, and a rehearsal nobody runs is not a rehearsal.
import { describe, expect, test } from "bun:test";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { tagMutantEnv } from "../src/lib/workflow.ts";

const { repoRoot } = layout();

describe("release verify", () => {
  test("it takes no arguments", () => {
    const proc = Bun.spawnSync([process.execPath, join(repoRoot, "tools", "release", "index.ts"), "verify", "--now"], {
      cwd: repoRoot,
      stdout: "pipe",
      stderr: "pipe",
    });
    expect(proc.exitCode).toBe(1);
    expect(proc.stderr.toString()).toContain("takes no arguments");
  });

  test("an unknown verb is a usage refusal, not a silent pass", () => {
    const proc = Bun.spawnSync([process.execPath, join(repoRoot, "tools", "release", "index.ts"), "ship"], {
      cwd: repoRoot,
      stdout: "pipe",
      stderr: "pipe",
    });
    expect(proc.exitCode).toBe(2);
    expect(proc.stderr.toString()).toContain('no such verb "ship"');
  });

});

describe("the tag mutants", () => {
  test("carry the mutant tag they are meant to feed in", () => {
    expect(tagMutantEnv("v1.2.3-01").SPLICE_RELEASE_TAG).toBe("v1.2.3-01");
  });

  // DR-19 runs the other way for a mutant. A real pushed tag beats SPLICE_RELEASE_TAG inside
  // stageRelease, so on a `v*` tag push the real and VALID tag would win over the bad tag this leg
  // feeds in: stageRelease succeeds and verify reports that an invalid tag passed. The failure is
  // the harness, and it appears only on the run that ships.
  test("neutralise a real pushed tag, so the mutant is the authority", () => {
    const env = tagMutantEnv("v0.0.0-mismatch");
    // PRESENT, not merely absent. The child runs under { ...Bun.env, ...env }, so an unset key
    // would leave CI's own GITHUB_REF_TYPE=tag in place and the neutralisation would do nothing.
    expect(Object.keys(env)).toContain("GITHUB_REF_TYPE");
    expect(Object.keys(env)).toContain("GITHUB_REF_NAME");
    expect(env.GITHUB_REF_TYPE).not.toBe("tag");
  });
});
