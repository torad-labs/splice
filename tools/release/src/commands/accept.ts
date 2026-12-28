// `release accept [distDir]` — THE ACCEPTANCE GATE OVER A STAGED BUNDLE (checks/release/accept.sh
// until PR 6). Every check and every message of that script is here, in its order.
//
// What it answers, in one run: the bundle is complete and non-empty; its checksums are its own; the
// jar carries the same sidecars it ships beside; the launcher and the jar agree on a version; and
// install.sh, driven against these exact bytes in a throwaway HOME, installs, refuses a corrupt or
// incomplete bundle, verifies build provenance for both downloaded artifacts on every channel, and
// puts the previous install back when the new one fails after it committed, and refuses another machine's jar over a
// splice.toml with code mode on (src/lib/other-machine.ts).
//
// DR-25 redo (codex catch, 2026-08-31): `-f` accepted zero-byte artifacts whose checksums were
// computed AFTER truncation — `sha256sum -c` cannot defend a staged-empty file. Non-empty is the
// floor for every published artifact, and the asset SET now comes from the staged manifest
// (src/lib/dist.ts), not from a second hand copy of stage's list.
import {
  appendFileSync,
  chmodSync,
  copyFileSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  realpathSync,
  rmSync,
  statSync,
  writeFileSync,
} from "node:fs";
import type { upgradeReceipt } from "../../../e2e/docker/upgrade_064_receipt.ts";
import { jarFingerprint } from "../../../e2e/test/recut-rehearsal.ts";
import { artifactHashes, fileDigest as sha256, readJourneyResults } from "../../../e2e/src/matrix/journey-results.ts";
import { hostJar, inventory, verifyCases, type Platform, type StagedAssets } from "../../../gate/src/ci/journeys.ts";
import { randomUUID } from "node:crypto";
import { hash } from "../../../gate/src/ci/files.ts";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { isErrno, recordHandledError } from "../../../gate/src/lib/handled-error.ts";
import { SUMS, readManifest } from "../lib/dist.ts";
import { otherMachineJarProblem } from "../lib/other-machine.ts";
import { readSeatdPin, requireSeatdAssets, type SeatdPin } from "../lib/seatd.ts";
import { shimMarkers, stagedGatewayVersion, type ShimMarkers } from "../lib/shim.ts";
import {
  assertFailedWithoutSuccess,
  danglingJava,
  failingInstallJava,
  fakeNetwork,
  makeSandbox,
  platformJar,
  runInstall,
  runInstalled,
  sandboxEnv,
} from "../lib/sandbox.ts";
import { zipEntry } from "../lib/zip.ts";

export const usage =
  "accept [distDir] [--version X] [--with-seatd] [--recut-from PUBLISHED_DIR]  accept a staged release bundle with the required seatd archives";

/** stageRelease snapshots the same task output provider that shadowJar packages. */

/** The sidecars the fat jar must carry byte-identically, staged name -> archive entry. */
const EMBEDDED: readonly (readonly [string, string])[] = [
  ["LICENSE", "META-INF/LICENSE"],
  ["THIRD_PARTY_NOTICES.md", "META-INF/THIRD_PARTY_NOTICES.md"],
  ["THIRD_PARTY_LICENSES.txt", "META-INF/THIRD_PARTY_LICENSES.txt"],
  ["PROVENANCE.md", "META-INF/PROVENANCE.md"],
  ["bom.cdx.json", "META-INF/bom.cdx.json"],
  ["dependency-licenses.json", "META-INF/dependency-licenses.json"],
];

// Where install.sh downloads releases from since Oct 31, 2026 (tools/release/downloads/worker.ts).
const RELEASE_SITE = "https://splice.torad.ai/download";

function fail(message: string): number {
  console.error(message);
  return 1;
}

// The release plan is made from the accepted manifest, not from whichever jars a CI
// worker happens to build. Never substitute the universal jar for a missing platform asset.
export function stagedJourneyJar(dir: string, assets: StagedAssets, platform: Platform): string {
  const name = hostJar[platform];
  const jar = join(dir, name);
  if (!assets[name] || sha256(jar) !== assets[name]) throw new Error(`release accept: wrong or absent ${name}`);
  return jar;
}

