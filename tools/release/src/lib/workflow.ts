// THE RELEASE WORKFLOW, PARSED — the three legs checks/oss/verify-OSS-D.sh ran over the parsed YAML.
//
// DR-19 redo (2026-08-31, codex catch): the original legs were raw greps, so a COMMENT satisfied
// them while the parsed step was an ungated bare command. These read the workflow as YAML instead:
// comments never survive a parse, so the whole decoy class is structurally dead, and
// `commentDecoy()` below is the mutant that proves it every run.
//
// Bun.YAML.parse returns a DIFFERENT SHAPE per document count — a single mapping is an object, a
// stream of two is an array (tools/gate/src/lib/ruledocs.ts:14). A workflow file is one document by
// definition (actions/runner parses it as one), so a non-object parse is a refusal here rather than
// an `Array.isArray` dance that would silently check document 0 of a file nobody meant to write.
import { readFileSync } from "node:fs";

export interface WorkflowStep {
  readonly id?: unknown;
  readonly if?: unknown;
  readonly uses?: unknown;
  readonly run?: unknown;
  readonly env?: Record<string, unknown>;
  readonly with?: Record<string, unknown>;
}
export interface WorkflowJob {
  readonly if?: unknown;
  readonly uses?: unknown;
  readonly needs?: unknown;
  readonly outputs?: Record<string, unknown>;
  readonly steps?: readonly WorkflowStep[];
}
export interface Workflow {
  readonly jobs: Record<string, WorkflowJob>;
}

/** The publish step's action, pinned by SHA in the workflow; matched by prefix as the script did. */
export const RELEASE_ACTION = "softprops/action-gh-release@";
export const REUSABLE_CI_WORKFLOW = "./.github/workflows/ci.yml";
export const HUB_LINK_TASKS = [
  ":integrations-mcp-hub:linkHolderReleaseExecutableLinuxX64",
  ":integrations-mcp-hub:linkFrontReleaseExecutableLinuxX64",
] as const;
export const HUB_LINK_EXCLUDES: readonly string[] = HUB_LINK_TASKS.flatMap((task) => ["-x", task]);
/**
 * DR-19: the promotion path must run the stage task under the resolved version as the tag. The two -x flags skip
 * linking the MCP hub: the runner stages the qualified pair `release hub place` put there, because a pair linked on
 * the runner can never hash to its pins.
 */
export const GATED_STAGE_RUN =
  `SPLICE_RELEASE_TAG="v$RESOLVED_VERSION" ./gradlew :app:stageRelease --no-daemon --no-parallel ${HUB_LINK_EXCLUDES.join(" ")}`;
/** What makes a step "the stage step", independently of how it is spelled. */
export const STAGE_TASK = ":app:stageRelease";
export const RESOLVED_VERSION = "${{ needs.preflight.outputs.version }}";
export const PREFLIGHT_SKIP_GUARD = "needs.preflight.outputs.skip != 'true'";
export const PRERELEASE_INPUT = "${{ contains(needs.build.outputs.version, '-') }}";
const SEATD_FETCH_RUN = 'bun tools/release seatd fetch "$RUNNER_TEMP/seatd"';
const ACCEPT_RUN = 'SPLICE_EXPECTED_VERSION="$RESOLVED_VERSION" bun tools/release accept --with-seatd';

/**
 * The environment a TAG MUTANT runs under.
 *
 * A real pushed tag beats SPLICE_RELEASE_TAG inside :app:stageRelease (app/build.gradle.kts, DR-19),
 * which is correct for staging and wrong for the mutants: on a `v*` tag push GITHUB_REF_TYPE is
 * "tag", the real and VALID tag wins over the bad tag this leg is feeding in, stageRelease succeeds,
 * and the leg reports that an invalid tag passed. The failure is the harness, not the code, and it
 * only ever appears on the one run that ships a release.
 *
 * Neutralising the ref makes the mutant the authority again. Skipping the leg under
 * GITHUB_REF_TYPE=tag would also go green, and would drop the tag gate exactly where it matters.
 */
export function tagMutantEnv(tag: string): Record<string, string> {
  return { SPLICE_RELEASE_TAG: tag, GITHUB_REF_TYPE: "", GITHUB_REF_NAME: "" };
}

