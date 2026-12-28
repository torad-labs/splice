// `release verify` — THE RELEASE REHEARSAL (the PROCESS legs of checks/oss/verify-OSS-D.sh until
// PR 6). It runs what a real release run would do, plus the mutants that prove each leg can fail.
//
// The legs, in order, fail-fast as the script was:
//   1. install.sh is parseable, and shellcheck-clean. shellcheck is not a tree dependency, but a
//      box without it on PATH is a refusal naming the install remedy — never a skipped leg (the
//      script this replaced exited 127 under `set -e` when the binary was missing);
//   2. the launch shim's rehearsal (src/lib/launcher.ts);
//   3. the release workflow, PARSED: publish job in `prod` environment with zero action-gh-release
//      steps and Cloudflare R2 publish after checksum verification, exactly one parsed stage step
//      carrying the gated command and the resolved version, plus the comment-decoy mutant;
//   4. the SemVer/tag-equality mutants, driven through the REAL `:app:stageRelease` task;
//   5. the rehearsal proper — build and stage through the slot, accept, then install the staged companion in a sandbox;
//   6. release.yml's accepted-release bundle and dist enumeration against the actual directory, with its
//      four mutants (undispositioned extra file, blank reason, placeholder reason, substantive-reason
//      positive control) and the zero-byte artifact that must red on accept's EMPTY leg.
//
// The jar is BUILT here, through the slot, exactly as verify-OSS-D.sh did: this verb runs in the
// gate's post-slot phase, where the slot is free, and a rehearsal that assumes someone else's
// artifact is rehearsing someone else's release.
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ALL_PLATFORMS, SUMS, enumerationProblem, readManifest } from "../lib/dist.ts";
import { launcherRehearsal } from "../lib/launcher.ts";
import { seatdFixture } from "../../test/seatd-fixture.ts";
import { fetchSeatdAssets } from "../lib/seatd.ts";
import { shimPath } from "../lib/shim.ts";
import {
  commentDecoy,
  HUB_LINK_EXCLUDES,
  parseWorkflow,
  publishJobProblem,
  releaseFilesProblem,
  releaseGateProblem,
  stageStepProblem,
  tagMutantEnv,
  type Workflow,
} from "../lib/workflow.ts";
import { accept } from "./accept.ts";
import { hub } from "./hub.ts";

export const usage =
  "verify                               the release rehearsal: install.sh, the launch shim, release.yml, the stage/accept mutants, then stage + accept for real";

/** The label this verb takes the gradle slot under. */
const SLOT_LABEL = "release-verify";
const WORKFLOW = ".github/workflows/release.yml";

function leg(name: string): void {
  console.error(`── ${name} ──`);
}

function fail(message: string): number {
  console.error(message);
  return 1;
}

interface Ran {
  readonly ok: boolean;
  readonly output: string;
}