async function acceptJourneys(repoRoot: string, distDir: string, jar: string, task: ":accountJourneys" | ":publishedUpgrade"): Promise<StagedAssets | null> {
  const tasks = [task];
  const worker = "release" + task;
  const platform = process.platform === "darwin" ? "darwin" : "linux";
  const cases = inventory(tasks, platform);
  const candidate = process.env.GITHUB_SHA ?? "local";
  const plan = hash(JSON.stringify({ cases, candidate, manifest: sha256(join(distDir, SUMS)), attempt: randomUUID() }));
  const scratch = mkdtempSync(join(tmpdir(), "release-journeys-"));
  const context = { worker, plan, candidate, cases, file: join(scratch, "cases.jsonl"), jar: resolve(jar),
    launcher: resolve(distDir, "splice-launch"), installer: resolve(distDir, "install.sh") };
  const upgradeFile = join(scratch, "upgrade.json");
  const command = task === ":accountJourneys" ? ["bun", "tools/e2e", "signin", "--jar", context.jar] : [
    "bash", "-euo", "pipefail", "-c", `
      source tools/e2e/docker/release-assets.sh
      from=$(previous_stable "$1")
      exec tools/e2e/docker/run.sh --scenario upgrade-064 --upgrade-from "$from" --shim "$1" --jar "$2" --upgrade-receipt "$3"
    `, "upgrade", context.launcher, context.jar, upgradeFile,
  ];
  try {
    const run = Bun.spawn(command, {
      cwd: repoRoot, env: { ...Bun.env, SPLICE_CI_JOURNEYS: JSON.stringify(context) }, stdout: "inherit", stderr: "inherit",
    });
    const exitCode = await run.exited;
    const results = readJourneyResults(context.file);
    const buildFingerprint = await jarFingerprint(context.jar);
    console.log(JSON.stringify({ worker, buildFingerprint, results }));
    if (exitCode !== 0) return null;
    verifyCases({ id: worker, cases, tasks, direct: [] }, {
      worker, plan, candidate, tasks, direct: [], ok: true, results, buildFingerprint, artifacts: artifactHashes(context),
    });
    if (task === ":accountJourneys") return { buildFingerprint };
    const upgrade = JSON.parse(readFileSync(upgradeFile, "utf8")) as ReturnType<typeof upgradeReceipt>;
    return { buildFingerprint, previousManifest: upgrade.prior.manifestSha256 };
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

/** `java -jar <jar> version`, stdout only, as the command substitution captured it. */
function jarVersionOf(jar: string): string {
  return Bun.spawnSync(["java", "-jar", jar, "version"], { stdout: "pipe", stderr: "pipe" }).stdout.toString().trim();
}

// The off-line rehearsal supplies a fixture pin in-process; the CLI always uses the checked-in pin.
export async function accept(argv: readonly string[], repoRoot: string, rehearsalPin?: SeatdPin): Promise<number> {
  let dist: string | undefined;
  let publishedDir: string | undefined;
  let expected = Bun.env.SPLICE_EXPECTED_VERSION ?? "";
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (arg === "--version") {
      const value = argv[++i];
      if (!value) return fail("release accept: --version needs the version it expects");
      expected = value;
    } else if (arg === "--recut-from") {
      const value = argv[++i];
      if (!value || value.startsWith("-")) return fail("release accept: --recut-from needs the published bundle directory");
      publishedDir = resolve(value);
    } else if (arg === "--with-seatd") {
      // Older callers pass this explicitly. Every bundle requires the runtime.
      continue;
    } else if (arg.startsWith("-")) {
      return fail(`release accept: unknown argument ${arg}`);
    } else if (dist === undefined) {
      dist = arg;
    } else {
      return fail(`release accept: one dist directory, got a second: ${arg}`);
    }
  }
  const distDir = dist ?? join(repoRoot, "dist");

  // ── the bundle itself ────────────────────────────────────────────────────────────────────────
  // The manifest is read FIRST because it carries the asset set (DR-25); its own missing/EMPTY
  // refusal is the same line the asset loop would have printed for it.
  const manifest = readManifest(distDir);
  if (manifest instanceof Error) return fail(manifest.message);
  for (const asset of [...manifest.assets, SUMS]) {
    const path = join(distDir, asset);
    let size = -1;
    try {
      size = statSync(path).size;
    } catch (err) {
      if (!isErrno(err, "ENOENT", "ENOTDIR")) throw err;
    }
    if (size <= 0) return fail(`release accept: missing or EMPTY ${path}`);
  }
  // Semantic floor for the one pure-prose artifact: PROVENANCE must actually be the provenance
  // document, not any non-empty placeholder.
  const provenance = readFileSync(join(distDir, "PROVENANCE.md"), "utf8").split("\n", 1)[0] ?? "";
  if (!provenance.startsWith("# Provenance")) {
    return fail("release accept: PROVENANCE.md does not open with the provenance header");
  }

  const jar = join(distDir, "splice.jar");
  const jarVersion = jarVersionOf(jar).replace(/^splice /, "");
  const shimGatewayVersion = stagedGatewayVersion(join(distDir, "splice-launch"));
  if (shimGatewayVersion !== jarVersion) {
    return fail(`release accept: launcher expects gateway ${shimGatewayVersion} but jar is ${jarVersion}`);
  }
  // The stub jars below pair with the staged launcher through its marker, as install.sh requires.
  const stagedShim = shimMarkers(join(distDir, "splice-launch"));
  if (stagedShim instanceof Error) return fail(`release accept: ${stagedShim.message}`);

  // `sha256sum -c sha256sums.txt`, and then the leg that line cannot do: the manifest's names are
  // exactly what is STAGED. The old check counted lines against a hand copy of the asset list — a
  // denominator taken from the list being checked (§24). The directory is the denominator now.
  const mismatched = manifest.assets.filter((asset) => sha256(join(distDir, asset)) !== manifest.sums.get(asset));
  if (mismatched.length > 0) {
    for (const asset of mismatched) console.error(`${asset}: FAILED`);
    return fail(`sha256sum: WARNING: ${mismatched.length} computed checksum(s) did NOT match`);
  }
  const staged = new Set(manifest.assets);
  const onDisk = new Set(readdirSync(distDir));
  onDisk.delete(SUMS);
  if (staged.size !== onDisk.size || [...onDisk].some((name) => !staged.has(name))) {
    return fail("release accept: sha256sums.txt does not cover the exact asset set");
  }

  if (!staged.has("THIRD_PARTY_NOTICES.md")) {
    return fail("release accept: THIRD_PARTY_NOTICES.md is missing from the release");
  }

  // ── the compliance documents, and the jar's own copies of them ───────────────────────────────
  const bom = JSON.parse(readFileSync(join(distDir, "bom.cdx.json"), "utf8")) as Record<string, unknown>;
  const licenses = JSON.parse(readFileSync(join(distDir, "dependency-licenses.json"), "utf8")) as Record<string, unknown>;
  if (bom.bomFormat !== "CycloneDX" || !Array.isArray(bom.components) || bom.components.length === 0) {
    return fail("release accept: SBOM is not a non-empty CycloneDX document");
  }
  // Mirror of actions/attest's checkIsCycloneDX: publish rejects a BOM lacking ANY of these, so the
  // acceptance gate must too (v0.1.1's first tag run failed only at publish time).
  if (!bom.bomFormat || !bom.serialNumber || !bom.specVersion) {
    return fail("release accept: SBOM would fail actions/attest detection (needs bomFormat + serialNumber + specVersion)");
  }
  if (!String(bom.serialNumber ?? "").startsWith("urn:uuid:")) {
    return fail("release accept: SBOM serialNumber must be a urn:uuid (deterministic, content-derived)");
  }
  if (!Array.isArray(licenses.dependencies) || licenses.dependencies.length === 0) {
    return fail("release accept: dependency-license inventory is empty");
  }
  for (const [sidecar, entry] of EMBEDDED) {
    let packaged: Buffer;
    try {
      packaged = zipEntry(jar, entry);
    } catch (error) {
      return fail(`release accept: ${sidecar} differs from ${entry} in splice.jar (${String(error)})`);
    }
    if (!packaged.equals(readFileSync(join(distDir, sidecar)))) {
      return fail(`release accept: ${sidecar} differs from ${entry} in splice.jar`);
    }
  }
  try {
    requireSeatdAssets(distDir, manifest, rehearsalPin ?? readSeatdPin(repoRoot));
  } catch (error) {
    return fail(`release accept: ${error instanceof Error ? error.message : String(error)}`);
  }

  // ── the sign-in check and the install rehearsal, over this exact bundle ──────────────────────
  // At the same time since Dec 28, 2026: each uses its own sandboxes and only reads the bundle, and one after the other
  // they were three minutes of the worker that ended last on main.
  const e2eCli = join(repoRoot, "tools", "e2e", "index.ts");
  const signingIn = existsSync(e2eCli) ? acceptJourneys(repoRoot, distDir, jar, ":accountJourneys") : undefined;
  const version = rehearseInstalls(repoRoot, distDir, expected, jarVersion, stagedShim, manifest.assets, rehearsalPin);
  const signIn = await signingIn;
  if (signIn === null) return fail("release accept: the sign-in check failed");
  if (version instanceof Error) return fail(version.message);

  if (publishedDir) {
    const result = Bun.spawnSync(["bun", "test", "tools/e2e/test/published-recut.test.ts"], {
      cwd: repoRoot, stdout: "inherit", stderr: "inherit",
      env: { ...Bun.env, SPLICE_RECUT_FROM: publishedDir, SPLICE_RECUT_DIST: resolve(distDir) },
    });
    if (result.exitCode !== 0) return fail("release accept: published-install recut failed");
  }
  if (process.env.SPLICE_RELEASE_EVIDENCE === "1") {
    if (!process.env.GITHUB_OUTPUT || !signIn) return fail("release accept: missing release evidence output or sign-in suite");
    const assets = { ...Object.fromEntries(manifest.sums), [SUMS]: sha256(join(distDir, SUMS)) };
    const upgrade = await acceptJourneys(repoRoot, distDir, stagedJourneyJar(distDir, assets, "linux"), ":publishedUpgrade");
    if (!upgrade || upgrade.buildFingerprint !== signIn.buildFingerprint) {
      return fail("release accept: published upgrade did not exercise the accepted build");
    }
    appendFileSync(process.env.GITHUB_OUTPUT, `assets=${JSON.stringify({ ...assets, ...upgrade })}\nmanifest=${assets[SUMS]}\n`);
  }
  console.log(`release accept: OK (${version})`);
  return 0;
}

/** install.sh against the staged bundle: every channel it installs from, and every bundle it must refuse. Returns the
 *  installed command's version line. */
function rehearseInstalls(
  repoRoot: string, distDir: string, expected: string, jarVersion: string, stagedShim: ShimMarkers,
  assets: readonly string[], rehearsalPin?: SeatdPin,
): string | Error {
  // ── install.sh, against these exact bytes ────────────────────────────────────────────────────
  const first = makeSandbox();
  const localEnv = {
    ...sandboxEnv(first),
    SPLICE_RELEASE_BASE_URL: `file://${distDir}`,
    PATH: `${first.bin}:${Bun.env.PATH ?? ""}`,
  };
  if (rehearsalPin) {
    const pinPath = join(first.dir, "rehearsal-pin.json");
    writeFileSync(pinPath, JSON.stringify(rehearsalPin));
    Object.assign(localEnv, { JAVA_TOOL_OPTIONS: sandboxEnv(first).JAVA_TOOL_OPTIONS + " -Dsplice.seatdPinFile=" + pinPath });
  }
  const installed = runInstall(distDir, first, localEnv);
  if (!installed.ok) return new Error(installed.output);
  const command = join(first.bin, "splice");
  const isCommand = (() => {
    try {
      return lstatSync(command).isSymbolicLink() && existsSync(command);
    } catch (err) {
      if (isErrno(err, "ENOENT", "ENOTDIR")) return false;
      recordHandledError("release.accept.lstatCommand", err);
      return false;
    }
  })();
  if (!isCommand) return new Error("release accept: installed splice command is missing or dangling");
  const version = runInstalled(first, ["version"], { ...sandboxEnv(first), SPLICE_JAR: join(first.share, "splice.jar") });
  if (!version.startsWith("splice ")) return new Error(`release accept: unexpected version output: ${version}`);
  if (expected !== "" && version !== `splice ${expected}`) {
    return new Error(`release accept: expected 'splice ${expected}', got '${version}'`);
  }
  // The remote URL tests intercept curl only. Reuse the runtime from the file install so the JVM
  // never attempts a real network download while these cases exercise the shell's channel selection.
  const runtime = Bun.which("seatd", { PATH: first.bin });
  if (!runtime || !existsSync(join(dirname(realpathSync(runtime)), "seatd-pipe"))) {
    return new Error("release accept: installed seatd runtime is incomplete");
  }
  if (!rehearsalPin) {
    const pin = readSeatdPin(repoRoot);
    const pipe = join(dirname(realpathSync(runtime)), "seatd-pipe");
    const launcher = Bun.spawnSync([pipe, "--version"], { env: localEnv, stdout: "pipe", stderr: "pipe" });
    if (launcher.exitCode !== 0 || launcher.stdout.toString().split("\n")[0]?.trim() !== pin.version) {
      return new Error(`release accept: the installed seatd-pipe must report ${pin.version}`);
    }
  }
  const runtimeDir = dirname(realpathSync(runtime));

  // Exercise the genuine remote-release path without network access. The fake downloader serves the
  // staged assets, while the fake GitHub CLI records any unexpected runtime calls.
  const network = fakeNetwork();
  const remote = makeSandbox();
  const fakeEnv = (sandbox: ReturnType<typeof makeSandbox>) => ({
    ...sandboxEnv(sandbox),
    SPLICE_FAKE_RELEASE_ASSETS: distDir,
    SPLICE_FAKE_CURL_LOG: network.curlLog,
    SPLICE_FAKE_GH_LOG: network.ghLog,
    PATH: `${network.dir}:${sandbox.bin}:${runtimeDir}:${Bun.env.PATH ?? ""}`,
  });
  // The MCP hub's pair is fetched only where install.sh installs it: Linux x86_64, from a bundle that carries it.
  const hubAssets =
    process.platform === "linux" && process.arch === "x64" && assets.includes("splice-mcp-holder")
      ? ["splice-mcp-holder", "splice-mcp-front"]
      : [];
  // The jar install.sh takes since Nov 12, 2026: this platform's own where the bundle lists one, splice.jar where it
  // does not. The sums are asked for first, since they say which jars the release has.
  const ownJar = platformJar();
  const jarAsset = ownJar !== null && assets.includes(ownJar) ? ownJar : "splice.jar";
  const ghCalls = (): string[] =>
    (existsSync(network.ghLog) ? readFileSync(network.ghLog, "utf8") : "").split("\n").filter((line) => line !== "");
  const resetLogs = () => {
    writeFileSync(network.ghLog, "");
    writeFileSync(network.curlLog, "");
  };
  const urls = (): string[] =>
    (existsSync(network.curlLog) ? readFileSync(network.curlLog, "utf8") : "").split("\n").filter((line) => line !== "");

  resetLogs();
  const remoteRun = runInstall(distDir, remote, {
    ...fakeEnv(remote),
    SPLICE_RELEASE_BASE_URL: "https://example.invalid/splice-release",
  });
  if (!remoteRun.ok) return new Error(remoteRun.output);
  if (ghCalls().length !== 0) {
    return new Error(`release accept: remote install unexpectedly invoked gh:\n${readFileSync(network.ghLog, "utf8")}`);
  }

  // With no channel override, every download must come from splice.torad.ai's stable-only `latest`.
  resetLogs();
  const stable = makeSandbox();
  const stableRun = runInstall(distDir, stable, fakeEnv(stable));
  if (!stableRun.ok) return new Error(stableRun.output);
  const stableBase = `${RELEASE_SITE}/latest`;
  const expectedStable = [`${stableBase}/sha256sums.txt`, `${stableBase}/${jarAsset}`, `${stableBase}/splice-launch`, ...hubAssets.map((asset) => `${stableBase}/${asset}`)];
  if (urls().join("\n") !== expectedStable.join("\n")) {
    return new Error("release accept: default install did not use the exact stable latest URLs");
  }
  if (ghCalls().length !== 0) {
    return new Error(`release accept: stable install unexpectedly invoked gh:\n${readFileSync(network.ghLog, "utf8")}`);
  }
  rmSync(stable.dir, { recursive: true, force: true });

  // Stable and prerelease pins must send every download to their exact tag.
  for (const pinned of [`v${jarVersion}`, "v9.8.7-beta.6"]) {
    resetLogs();
    const versioned = makeSandbox();
    const run = runInstall(distDir, versioned, { ...fakeEnv(versioned), SPLICE_VERSION: pinned });
    if (!run.ok) return new Error(run.output);
    const base = `${RELEASE_SITE}/${pinned}`;
    const expectedVersioned = [`${base}/sha256sums.txt`, `${base}/${jarAsset}`, `${base}/splice-launch`, ...hubAssets.map((asset) => `${base}/${asset}`)];
    if (urls().join("\n") !== expectedVersioned.join("\n")) {
      return new Error(`release accept: ${pinned} install did not use the exact version-pinned URLs`);
    }
    if (ghCalls().length !== 0) {
      return new Error(`release accept: ${pinned} install unexpectedly invoked gh:\n${readFileSync(network.ghLog, "utf8")}`);
    }
    rmSync(versioned.dir, { recursive: true, force: true });
  }

  // A failed remote checksum check must abort before the candidate artifacts replace an existing live pair.
  const badRemoteAssets = mkdtempSync(join(tmpdir(), "release-accept-bad-remote-"));
  copyBundle(distDir, badRemoteAssets);
  writeFileSync(join(badRemoteAssets, jarAsset), "\ntampered\n", { flag: "a" });
  writeFileSync(join(remote.share, "splice.jar"), "previous jar\n");
  writeFileSync(join(remote.share, "splice-launch"), "previous shim\n");
  const refused = runInstall(distDir, remote, {
    ...fakeEnv(remote),
    SPLICE_RELEASE_BASE_URL: "https://example.invalid/splice-release",
    SPLICE_FAKE_RELEASE_ASSETS: badRemoteAssets,
  });
  rmSync(badRemoteAssets, { recursive: true, force: true });
  if (refused.ok) return new Error("release accept: tampered remote download unexpectedly installed");
  if (readFileSync(join(remote.share, "splice.jar"), "utf8") !== "previous jar\n") {
    return new Error("release accept: tampered remote download replaced the live jar");
  }
  if (readFileSync(join(remote.share, "splice-launch"), "utf8") !== "previous shim\n") {
    return new Error("release accept: tampered remote download replaced the live shim");
  }
  rmSync(network.dir, { recursive: true, force: true });
  rmSync(remote.dir, { recursive: true, force: true });

  // ── a jar made for another machine ───────────────────────────────────────────────────────────
  const otherMachine = otherMachineJarProblem(distDir, assets, runtimeDir);
  rmSync(first.dir, { recursive: true, force: true });
  if (otherMachine) return new Error(otherMachine);

  // ── bundles that must NOT install ────────────────────────────────────────────────────────────
  const corrupt = mkdtempSync(join(tmpdir(), "release-accept-corrupt-"));
  copyBundle(distDir, corrupt);
  // The jar the install takes is the one whose bytes must be refused; a changed splice.jar is not read here.
  writeFileSync(join(corrupt, jarAsset), "\ncorrupt\n", { flag: "a" });
  const corruptProblem = assertFailedWithoutSuccess(corrupt, "checksum mismatch");
  rmSync(corrupt, { recursive: true, force: true });
  if (corruptProblem) return new Error(corruptProblem);

  const missingShim = mkdtempSync(join(tmpdir(), "release-accept-noshim-"));
  copyBundle(distDir, missingShim);
  rmSync(join(missingShim, "splice-launch"));
  const missingProblem = assertFailedWithoutSuccess(missingShim, "missing launcher");
  rmSync(missingShim, { recursive: true, force: true });
  if (missingProblem) return new Error(missingProblem);

  // The two java stubs below only need to be FIRST on PATH; the bundle they install from is the
  // staged one (the script copied dist/ beside each stub, which nothing then read).
  const dangling = mkdtempSync(join(tmpdir(), "release-accept-dangling-"));
  danglingJava(dangling, stagedShim.shim, stagedShim.gateway);
  const danglingSandbox = makeSandbox();
  const danglingRun = runInstall(distDir, danglingSandbox, {
    ...sandboxEnv(danglingSandbox),
    SPLICE_RELEASE_BASE_URL: `file://${distDir}`,
    PATH: `${dangling}:${Bun.env.PATH ?? ""}`,
  });
  rmSync(dangling, { recursive: true, force: true });
  rmSync(danglingSandbox.dir, { recursive: true, force: true });
  if (danglingRun.ok) return new Error(`release accept: dangling command unexpectedly succeeded\n${danglingRun.output}`);
  if (danglingRun.output.includes("splice: installed")) {
    return new Error(`release accept: dangling command printed success\n${danglingRun.output}`);
  }
  if (!danglingRun.output.includes("missing or dangling")) {
    return new Error(`release accept: dangling command failed for another reason\n${danglingRun.output}`);
  }

  const rollback = mkdtempSync(join(tmpdir(), "release-accept-rollback-"));
  failingInstallJava(rollback, stagedShim.shim, stagedShim.gateway);
  const rollbackSandbox = makeSandbox();
  writeFileSync(join(rollbackSandbox.share, "splice.jar"), "previous jar\n");
  writeFileSync(join(rollbackSandbox.share, "splice-launch"), "previous shim\n");
  const rollbackRun = runInstall(distDir, rollbackSandbox, {
    ...sandboxEnv(rollbackSandbox),
    SPLICE_RELEASE_BASE_URL: `file://${distDir}`,
    PATH: `${rollback}:${Bun.env.PATH ?? ""}`,
  });
  rmSync(rollback, { recursive: true, force: true });
  if (rollbackRun.ok) {
    return new Error(`release accept: post-commit install failure unexpectedly succeeded\n${rollbackRun.output}`);
  }
  if (!rollbackRun.output.includes("command installation failed; previous installation restored")) {
    return new Error(`release accept: post-commit install failure did not reach its rollback\n${rollbackRun.output}`);
  }
  const restoredJar = readFileSync(join(rollbackSandbox.share, "splice.jar"), "utf8");
  const restoredShim = readFileSync(join(rollbackSandbox.share, "splice-launch"), "utf8");
  rmSync(rollbackSandbox.dir, { recursive: true, force: true });
  if (restoredJar !== "previous jar\n") return new Error("release accept: failed install did not restore previous jar");
  if (restoredShim !== "previous shim\n") return new Error("release accept: failed install did not restore previous shim");
  return version;
}

/** `cp -a "$DIST/." "$target/"` for a flat bundle: every staged file, modes included. */
function copyBundle(distDir: string, target: string): void {
  mkdirSync(target, { recursive: true });
  for (const name of readdirSync(distDir)) {
    copyFileSync(join(distDir, name), join(target, name));
    chmodSync(join(target, name), statSync(join(distDir, name)).mode & 0o7777);
  }
}