export function parseWorkflow(text: string): Workflow | Error {
  let parsed: unknown;
  try {
    parsed = Bun.YAML.parse(text);
  } catch (error) {
    return new Error(`release verify: the release workflow is not parseable YAML: ${String(error)}`);
  }
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    return new Error("release verify: the release workflow is not a single YAML mapping");
  }
  const jobs = (parsed as { jobs?: unknown }).jobs;
  if (typeof jobs !== "object" || jobs === null) return new Error("release verify: the release workflow declares no jobs");
  return { jobs: jobs as Workflow["jobs"] };
}

export function readWorkflow(path: string): Workflow | Error {
  try {
    return parseWorkflow(readFileSync(path, "utf8"));
  } catch (err) {
    return new Error(`release verify: cannot read the release workflow at ${path}`, { cause: err });
  }
}

function steps(workflow: Workflow, job: string): readonly WorkflowStep[] {
  return workflow.jobs[job]?.steps ?? [];
}

function everyStep(workflow: Workflow): readonly WorkflowStep[] {
  return Object.values(workflow.jobs).flatMap((job) => job.steps ?? []);
}

/** Exactly one action-gh-release step, and its `prerelease` input is the version-derived expression. */
export function prereleaseProblem(workflow: Workflow): string | null {
  const releaseSteps = steps(workflow, "publish").filter((step) => String(step.uses ?? "").startsWith(RELEASE_ACTION));
  if (releaseSteps.length !== 1) {
    return `release verify: expected one action-gh-release step, found ${releaseSteps.length}`;
  }
  const actual = releaseSteps[0]!.with?.prerelease;
  if (actual !== PRERELEASE_INPUT) {
    return `release verify: action-gh-release prerelease input is ${JSON.stringify(actual)}, expected ${JSON.stringify(PRERELEASE_INPUT)}`;
  }
  return null;
}

/**
 * DR-19: the tag gate must run on the PROMOTION path too — the stage step threads the resolved
 * version in as SPLICE_RELEASE_TAG (a real pushed tag still wins inside the task via
 * GITHUB_REF_TYPE). Without this wiring the whole SemVer/equality block is skipped exactly where
 * releases are cut, and a malformed launcher version lands as the tag name.
 */
export function stageStepProblem(workflow: Workflow): string | null {
  const stage = everyStep(workflow).filter((step) => String(step.run ?? "").includes(STAGE_TASK));
  if (stage.length !== 1) {
    return `release verify: expected exactly one parsed ${STAGE_TASK} step, found ${stage.length}`;
  }
  const step = stage[0]!;
  if (step.run !== GATED_STAGE_RUN) {
    return `release verify: stage step run is not the gated promotion command: ${JSON.stringify(step.run)}`;
  }
  if (step.env?.RESOLVED_VERSION !== RESOLVED_VERSION) {
    return `release verify: stage step env does not thread the resolved version: ${JSON.stringify(step.env)}`;
  }
  const build = steps(workflow, "build");
  const stageAt = build.indexOf(step);
  const fetchAt = build.findIndex((candidate) => candidate.run === SEATD_FETCH_RUN);
  const acceptAt = build.findIndex((candidate) => candidate.run === ACCEPT_RUN);
  if (fetchAt < 0 || fetchAt >= stageAt || step.env?.SPLICE_SEATD_ASSETS !== "${{ runner.temp }}/seatd") {
    return "release verify: stage step must take reviewed seatd assets from an earlier fetch";
  }
  if (acceptAt <= stageAt) return "release verify: the staged bundle must be accepted with the reviewed companion";
  return null;
}

function needsOf(workflow: Workflow, job: string): readonly string[] {
  const raw = workflow.jobs[job]?.needs;
  if (typeof raw === "string") return [raw];
  if (Array.isArray(raw)) return raw.filter((item): item is string => typeof item === "string");
  return [];
}

/**
 * Release gating runs through the sharded reusable CI workflow in parallel with bundle assembly — never a serial
 * single-runner `npm run gate` or duplicate `:app:shadowJar` cold build — and `publish` requires both `build` and `gate`.
 */
