// release.yml is only as safe as `release verify`'s reading of it. In each workflow here a step of the release no longer
// does its work, though its words are all still there: it is skipped, its command is a comment inside the shell block,
// or another step carries its name. The checks run in a process of their own on the workflow's text.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";

const REPO = join(import.meta.dir, "..", "..", "..");
const RELEASE = readFileSync(join(REPO, ".github/workflows/release.yml"), "utf8");
const CHECKS = ["publishJobProblem", "stageStepProblem", "releaseGateProblem", "releaseFilesProblem"] as const;

/** What each check says of the workflow [text]; null where it finds nothing wrong. */
function problems(text: string): Record<(typeof CHECKS)[number], string | null> {
  const script =
    `import { parseWorkflow, ${CHECKS.join(", ")} } from ${JSON.stringify(join(REPO, "tools/release/src/lib/workflow.ts"))};\n` +
    "const workflow = parseWorkflow(await Bun.stdin.text());\n" +
    "if (workflow instanceof Error) throw workflow;\n" +
    `process.stdout.write(JSON.stringify({ ${CHECKS.map((check) => `${check}: ${check}(workflow)`).join(", ")} }));\n`;
  const run = Bun.spawnSync([process.execPath, "-e", script], { stdin: new TextEncoder().encode(text), stdout: "pipe", stderr: "pipe" });
  expect(run.exitCode, run.stderr.toString()).toBe(0);
  return JSON.parse(run.stdout.toString());
}

/** release.yml with [from], which it holds once, turned into [to]. */
function changed(from: string, to: string, text = RELEASE): string {
  expect(text.split(from).length, from).toBe(2);
  return text.replace(from, () => to);
}
const skipped = (step: string): string => changed(`      - name: ${step}\n`, `      - name: ${step}\n        if: false\n`);

test("the workflow as it is passes every check", () => {
  expect(problems(RELEASE)).toEqual({ publishJobProblem: null, stageStepProblem: null, releaseGateProblem: null, releaseFilesProblem: null });
});

describe("the publish job is refused", () => {
  test("when its upload to R2 is skipped", () => {
    expect(problems(skipped("publish accepted bundle to Cloudflare R2")).publishJobProblem).toContain("publish step can be skipped, with if: false");
  });

  test("when its checksums are not verified: skipped, a comment, or another folder's", () => {
    const run = "        working-directory: dist\n        run: sha256sum -c sha256sums.txt\n";
    for (const text of [
      skipped("verify transferred checksums"),
      changed(run, "        working-directory: dist\n        run: |\n          # sha256sum -c sha256sums.txt\n          echo verified\n"),
      changed(run, "        run: sha256sum -c sha256sums.txt\n"),
    ]) {
      expect(problems(text).publishJobProblem).toContain("must verify sha256sums.txt before publishing");
    }
  });

  test("when the released commit is not tagged: skipped, a comment, or another commit", () => {
    const call = '          gh api "repos/${GITHUB_REPOSITORY}/git/refs" \\\n';
    for (const text of [
      skipped("tag released commit"),
      changed(call, '          # gh api "repos/${GITHUB_REPOSITORY}/git/refs"\n          echo tagged \\\n'),
      changed("          COMMIT_SHA: ${{ github.sha }}\n", "          COMMIT_SHA: ${{ github.event.before }}\n"),
      changed('-f "sha=${COMMIT_SHA}"', '-f "sha=HEAD"'),
    ]) {
      expect(problems(text).publishJobProblem).toContain("must tag the released commit after publishing");
    }
  });
});

describe("the build job is refused", () => {
  test("when the step that hands on the accepted hashes is not the one that accepts", () => {
    const text = changed(
      "        id: accept\n        env:\n          SPLICE_RELEASE_EVIDENCE: '1'\n",
      "        env:\n",
      changed(
        "      - name: hub pair matches the qualified hashes\n",
        "      - name: decoy\n        env:\n          SPLICE_RELEASE_EVIDENCE: '1'\n        id: accept\n        run: echo accepted\n\n" +
          "      - name: hub pair matches the qualified hashes\n",
      ),
    );
    const found = problems(text);
    expect(found.stageStepProblem).toContain("must be accepted with the reviewed companion");
    expect(found.releaseGateProblem).toContain("CI must exercise the accepted asset hashes");
  });

  test("when it does not keep the bundle it accepted: skipped, or uploaded before the acceptance", () => {
    const upload = /      - name: transfer accepted bundle to publisher\n[\s\S]*?retention-days: 7\n/.exec(RELEASE)![0];
    const accept = "      - name: accept exact release bundle\n";
    for (const text of [
      skipped("transfer accepted bundle to publisher"),
      changed(accept, `${upload}\n${accept}`, changed(upload, "")),
    ]) {
      expect(problems(text).releaseFilesProblem).toContain("only after it accepted the bundle");
    }
  });
});

describe("the preflight is refused", () => {
  test("when a version that is already published is not skipped, though the words are there", () => {
    const text = changed('            echo "skip=true" >> "$GITHUB_OUTPUT"\n', '            # echo "skip=true" >> "$GITHUB_OUTPUT"\n');
    expect(problems(text).releaseGateProblem).toContain("must skip cleanly when the release is already published");
  });

  test("when a new version is skipped or not handed on", () => {
    for (const text of [
      changed("          is_published=false\n", "          is_published=true\n"),
      changed('          echo "version=${version}" >> "$GITHUB_OUTPUT"\n', ""),
    ]) {
      expect(problems(text).releaseGateProblem).toContain("must hand on the version of a new release");
    }
  });
});
