// THE RELEASE WORKFLOW, PARSED — the three legs checks/oss/verify-OSS-D.sh ran over the parsed YAML.
//
// DR-19 redo (2026-08-31, codex catch): the original legs were raw greps, so a COMMENT satisfied
// them while the parsed step was an ungated bare command. These read the workflow as YAML instead:
// comments never survive a parse, so the whole decoy class is structurally dead, and
// `commentDecoy()` below is the mutant that proves it every run.
//
// Bun.YAML.parse returns a DIFFERENT SHAPE per document count — a single mapping is an object, a
// stream of two is an array (documents, tools/gate/src/lib/rules.ts). A workflow file is one document by
// definition (actions/runner parses it as one), so a non-object parse is a refusal here rather than
// an `Array.isArray` dance that would silently check document 0 of a file nobody meant to write.
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { SHIM_RELATIVE } from "./shim.ts";

export interface WorkflowStep {
  readonly id?: unknown;
  readonly if?: unknown;
  readonly uses?: unknown;
  readonly run?: unknown;
  readonly env?: Record<string, unknown>;
  readonly with?: Record<string, unknown>;
  readonly "working-directory"?: unknown;
}
export interface WorkflowJob {
  readonly with?: Record<string, unknown>;
  readonly if?: unknown;
  readonly uses?: unknown;
  readonly needs?: unknown;
  readonly environment?: unknown;
  readonly outputs?: Record<string, unknown>;
  readonly steps?: readonly WorkflowStep[];
}
export interface Workflow {
  readonly jobs: Record<string, WorkflowJob>;
}

/** Disallowed GitHub Release action: releases publish straight to Cloudflare R2 (`splice.torad.ai/download`). */
export const RELEASE_ACTION = "softprops/action-gh-release@";
export const REUSABLE_CI_WORKFLOW = "./.github/workflows/ci.yml";
export const PUBLISH_ENVIRONMENT = "prod";
export const PUBLISH_RUN = 'bun tools/release publish "$RESOLVED_VERSION" --dist dist';
export const RELEASES_LIST_URL = "https://splice.torad.ai/download/releases.json";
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
export const BUILD_VERSION = "${{ needs.build.outputs.version }}";
export const PREFLIGHT_SKIP_GUARD = "needs.preflight.outputs.skip != 'true'";
const SEATD_FETCH_RUN = 'bun tools/release seatd fetch "$RUNNER_TEMP/seatd"';
const ACCEPT_RUN = 'SPLICE_EXPECTED_VERSION="$RESOLVED_VERSION" bun tools/release accept --with-seatd';
const CHECKSUM_RUN = "sha256sum -c sha256sums.txt";
const TAG_REFS = "repos/${GITHUB_REPOSITORY}/git/refs";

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

/** Whether a step runs whenever its job does: an `if` of its own can skip it in a run that still goes green. */
function always(step: WorkflowStep): boolean {
  return step.if === undefined;
}

/**
 * What a step's shell does, found by running it: a comment inside a `run` block survives the YAML parse, so its text
 * proves nothing. It runs in an empty folder holding [files], as the runner runs it (`bash -e`), and every command in
 * [commands] is that shell body instead of the real one. The answer is its exit code, its output and what it wrote to
 * GITHUB_OUTPUT.
 */