async function run(repoRoot: string, argv: readonly string[], env: Record<string, string> = {}): Promise<Ran> {
  const proc = Bun.spawn([...argv], {
    cwd: repoRoot,
    env: { ...Bun.env, ...env },
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr, exitCode] = await Promise.all([proc.stdout.text(), proc.stderr.text(), proc.exited]);
  return { ok: exitCode === 0, output: `${stdout}${stderr}` };
}

/** gradle, always through the slot: two gradles in one project dir hand each other false reds. Every build here rehearses
 *  a release, so each is given what a release is given: staging refuses a jar without the native code-mode hosts of all
 *  four platforms. */
function gradle(repoRoot: string, args: readonly string[], env: Record<string, string> = {}): Promise<Ran> {
  const slot = [process.execPath, join(repoRoot, "tools", "gate", "index.ts"), "slot", SLOT_LABEL, "--"];
  return run(repoRoot, [...slot, ALL_PLATFORMS, ...args], env);
}

function acceptCli(repoRoot: string, distDir: string, version: string): Promise<Ran> {
  return run(repoRoot, [process.execPath, join(repoRoot, "tools", "release", "index.ts"), "accept", distDir], {
    SPLICE_EXPECTED_VERSION: version,
  });
}

export async function verify(argv: readonly string[], repoRoot: string): Promise<number> {
  if (argv.length > 0) return fail(`release verify: takes no arguments (got ${argv.join(" ")})`);
  const version = (JSON.parse(readFileSync(join(repoRoot, "package.json"), "utf8")) as { version: string }).version;

  leg("install.sh");
  const parsed = await run(repoRoot, ["bash", "-n", "install.sh"]);
  if (!parsed.ok) return fail(`release verify: install.sh is not parseable by bash\n${parsed.output}`);
  if (!Bun.which("shellcheck")) {
    return fail(
      "release verify: shellcheck is not on PATH — install it (`apt-get install shellcheck` on Debian/Ubuntu, `brew install shellcheck` on macOS) and re-run; the script this replaced exited 127 under `set -e` when it was missing, and this leg refuses the same way rather than skipping the lint.",
    );
  }
  const shellcheck = await run(repoRoot, ["shellcheck", "-S", "error", "install.sh"]);
  if (!shellcheck.ok) return fail(`release verify: shellcheck -S error install.sh\n${shellcheck.output}`);

  leg("the launch shim");
  const launcher = await launcherRehearsal(shimPath(repoRoot));
  if (launcher) return fail(launcher);
  console.error("launcher test: OK");

  leg("release.yml");
  const workflowPath = join(repoRoot, WORKFLOW);
  const workflowText = readFileSync(workflowPath, "utf8");
  const workflow = parseWorkflow(workflowText);
  if (workflow instanceof Error) return fail(workflow.message);
  for (const problem of [publishJobProblem(workflow), stageStepProblem(workflow), releaseGateProblem(workflow)]) {
    if (problem) return fail(problem);
  }
  // The mutant that keeps the parse honest: the gated line moved into a comment satisfies a TEXT
  // check and must NOT satisfy this one.
  const decoy = parseWorkflow(commentDecoy(workflowText));
  if (decoy instanceof Error) return fail(decoy.message);
  if (stageStepProblem(decoy) === null) {
    return fail("release verify: comment-decoy mutant unexpectedly passed — the stage-step check cannot fail");
  }

  leg("place qualified hub pair");
  // Place the committed, hash-verified MCP hub binaries once and skip Kotlin/Native release linking (`HUB_LINK_EXCLUDES`)
  // on every `:app:stageRelease` call below, matching `release.yml`: a runner-linked binary embeds checkout paths that
  // cannot match `tools/release/mcp-hub.sha256`, and linking both release binaries inside the rehearsal JVM OOMs heap.
  if (hub(["place"], repoRoot) !== 0) {
    return fail("release verify: placing the qualified MCP hub pair failed");
  }

  leg("the tag gate");
  // DR-19 companion: a mismatched-but-VALID tag must fail for the equality reason specifically —
  // the old leg fed the tag from package.json, so agreement could never fail from this caller.
  const tagMutants: readonly (readonly [string, string])[] = [
    ["v1.2.3-01", "tag must be valid SemVer"],
    ["v1.2.3-alpha.007", "tag must be valid SemVer"],
    ["v0.0.0-mismatch", "does not match package version"],
  ];
  for (const [tag, reason] of tagMutants) {
    const mutant = await gradle(repoRoot, ["-q", ":app:stageRelease", "--no-parallel", ...HUB_LINK_EXCLUDES], tagMutantEnv(tag));
    if (mutant.ok) return fail(`release verify: invalid release tag unexpectedly passed: ${tag}`);
    if (!mutant.output.includes(reason)) {
      return fail(`release verify: ${tag} failed for the wrong reason (expected "${reason}")\n${mutant.output}`);
    }
  }

  const scratch = mkdtempSync(join(tmpdir(), "release-verify-"));
  try {
    return await stageAndAccept(repoRoot, version, workflow, scratch);
  } catch (error) {
    return fail(`release verify: ${error instanceof Error ? error.message : String(error)}`);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

async function stageAndAccept(repoRoot: string, version: string, workflow: Workflow, scratch: string): Promise<number> {
  leg("stage + accept with stand-in companion archives");
  const { pin, fetcher } = seatdFixture(repoRoot, scratch);
  const companions = join(scratch, "seatd");
  const distDir = join(scratch, "dist");
  await fetchSeatdAssets(pin, companions, fetcher);
  const staged = await gradle(repoRoot, ["-q", ":app:stageRelease", "--no-parallel", ...HUB_LINK_EXCLUDES], {
    SPLICE_RELEASE_TAG: `v${version}`,
    SPLICE_SEATD_ASSETS: companions,
    SPLICE_RELEASE_DIST: distDir,
  });
  if (!staged.ok) return fail(`release verify: :app:stageRelease failed\n${staged.output}`);
  process.stderr.write(staged.output);
  // At the same time since Dec 28, 2026: both only read the staged bundle, and accept runs no Gradle of its own. The
  // companion goes first, because accept drives install.sh synchronously and nothing else starts until that is done.
  const [installed, accepted] = await Promise.all([
    companionInstall(repoRoot, distDir),
    accept([distDir, "--version", version, "--with-seatd"], repoRoot, pin),
  ]);
  if (accepted !== 0) return fail("release verify: the staged bundle was not accepted");
  if (!installed.ok) return fail(`release verify: companion installation tests failed\n${installed.output}`);

  return verifyStaged(repoRoot, version, workflow, distDir, pin.repository);
}

/** The companion's own installer tests, against the exact staged release. */
async function companionInstall(repoRoot: string, distDir: string): Promise<Ran> {
  const testResultsDir = join(repoRoot, "features", "lifecycle", "build", "test-results", "test");
  const priorReports = snapshotXmlReports(testResultsDir);
  try {
    return await gradle(repoRoot, [
      "-q", "--no-parallel", ":features-lifecycle:test",
      "--tests", "splice.lifecycle.seatd.SeatdInstallerTest",
    ], { SPLICE_SEATD_REHEARSAL_DIST: distDir });
  } finally {
    restoreXmlReports(testResultsDir, priorReports);
  }
}

function snapshotXmlReports(dir: string): Map<string, Buffer> {
  const reports = new Map<string, Buffer>();
  if (!existsSync(dir)) return reports;
  for (const name of readdirSync(dir)) {
    if (name.endsWith(".xml")) reports.set(name, readFileSync(join(dir, name)));
  }
  return reports;
}

function restoreXmlReports(dir: string, prior: ReadonlyMap<string, Buffer>): void {
  if (!existsSync(dir)) return;
  for (const name of readdirSync(dir)) {
    if (name.endsWith(".xml") && !prior.has(name)) rmSync(join(dir, name), { force: true });
  }
  for (const [name, content] of prior) writeFileSync(join(dir, name), content);
}

async function verifyStaged(repoRoot: string, version: string, workflow: Workflow, distDir: string, repository: string): Promise<number> {
  leg("the staged denominator");
  const manifest = readManifest(distDir);
  if (manifest instanceof Error) return fail(manifest.message);
  const notices = readFileSync(join(distDir, "THIRD_PARTY_NOTICES.md"), "utf8");
  if (!notices.includes(`[Source repository](${repository})`)) {
    return fail("release verify: the staged notices do not link to the companion source in the pin");
  }
  const hubPins = new Map<string, string>();
  for (const line of readFileSync(join(repoRoot, "tools/release/mcp-hub.sha256"), "utf8").split("\n")) {
    const [hash, name] = line.trim().split(/\s+/);
    if (hash && name) hubPins.set(name, hash);
  }
  for (const binary of ["splice-mcp-holder", "splice-mcp-front"]) {
    const got = new Bun.CryptoHasher("sha256").update(readFileSync(join(distDir, binary))).digest("hex");
    const want = hubPins.get(binary);
    if (!want || got !== want) {
      return fail(`release verify: staged ${binary} is ${got}, expected qualified pin ${want ?? "none"}`);
    }
  }
  const published = [...manifest.assets, SUMS];
  const filesProblem = releaseFilesProblem(workflow);
  if (filesProblem) return fail(filesProblem);
  // DR-25 redo (codex catch, 2026-08-31): the asset denominator used to come from stage's hand
  // list, so a staged file OUTSIDE that list shipped absent from checksums/release under a green
  // verifier. The denominator is the ACTUAL dist/.
  const real = enumerationProblem(distDir, published);
  if (real) return fail(real);

  // This bundle is already in the rehearsal's disposable directory.
  writeFileSync(join(distDir, "EXTRA-README.md"), "stray\n");
  const extra = enumerationProblem(distDir, published);
  if (!extra) return fail("release verify: extra-file mutant unexpectedly passed — the enumeration cannot fail");
  if (!extra.includes("NO disposition")) {
    return fail(`release verify: extra-file mutant failed for the wrong reason (not the disposition leg): ${extra}`);
  }
  // §24: a blank/placeholder exclusion reason is absence, not a disposition. EXTRA-README.md is
  // still present; excluding it with an EMPTY reason must RED on the blank-reason leg — never
  // silently disposition the file. The positive control that follows uses a NONBLANK reason,
  // proving the leg is not vacuously red.
  for (const reason of ["", "TODO"]) {
    const problem = enumerationProblem(distDir, published, { "EXTRA-README.md": reason });
    if (!problem) {
      return fail(`release verify: a ${reason === "" ? "blank" : "placeholder"} exclusion reason dispositioned a file`);
    }
    if (!problem.includes("blank or placeholder reason")) {
      return fail(`release verify: the ${reason === "" ? "blank" : "placeholder"}-reason mutant failed for the wrong reason: ${problem}`);
    }
  }
  const substantive = enumerationProblem(distDir, published, {
    "EXTRA-README.md": "see TODO-1234: excluded until the platform port lands",
  });
  if (substantive) {
    return fail(`release verify: a substantive reason (even one mentioning TODO) must disposition the file and pass (positive control): ${substantive}`);
  }
  // The zero-byte artifact, whose red must be accept's EMPTY leg and not a checksum coincidence.
  rmSync(join(distDir, "EXTRA-README.md"));
  writeFileSync(join(distDir, "PROVENANCE.md"), "");
  const empty = await acceptCli(repoRoot, distDir, version);
  if (empty.ok) return fail("release verify: empty-artifact mutant unexpectedly passed accept");
  if (!empty.output.includes("EMPTY")) {
    return fail(`release verify: empty-artifact mutant failed for the wrong reason (not the EMPTY leg)\n${empty.output}`);
  }
  console.log("release verify: OK");
  return 0;
}