export function releaseGateProblem(workflow: Workflow): string | null {
  const gateJob = workflow.jobs.gate;
  if (!gateJob) return "release verify: release.yml declares no gate job";
  if (gateJob.uses !== REUSABLE_CI_WORKFLOW) {
    return `release verify: release.yml gate job uses ${JSON.stringify(gateJob.uses)}, expected ${JSON.stringify(REUSABLE_CI_WORKFLOW)}`;
  }
  const preflight = workflow.jobs.preflight;
  if (!preflight) {
    return "release verify: release.yml declares no preflight job to stop duplicate tags before fan-out";
  }
  if (preflight.outputs?.skip !== "${{ steps.version.outputs.skip }}") {
    return "release verify: release.yml preflight job must export steps.version.outputs.skip so published versions skip cleanly";
  }
  const resolveStep = steps(workflow, "preflight").find((step) => step.id === "version");
  const resolveRun = String(resolveStep?.run ?? "");
  if (!resolveRun.includes('gh release view "v${version}"') || !resolveRun.includes('echo "skip=true" >> "$GITHUB_OUTPUT"')) {
    return "release verify: preflight version step must skip cleanly when the release is already published";
  }
  for (const job of ["gate", "build"]) {
    if (!needsOf(workflow, job).includes("preflight")) {
      return `release verify: release.yml ${job} job must depend on preflight`;
    }
    if (workflow.jobs[job]?.if !== PREFLIGHT_SKIP_GUARD) {
      return `release verify: release.yml ${job} job must skip when preflight marks the version already published`;
    }
  }
  const publishNeeds = needsOf(workflow, "publish");
  if (!publishNeeds.includes("build") || !publishNeeds.includes("gate")) {
    return `release verify: publish job needs must include both build and gate, found ${JSON.stringify(publishNeeds)}`;
  }
  for (const step of everyStep(workflow)) {
    const command = String(step.run ?? "");
    if (/(?:^|\s)(?:npm run gate|bun tools\/gate run)(?=\s|$)/m.test(command)) {
      return `release verify: release.yml runs serial single-runner gate instead of ${REUSABLE_CI_WORKFLOW}: ${JSON.stringify(command)}`;
    }
    if (command.includes(":app:shadowJar")) {
      return `release verify: release.yml runs separate :app:shadowJar instead of staging once via :app:stageRelease: ${JSON.stringify(command)}`;
    }
  }
  return null;
}

/**
 * The artifact the build job hands the accepted bundle over in, and the publisher downloads from the run.
 */
export const ACCEPTED_ARTIFACT = "accepted-release";

/**
 * Since Oct 31, 2026 the downloads are served from splice.torad.ai, never from GitHub (the download does not belong
 * on GitHub): the GitHub release carries the notes and no file, and the build job keeps the WHOLE accepted
 * dist/ as the run's artifact, which `bun tools/release publish --run <id>` takes to the site. DR-25's worry, an asset
 * dropped by a hand list and shipped absent under a green build, has no list left to drop it from: the publisher sends
 * every file sha256sums.txt binds, and the stage task writes the sums over the whole staged set.
 */
export function releaseFilesProblem(workflow: Workflow): string | null {
  const release = steps(workflow, "publish").find((step) => String(step.uses ?? "").startsWith(RELEASE_ACTION));
  if (!release) return "release verify: the publish job has no action-gh-release step";
  if (release.with?.files !== undefined) {
    return `release verify: release.yml attaches files to the GitHub release (${JSON.stringify(release.with.files)}); downloads are served from splice.torad.ai`;
  }
  const kept = steps(workflow, "build").find((step) => String(step.uses ?? "").startsWith("actions/upload-artifact@") && step.with?.name === ACCEPTED_ARTIFACT);
  if (!kept) return `release verify: the build job does not keep the accepted bundle as the ${ACCEPTED_ARTIFACT} artifact`;
  if (String(kept.with?.path ?? "").trim() !== "dist/") {
    return `release verify: the ${ACCEPTED_ARTIFACT} artifact does not keep the whole accepted dist/: path is ${JSON.stringify(kept.with?.path)}`;
  }
  return null;
}

/**
 * The comment decoy, as a transformation: the gated run line is moved into a trailing comment, so a
 * TEXT check still sees it and a PARSE sees the bare command. `stageStepProblem` must reject the
 * result — that is the proof the leg can fail on exactly the class it was rewritten for.
 */
export function commentDecoy(text: string): string {
  const gated = `run: ${GATED_STAGE_RUN}`;
  const bare = `run: ./gradlew ${STAGE_TASK} --no-daemon --no-parallel # ${GATED_STAGE_RUN}`;
  return text.replace(gated, bare);
}
