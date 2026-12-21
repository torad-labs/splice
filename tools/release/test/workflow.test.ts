// The release workflow's three parsed legs (checks/oss/verify-OSS-D.sh:12-25, :40-66, :70-92),
// each run against the REAL .github/workflows/release.yml and then against a mutant that must
// turn it red. The comment decoy is the one that matters: the legs were greps until 2026-08-31,
// and a comment satisfied them while the parsed step was ungated.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import {
  commentDecoy,
  GATED_STAGE_RUN,
  parseWorkflow,
  PREFLIGHT_SKIP_GUARD,
  PUBLISH_RUN,
  publishJobProblem,
  releaseFilesProblem,
  releaseGateProblem,
  REUSABLE_CI_WORKFLOW,
  stageStepProblem,
  type Workflow,
} from "../src/lib/workflow.ts";

const { repoRoot } = layout();
const text = readFileSync(join(repoRoot, ".github/workflows/release.yml"), "utf8");

function parsed(source: string): Workflow {
  const workflow = parseWorkflow(source);
  expect(workflow, "the release workflow must parse").not.toBeInstanceOf(Error);
  return workflow as Workflow;
}

describe("release.yml, parsed", () => {
  test("the real workflow passes all parsed legs", () => {
    const workflow = parsed(text);
    expect(publishJobProblem(workflow)).toBeNull();
    expect(stageStepProblem(workflow)).toBeNull();
    expect(releaseFilesProblem(workflow)).toBeNull();
    expect(releaseGateProblem(workflow)).toBeNull();
  });

  test("the workflow spells the gated stage command exactly once, as text as well as parsed", () => {
    expect(text.split(GATED_STAGE_RUN).length - 1).toBe(1);
  });

  // THE MUTANT: the gated line moved into a trailing comment. A grep still sees it; the parse does
  // not, and the step it does see is the bare, ungated command.
  test("the comment decoy passes a text check and fails this one", () => {
    const decoyed = commentDecoy(text);
    expect(decoyed).not.toBe(text);
    expect(decoyed).toContain(GATED_STAGE_RUN); // a grep-shaped check would still say yes
    const problem = stageStepProblem(parsed(decoyed));
    expect(problem).toContain("not the gated promotion command");
  });

  test("a second stage step, or none, fails the count", () => {
    const twice = text.replace(
      "      - name: accept exact release bundle",
      `      - name: stage again\n        run: ${GATED_STAGE_RUN}\n\n      - name: accept exact release bundle`,
    );
    expect(stageStepProblem(parsed(twice))).toContain("found 2");
    const none = text.replace(GATED_STAGE_RUN, "true");
    expect(stageStepProblem(parsed(none))).toContain("found 0");
  });

  test("dropping the resolved version from the stage step's env fails", () => {
    const unthreaded = text.replace(
      "          RESOLVED_VERSION: ${{ needs.preflight.outputs.version }}\n          SPLICE_SEATD_ASSETS:",
      "          RESOLVED_VERSION: 0.0.0\n          SPLICE_SEATD_ASSETS:",
    );
    expect(stageStepProblem(parsed(unthreaded))).toContain("does not thread the resolved version");
  });

  test("release gating uses the sharded reusable ci.yml workflow and blocks publish on both build and gate", () => {
    const wrongReusable = text.replace(`uses: ${REUSABLE_CI_WORKFLOW}`, "uses: ./.github/workflows/workflow-lint.yml");
    expect(releaseGateProblem(parsed(wrongReusable))).toContain("expected");

    const withoutBytes = text.replace("staged: ${{ needs.build.outputs.assets }}", "staged: ''");
    expect(releaseGateProblem(parsed(withoutBytes))).toContain("accepted asset hashes");

    const ungatedPublish = text.replace("    needs: [build, gate]", "    needs: build");
    expect(releaseGateProblem(parsed(ungatedPublish))).toContain("must include both build and gate");

    const bypassedPreflight = text.replace("  gate:\n", "  gate_without_preflight:\n");
    expect(releaseGateProblem(parsed(bypassedPreflight))).toContain("declares no gate job");

    const unskippedFanout = text.replace(`    if: ${PREFLIGHT_SKIP_GUARD}\n`, "");
    expect(releaseGateProblem(parsed(unskippedFanout))).toContain("must skip when preflight marks the version already published");

    const failingOnPublished = text.replace('echo "skip=true" >> "$GITHUB_OUTPUT"\n            exit 0', "exit 1");
    expect(releaseGateProblem(parsed(failingOnPublished))).toContain("must skip cleanly when the release is already published");

    const serialGate = text.replace(
      "      - name: place the qualified hub pair",
      "      - name: repository gates\n        run: npm run gate\n\n      - name: place the qualified hub pair",
    );
    expect(releaseGateProblem(parsed(serialGate))).toContain("serial single-runner gate");

    const duplicateShadowJar = text.replace(
      "      - name: place the qualified hub pair",
      "      - name: redundant jar\n        run: ./gradlew :app:shadowJar --no-daemon\n\n      - name: place the qualified hub pair",
    );
    expect(releaseGateProblem(parsed(duplicateShadowJar))).toContain("separate :app:shadowJar");
  });

  test("a release cannot stage or accept without the reviewed seatd bundle", () => {
    const noFetch = text.replace('run: bun tools/release seatd fetch "$RUNNER_TEMP/seatd"', "run: true");
    const noRequirement = text.replace("bun tools/release accept --with-seatd", "bun tools/release accept");
    expect(stageStepProblem(parsed(noFetch))).toContain("reviewed seatd assets");
    expect(stageStepProblem(parsed(noRequirement))).toContain("accepted with the reviewed companion");
  });

  test("publish job must run in the prod environment, verify checksums first, and publish straight to R2", () => {
    const noEnv = text.replace("    environment: prod\n", "");
    expect(publishJobProblem(parsed(noEnv))).toContain("publish job environment");

    const wrongEnv = text.replace("    environment: prod\n", "    environment: staging\n");
    expect(publishJobProblem(parsed(wrongEnv))).toContain("publish job environment");

    const missingSecret = text.replace("          R2_SECRET_ACCESS_KEY: ${{ secrets.R2_SECRET_ACCESS_KEY }}\n", "");
    expect(publishJobProblem(parsed(missingSecret))).toContain("env.R2_SECRET_ACCESS_KEY");

    const noPublish = text.replace(`        run: ${PUBLISH_RUN}\n`, "        run: true\n");
    expect(publishJobProblem(parsed(noPublish))).toContain("expected one Cloudflare R2 publish step");

    const noChecksums = text.replace("        run: sha256sum -c sha256sums.txt\n", "        run: true\n");
    expect(publishJobProblem(parsed(noChecksums))).toContain("must verify sha256sums.txt before publishing");

    const forcedPublish = text.replace("    environment: prod\n", "    if: always()\n    environment: prod\n");
    expect(publishJobProblem(parsed(forcedPublish))).toContain("must not override default success() gating");

    const noTag = text.replace('gh api "repos/${GITHUB_REPOSITORY}/git/refs"', "true");
    expect(publishJobProblem(parsed(noTag))).toContain("must tag the released commit after publishing");
  });

  test("re-introducing softprops/action-gh-release fails", () => {
    const withGhRelease = text.replace(
      "      - name: tag released commit\n",
      "      - name: legacy github release\n        uses: softprops/action-gh-release@deadbeef\n      - name: tag released commit\n",
    );
    expect(withGhRelease).not.toBe(text);
    expect(publishJobProblem(parsed(withGhRelease))).toContain("must not use action-gh-release");
    expect(releaseFilesProblem(parsed(withGhRelease))).toContain("must not use action-gh-release");
  });

  test("transferring less than the whole accepted dist/ fails", () => {
    const partial = text.replace("          name: accepted-release\n          path: dist/\n", "          name: accepted-release\n          path: dist/splice.jar\n");
    expect(partial).not.toBe(text);
    expect(releaseFilesProblem(parsed(partial))).toContain("does not keep the whole accepted dist/");
  });

  test("a non-mapping document is refused rather than half-checked", () => {
    expect(parseWorkflow("- one\n- two\n")).toBeInstanceOf(Error);
    expect(parseWorkflow("jobs: 3\n")).toBeInstanceOf(Error);
  });
});