function runStep(
  step: WorkflowStep, commands: Record<string, string>, env: Record<string, string>, files: Record<string, string> = {},
): { code: number | null; said: string; outputs: string } {
  const dir = mkdtempSync(join(tmpdir(), "release-step-"));
  try {
    const [bin, work, outputs] = [join(dir, "bin"), join(dir, "work"), join(dir, "outputs")];
    mkdirSync(bin);
    mkdirSync(work);
    writeFileSync(outputs, "");
    for (const [path, body] of Object.entries(files)) {
      mkdirSync(dirname(join(work, path)), { recursive: true });
      writeFileSync(join(work, path), body);
    }
    for (const [name, body] of Object.entries(commands)) {
      writeFileSync(join(bin, name), `#!/bin/sh\n${body}\n`);
      chmodSync(join(bin, name), 0o755);
    }
    const ran = Bun.spawnSync(["bash", "-e", "-c", String(step.run)], {
      cwd: work,
      env: { PATH: `${bin}:${Bun.env.PATH ?? ""}`, GITHUB_OUTPUT: outputs, ...env },
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
    });
    return { code: ran.exitCode, said: `${ran.stdout.toString()}${ran.stderr.toString()}`, outputs: readFileSync(outputs, "utf8") };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/** Whether [step] creates the tag v<the built version> at the commit the workflow runs on, with one call of `gh api`. */
function tagsReleasedCommit(step: WorkflowStep): boolean {
  if (!always(step) || !String(step.run ?? "").includes(TAG_REFS)) return false;
  if (step.env?.RESOLVED_VERSION !== BUILD_VERSION || step.env.COMMIT_SHA !== "${{ github.sha }}") return false;
  const sha = "0123456789abcdef0123456789abcdef01234567";
  const ran = runStep(step, { git: "exit 0", gh: 'echo "gh $*" >&2' }, { RESOLVED_VERSION: "1.2.3", COMMIT_SHA: sha, GITHUB_REPOSITORY: "torad-labs/splice" });
  return ran.code === 0 && ran.said.trim() === `gh api repos/torad-labs/splice/git/refs -f ref=refs/tags/v1.2.3 -f sha=${sha}`;
}

/**
 * The publish job deploys straight to Cloudflare R2 under the `prod`-only GitHub Environment (never via
 * GitHub Releases), verifies checksums before publishing, and threads the resolved version + R2 secrets.
 */
export function publishJobProblem(workflow: Workflow): string | null {
  const publishJob = workflow.jobs.publish;
  if (!publishJob) return "release verify: release.yml declares no publish job";
  if (publishJob.if !== undefined) {
    return `release verify: publish job must not override default success() gating with if: ${JSON.stringify(publishJob.if)}`;
  }
  if (publishJob.environment !== PUBLISH_ENVIRONMENT) {
    return `release verify: publish job environment is ${JSON.stringify(publishJob.environment)}, expected ${JSON.stringify(PUBLISH_ENVIRONMENT)}`;
  }
  const publishSteps = steps(workflow, "publish");
  if (publishSteps.some((step) => String(step.uses ?? "").startsWith(RELEASE_ACTION))) {
    return "release verify: publish job must not use action-gh-release; releases publish directly to Cloudflare R2";
  }
  const r2Steps = publishSteps.filter((step) => String(step.run ?? "").trim() === PUBLISH_RUN);
  if (r2Steps.length !== 1) {
    return `release verify: expected one Cloudflare R2 publish step (${PUBLISH_RUN}), found ${r2Steps.length}`;
  }
  const r2Step = r2Steps[0]!;
  if (!always(r2Step)) {
    return `release verify: the Cloudflare R2 publish step can be skipped, with if: ${JSON.stringify(r2Step.if)}`;
  }
  const checksumAt = publishSteps.findIndex((step) =>
    always(step) && step["working-directory"] === "dist" && String(step.run ?? "").trim() === CHECKSUM_RUN);
  const publishAt = publishSteps.indexOf(r2Step);
  if (checksumAt < 0 || checksumAt >= publishAt) {
    return "release verify: publish job must verify sha256sums.txt before publishing to Cloudflare R2";
  }
  const requiredEnv: readonly (readonly [string, string])[] = [
    ["RESOLVED_VERSION", BUILD_VERSION],
    ["R2_ENDPOINT", "${{ secrets.R2_ENDPOINT }}"],
    ["R2_ACCESS_KEY_ID", "${{ secrets.R2_ACCESS_KEY_ID }}"],
    ["R2_SECRET_ACCESS_KEY", "${{ secrets.R2_SECRET_ACCESS_KEY }}"],
  ];
  for (const [key, expected] of requiredEnv) {
    if (r2Step.env?.[key] !== expected) {
      return `release verify: publish step env.${key} is ${JSON.stringify(r2Step.env?.[key])}, expected ${JSON.stringify(expected)}`;
    }
  }
  if (!publishSteps.slice(publishAt + 1).some(tagsReleasedCommit)) {
    return "release verify: publish job must tag the released commit after publishing to Cloudflare R2";
  }
  return null;
}

/** Where the build job accepts the bundle: the one step that runs the acceptance on the resolved version and hands its
 *  hashes on as steps.accept.outputs. -1 when no step does both. */
function acceptedAt(workflow: Workflow): number {
  return steps(workflow, "build").findIndex((step) =>
    always(step) && step.id === "accept" && step.run === ACCEPT_RUN &&
    step.env?.SPLICE_RELEASE_EVIDENCE === "1" && step.env.RESOLVED_VERSION === RESOLVED_VERSION);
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
  if (fetchAt < 0 || fetchAt >= stageAt || step.env?.SPLICE_SEATD_ASSETS !== "${{ runner.temp }}/seatd") {
    return "release verify: stage step must take reviewed seatd assets from an earlier fetch";
  }
  if (acceptedAt(workflow) <= stageAt) return "release verify: the staged bundle must be accepted with the reviewed companion";
  return null;
}

function needsOf(workflow: Workflow, job: string): readonly string[] {
  const raw = workflow.jobs[job]?.needs;
  if (typeof raw === "string") return [raw];
  if (Array.isArray(raw)) return raw.filter((item): item is string => typeof item === "string");
  return [];
}

/**
 * What the preflight's version step decides for version 1.2.3, by running it: the published list and the tag are the two
 * things it asks the outside for, curl answering only for the list's own address.
 */
function preflightDecides(step: WorkflowStep, published: boolean): { code: number | null; outputs: string } {
  const list = JSON.stringify(published ? [{ tag_name: "v1.2.3" }] : [{ tag_name: "v1.2.2" }]);
  return runStep(
    step,
    {
      curl: `for word in "$@"; do [ "$word" != "${RELEASES_LIST_URL}" ] || { echo '${list}'; exit 0; }; done\nexit 22`,
      git: `exit ${published ? 0 : 2}`,
    },
    {},
    { [SHIM_RELATIVE]: 'SPLICE_GATEWAY_VERSION="1.2.3"\n' },
  );
}

/**
 * Release gating runs through the sharded reusable CI workflow over the bundle `build` accepted — never a serial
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
  if (!resolveStep || !always(resolveStep)) return "release verify: release.yml preflight job declares no version step that always runs";
  const duplicate = preflightDecides(resolveStep, true);
  if (duplicate.code !== 0 || duplicate.outputs !== "skip=true\n") {
    return `release verify: preflight version step must skip cleanly when the release is already published, got ${JSON.stringify(duplicate)}`;
  }
  const fresh = preflightDecides(resolveStep, false);
  if (fresh.code !== 0 || fresh.outputs !== "skip=false\nversion=1.2.3\n") {
    return `release verify: preflight version step must hand on the version of a new release, got ${JSON.stringify(fresh)}`;
  }
  for (const job of ["gate", "build"]) {
    if (!needsOf(workflow, job).includes("preflight")) {
      return `release verify: release.yml ${job} job must depend on preflight`;
    }
    if (workflow.jobs[job]?.if !== PREFLIGHT_SKIP_GUARD) {
      return `release verify: release.yml ${job} job must skip when preflight marks the version already published`;
    }
  }
  if (!needsOf(workflow, "gate").includes("build") ||
      gateJob.with?.staged !== "${{ needs.build.outputs.assets }}" ||
      workflow.jobs.build?.outputs?.assets !== "${{ steps.accept.outputs.assets }}" ||
      acceptedAt(workflow) < 0) {
    return "release verify: CI must exercise the accepted asset hashes";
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
 * Downloads are served directly from Cloudflare R2 (`splice.torad.ai/download`), never from GitHub Releases:
 * no `action-gh-release` step is allowed, and the build job hands the WHOLE accepted `dist/` to `publish` as
 * `accepted-release` so no asset can be dropped by a hand list.
 */
export function releaseFilesProblem(workflow: Workflow): string | null {
  if (everyStep(workflow).some((step) => String(step.uses ?? "").startsWith(RELEASE_ACTION))) {
    return "release verify: release.yml must not use action-gh-release; downloads publish directly to splice.torad.ai";
  }
  const build = steps(workflow, "build");
  const keptAt = build.findIndex((step) => String(step.uses ?? "").startsWith("actions/upload-artifact@") && step.with?.name === ACCEPTED_ARTIFACT);
  const kept = build[keptAt];
  if (!kept) return `release verify: the build job does not keep the accepted bundle as the ${ACCEPTED_ARTIFACT} artifact`;
  if (String(kept.with?.path ?? "").trim() !== "dist/") {
    return `release verify: the ${ACCEPTED_ARTIFACT} artifact does not keep the whole accepted dist/: path is ${JSON.stringify(kept.with?.path)}`;
  }
  const accepted = acceptedAt(workflow);
  if (!always(kept) || accepted < 0 || keptAt < accepted) {
    return `release verify: the build job must always keep the ${ACCEPTED_ARTIFACT} artifact, and only after it accepted the bundle`;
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
