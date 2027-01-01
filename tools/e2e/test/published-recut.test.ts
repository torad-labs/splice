// The recut of a published release, rehearsed in a throwaway HOME. Two ways in, one flow:
//   - release accept --recut-from sets SPLICE_RECUT_FROM and SPLICE_RECUT_DIST: two real bundles. Neither the pin nor gh is stubbed.
//   - SPLICE_RECUT_BASE_JAR names a jar built from this checkout: the rehearsal derives two synthetic published bundles
//     from it, the same version with distinct builds (another fingerprint in the jar, another seatd), and runs the same
//     flow before any pin names the recut. The seatd pin and gh are stubbed there, and only there.
//
// What the flow proves beyond the bytes on disk: after a rollback the SERVING daemon is the saved build. The version is
// the same on both sides of a recut and the path holds the saved jar either way, so the evidence is the daemon's own:
// /health pid, the instrumentation status (process_id, identity.build) and the jar the process holds open. A saved seatd
// is launched directly, and which one ran is read from the process, never from the path it was started by.
//
// Recipe, on a machine that can build, from the checkout:
//   ./gradlew :app:shadowJar
//   SPLICE_RECUT_BASE_JAR=$PWD/app/build/libs/app-all.jar bun test tools/e2e/test/published-recut.test.ts
// Without the variable, the stand-in daemon and seatd tests below still run, and the flow is skipped.
import { afterAll, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { readManifest, SUMS } from "../../release/src/lib/dist.ts";
import { platformJar } from "../../release/src/lib/sandbox.ts";
import { shimMarkers } from "../../release/src/lib/shim.ts";
import { seatdFixture } from "../../release/test/seatd-fixture.ts";
import { allocateFreePort, createEnvSandbox, currentSeatdPlatform, runPty, runQuiet, sha256File } from "./env-e2e-harness.ts";
import {
  awaitServing, isJar, jarFingerprint, launchHeldOnStdin, launchServing, observeProcess, procEvidence, ranBytes, recutJar,
  seatdDirs, servingDaemon, stubJar, type Launched,
} from "./recut-rehearsal.ts";

interface Bundle {
  readonly dir: string;
  readonly jar: string;
  readonly sums: ReadonlyMap<string, string>;
  digest(asset: string): string;
  /** Rehearsal only: the pin naming this build's seatd archives, and the build its stand-in seatd says it is. */
  readonly rehearsal?: { readonly pin: string; readonly label: string };
}

function bundle(dir: string, rehearsal?: Bundle["rehearsal"]): Bundle {
  const manifest = readManifest(dir);
  if (manifest instanceof Error) throw manifest;
  const localJar = platformJar();
  const jar = localJar && manifest.sums.has(localJar) ? localJar : "splice.jar";
  function digest(asset: string): string {
    const value = sums.get(asset);
    if (!value) throw new Error(`No published checksum for ${asset} in ${dir}`);
    return value;
  }
  const sums = manifest.sums;
  return { dir, jar, sums, digest, rehearsal };
}

async function executableDigest(archive: string, member: string) {
  const proc = Bun.spawn(["tar", "-xzOf", archive, member], { stdout: "pipe", stderr: "inherit" });
  const hash = new Bun.CryptoHasher("sha256");
  for await (const bytes of proc.stdout) hash.update(bytes);
  expect(await proc.exited).toBe(0);
  return hash.digest("hex");
}

const scratch: string[] = [];
afterAll(() => {
  for (const dir of scratch) rmSync(dir, { recursive: true, force: true });
});

function tempDir(prefix: string): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  scratch.push(dir);
  return dir;
}

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if ((err as { code?: string }).code === "ESRCH") return false;
    throw err;
  }
}

async function gone(pid: number): Promise<boolean> {
  for (let tries = 0; tries < 100 && alive(pid); tries++) await Bun.sleep(100);
  return !alive(pid);
}

async function recut(original: Bundle, candidate: Bundle) {
  // The release's own tag, as its launcher names it: published bundles and rehearsal bundles agree on it.
  const markers = shimMarkers(join(original.dir, "splice-launch"));
  if (markers instanceof Error) throw markers;
  const tag = `v${markers.gateway}`;
  const platform = currentSeatdPlatform();
  const member = `seatd-0.1.0-${platform}/seatd`;
  const asset = `seatd-0.1.0-${platform}.tar.gz`;
  for (const b of [original, candidate]) {
    for (const name of [b.jar, "install.sh", "splice-launch", asset]) {
      expect(await sha256File(join(b.dir, name)), name).toBe(b.digest(name));
    }
  }
  const [oldExe, nextExe] = await Promise.all([executableDigest(join(original.dir, asset), member), executableDigest(join(candidate.dir, asset), member)]);
  expect(oldExe).not.toBe(nextExe);
  expect(original.digest(original.jar)).not.toBe(candidate.digest(candidate.jar));
  // The build a running daemon reports is the fingerprint its jar carries: the two builds must differ in it, or a
  // daemon of one could not be told from a daemon of the other.
  const [fpOriginal, fpCandidate] = await Promise.all([jarFingerprint(join(original.dir, original.jar)), jarFingerprint(join(candidate.dir, candidate.jar))]);
  expect(fpOriginal).not.toBe(fpCandidate);

  let active = original;
  let corrupt = "";
  const gets: string[] = [];
  const server = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch(req) {
    const match = new RegExp(`^/(?:latest|${tag.replaceAll(".", "\\.")})/([^/]+)$`).exec(new URL(req.url).pathname);
    const name = match?.[1];
    if (!name || (name !== SUMS && !active.sums.has(name))) return new Response(null, { status: 404 });
    if (req.method === "GET") gets.push(name);
    return new Response(name === corrupt ? "checksum failure fixture" : Bun.file(join(active.dir, name)));
  } });
  const versionUrl = `http://127.0.0.1:${server.port}/${tag}`;
  try {
    for (const consent of [true, false]) {
      active = original;
      // Read at each env() call, so the pin follows the build being installed.
      const sandboxArgs: { gatewayVersion: string; versionUrl: string; seatdPinFile?: string } = { gatewayVersion: markers.gateway, versionUrl };
      if (original.rehearsal) sandboxArgs.seatdPinFile = original.rehearsal.pin;
      const sb = await createEnvSandbox(sandboxArgs);
      const { bin, share, work } = sb.box;
      const env = () => sb.env({ SPLICE_CONFIG: sb.configFile, E2E_MOCK_KEY: "fixture", SPLICE_JAR: "", SPLICE_SHIM: "", GH_TOKEN: "", GITHUB_TOKEN: "",
        GH_CONFIG_DIR: join(sb.box.home, ".config/gh"), SPLICE_RELEASE_BASE_URL: versionUrl });
      const run = (argv: string[]) => runQuiet(argv, { cwd: work, env: env() });
      const update = () => run(["bash", "-c", 'bash -s < "$1"', "bash", join(candidate.dir, "install.sh")]);
      const running: Launched[] = [];
      const serving = (notPid?: number) => awaitServing(sb.controlPort, sb.state, notPid);
      const ready = join(sb.box.dir, "seatd-ready");
      const builds = { original: oldExe, candidate: nextExe };
      /**
       * Launch the seatd in `dir` by its own path and require that the process which ran is exactly `build`: its bytes
       * are that build's and not the other's, and a stand-in also says which build it is. A stand-in is launched as
       * its serving name and seen by /proc or lsof; a real seatd is watched (Linux), or only run and hashed on disk (macOS,
       * where it ends before lsof can look).
       */
      const launch = async (dir: string, build: keyof typeof builds) => {
        const want = builds[build];
        const other = builds[build === "original" ? "candidate" : "original"];
        expect(await sha256File(join(dir, "seatd")), `${dir} holds the other build's bytes`).toBe(want);
        if (original.rehearsal) {
          const served = await launchServing(join(dir, "seatd-daemon"), {}, ready);
          running.push(served);
          expect(ranBytes(served.evidence, want), `${dir} did not run the ${build} build`).toBe(true);
          expect(ranBytes(served.evidence, other), `${dir} ran the other build`).toBe(false);
          expect(readFileSync(ready, "utf8").trim().split(" ")[1], `${dir} names another build`).toBe(build);
          return served;
        }
        const ran = await run([join(dir, "seatd"), "--help"]);
        expect(ran.code, ran.text).toBe(0);
        if (procEvidence) {
          // `seatd legacy` reads JSON from stdin before contacting any daemon, so it stays alive deterministically
          // while the kernel's live executable (/proc/<pid>/exe on Linux, lsof txt vnode on macOS) is hashed.
          const watched = await launchHeldOnStdin(join(dir, "seatd"), ["legacy"], env());
          expect(watched.evidence.exeSha256, `${dir} did not run the ${build} build`).toBe(want);
          expect(watched.evidence.exeSha256, `${dir} ran the other build`).not.toBe(other);
        }
        return undefined;
      };
      try {
        sb.seedMinimalProviderTopology();
        const initial = env();
        if (original.rehearsal) initial.SPLICE_SEATD = consent ? "yes" : "no";
        const start = await runPty(["bash", join(original.dir, "install.sh")], { cwd: work, env: initial,
          trailingReplies: [{ match: "Install seatd? [y/N] ", reply: consent ? "y\n" : "n\n" },
            { match: "continue installing using verified SHA-256? [Y/n] ", reply: "y\n" },
            { match: /run that now to install [^?]+\? \[y\/N\] /, reply: "n\n" },
            // macOS offers Desktop support after the seatd answer; the rehearsal turns no app on.
            { match: "(`splice desktop on`)? [y/N] ", reply: "n\n" }], timeoutMs: 120_000 });
        expect(start.code, start.text).toBe(0);
        const jar = join(share, "splice.jar");
        const exe = join(bin, "seatd");
        const choice = join(sb.state, "seatd.json");
        expect(readFileSync(choice, "utf8")).toContain(consent ? "opted_in" : "declined");
        expect(await sha256File(jar)).toBe(original.digest(original.jar));
        if (consent) expect(await sha256File(exe)).toBe(oldExe);

        // The original serves, with its seatd running: both are what a person has up when the recut arrives.
        let before: Awaited<ReturnType<typeof awaitServing>> | undefined;
        if (consent) {
          await sb.startDaemon();
          before = await serving();
          expect(before.version).toBe(markers.gateway);
          expect(before.fingerprint).toBe(fpOriginal);
          if (procEvidence) expect(ranBytes(await observeProcess(before.pid, isJar), original.digest(original.jar))).toBe(true);
          if (original.rehearsal) {
            const live = seatdDirs(share, "0.1.0").live;
            await launch(live, "original");
          }
        }

        active = candidate;
        if (candidate.rehearsal) sandboxArgs.seatdPinFile = candidate.rehearsal.pin;
        corrupt = candidate.jar;
        const refused = await update();
        expect(refused.code).not.toBe(0);
        expect(refused.text).toContain("verification FAILED");
        expect(await sha256File(jar)).toBe(original.digest(original.jar));
        if (consent) expect(await sha256File(exe)).toBe(oldExe);
        corrupt = "";
        gets.length = 0;
        const result = await update();
        expect(result.code, result.text).toBe(0);
        expect(await sha256File(jar)).toBe(candidate.digest(candidate.jar));
        expect(await sha256File(join(share, "releases/current/splice.jar"))).toBe(candidate.digest(candidate.jar));
        expect(readFileSync(choice, "utf8")).toContain(consent ? "opted_in" : "declined");
        if (!consent) {
          expect(gets).not.toContain(asset);
          expect(existsSync(exe)).toBe(false);
          continue;
        }
        expect(await sha256File(exe)).toBe(nextExe);
        const help = await run([exe, "--help"]);
        expect(help.code, help.text).toBe(0);
        expect(existsSync(join(share, "seatd/0.1.0", ".archive-sha256-" + candidate.digest(asset)))).toBe(true);

        // The recut replaced the files; the seatd that was running is still the original, and the original is saved.
        const afterUpdate = seatdDirs(share, "0.1.0");
        expect(afterUpdate.saved).toHaveLength(1);
        const savedDir = afterUpdate.saved[0]!;
        await launch(savedDir, "original");
        await launch(afterUpdate.live, "candidate");
        if (original.rehearsal) {
          // The first launch took its program from the live path, which now holds the candidate's bytes.
          const first = running[0]!;
          expect(ranBytes(await observeProcess(first.pid), oldExe)).toBe(true);
          expect(ranBytes(await observeProcess(first.pid), nextExe)).toBe(false);
        }

        gets.length = 0;
        const repeat = await update();
        expect(repeat.code, repeat.text).toBe(0);
        const counts = Object.fromEntries([...new Set(gets)].map(name => [name, gets.filter(g => g === name).length]));
        console.info("Repeat Splice GETs by asset:", counts, "seatd archive GETs:", counts[asset] ?? 0);
        expect(counts[candidate.jar]).toBeGreaterThan(0);
        expect(counts[asset] ?? 0).toBe(0);
        console.info("Selected Splice SHA-256:", await sha256File(jar), "seatd SHA-256:", await sha256File(exe));

        // Restart onto the recut: the same version is now served by another build.
        const restart = await run([join(bin, "splice"), "restart"]);
        expect(restart.code, restart.text).toBe(0);
        const recutServing = await serving(before!.pid);
        expect(recutServing.version).toBe(before!.version);
        expect(recutServing.fingerprint).toBe(fpCandidate);
        if (procEvidence) {
          const held = await observeProcess(recutServing.pid, isJar);
          expect(ranBytes(held, candidate.digest(candidate.jar))).toBe(true);
          expect(ranBytes(held, original.digest(original.jar))).toBe(false);
        }

        // The saved jar carries the pin it shipped with, and the rollback runs on it.
        if (original.rehearsal) sandboxArgs.seatdPinFile = original.rehearsal.pin;
        const rollback = await run([join(bin, "splice"), "upgrade", "--rollback", "--now"]);
        expect(rollback.code, rollback.text).toBe(0);
        expect(await sha256File(jar)).toBe(original.digest(original.jar));
        expect(await sha256File(join(share, "splice-launch"))).toBe(original.digest("splice-launch"));
        expect(await jarFingerprint(jar)).toBe(fpOriginal);

        // After the rollback the daemon that serves is the saved build, shown by the process and not by the path or version.
        const afterRollback = await serving(recutServing.pid);
        expect(afterRollback.version).toBe(recutServing.version);
        expect(afterRollback.fingerprint).toBe(fpOriginal);
        expect(await gone(recutServing.pid), "the recut daemon is still up after the rollback").toBe(true);
        if (procEvidence) {
          const held = await observeProcess(afterRollback.pid, isJar);
          expect(ranBytes(held, original.digest(original.jar))).toBe(true);
          expect(ranBytes(held, candidate.digest(candidate.jar))).toBe(false);
        }
        expect(await servingDaemon(sb.controlPort, sb.state)).toEqual(afterRollback);
        console.info("Serving builds (version, pid, fingerprint):",
          { original: [before!.version, before!.pid, fpOriginal], recut: [recutServing.version, recutServing.pid, fpCandidate], afterRollback: [afterRollback.version, afterRollback.pid, afterRollback.fingerprint] });

        // A rollback repoints the jar and leaves seatd alone: the saved original is still the one saved, and launched
        // directly it is the original; the live one is still the recut. The saved jar's own pin names the original
        // archive, and what the site serves is the recut, so no refresh can have replaced either.
        const after = seatdDirs(share, "0.1.0");
        expect(after.saved).toEqual([savedDir]);
        await launch(savedDir, "original");
        await launch(after.live, "candidate");
      } finally {
        // The sandbox goes even when a launched stand-in will not stop, and every stand-in is asked before it does.
        const stops = await Promise.allSettled(running.map((launched) => launched.stop()));
        await sb.cleanup();
        const refused = stops.find((stop) => stop.status === "rejected");
        if (refused) throw (refused as PromiseRejectedResult).reason;
      }
    }
  } finally { server.stop(true); }
}

const real = process.env.SPLICE_RECUT_DIST;
test.skipIf(!real)("published 0.7.0 to recut, then repeat and roll back", async () => {
  const original = bundle(process.env.SPLICE_RECUT_FROM!);
  expect(await sha256File(join(original.dir, SUMS))).toBe(process.env.SPLICE_PUBLISHED_MANIFEST_SHA256 ?? "");
  await recut(original, bundle(real!));
}, 900_000);

// Pre-pin rehearsal, never release evidence: stand-in seatd builds and seatd pins, and a jar re-fingerprinted from one
// built here. It is off whenever a release run is (SPLICE_RECUT_DIST), so an ambient jar path cannot stand in for one.
// The evidence is itself rehearsed with stand-ins, so a green flow cannot be a blind one.
function fingerprintOf(label: string): string {
  return createHash("sha256").update(label).digest("hex");
}

test.skipIf(!procEvidence)("a serving daemon is told by its process: the version and the jar on disk do not say", async () => {
  const dir = tempDir("recut-daemon-");
  const state = join(dir, "state");
  mkdirSync(state);
  writeFileSync(join(state, "mgmt-key"), "fixture-management-key");
  const base = join(dir, "base.jar");
  const original = fingerprintOf("original");
  await stubJar(base, original);
  expect(await jarFingerprint(base)).toBe(original);
  const recutPath = join(dir, "recut.jar");
  const recutFingerprint = await recutJar(base, recutPath, "recut");
  expect(recutFingerprint).not.toBe(original);
  const [baseSha, recutSha] = [await sha256File(base), await sha256File(recutPath)];
  expect(recutSha).not.toBe(baseSha);

  const installed = join(dir, "splice.jar");
  copyFileSync(base, installed);
  const daemon = (port: number) => Bun.spawn([process.execPath, join(import.meta.dir, "../fixtures/recut-daemon.ts"), "--jar", installed, "--port", String(port), "--state", state],
    { stdin: "ignore", stdout: "ignore", stderr: "inherit" });
  const port = await allocateFreePort();
  const first = daemon(port);
  try {
    const serving = await awaitServing(port, state);
    expect(serving.version).toBe("0.7.0");
    expect(serving.fingerprint).toBe(original);
    expect(serving.pid).toBe(first.pid);
    expect(ranBytes(await observeProcess(serving.pid, isJar), baseSha)).toBe(true);

    // The path now holds the recut, as after an update: the daemon keeps the build it loaded.
    renameSync(recutPath, installed);
    expect(await sha256File(installed)).toBe(recutSha);
    const still = await servingDaemon(port, state);
    expect(still).toEqual(serving);
    const held = await observeProcess(serving.pid, isJar);
    expect(ranBytes(held, baseSha)).toBe(true);
    expect(ranBytes(held, recutSha)).toBe(false);
    expect(held.held[0]!.target).toEndWith("(deleted)");

    // A daemon started now serves the recut: same version, another build, another process.
    first.kill("SIGTERM");
    await first.exited;
    const second = daemon(port);
    try {
      const next = await awaitServing(port, state, serving.pid);
      expect(next.version).toBe(serving.version);
      expect(next.fingerprint).toBe(recutFingerprint);
      expect(next.pid).not.toBe(serving.pid);
      expect(ranBytes(await observeProcess(next.pid, isJar), recutSha)).toBe(true);
    } finally {
      second.kill("SIGTERM");
      await second.exited;
    }
  } finally {
    if (first.exitCode === null) first.kill("SIGKILL");
  }
  // An unauthenticated or wrong-key caller is refused, so the status route cannot be read without the key.
  writeFileSync(join(state, "mgmt-key"), "another-key");
  const second = daemon(port);
  try {
    for (let tries = 0; tries < 100 && !(await fetch(`http://127.0.0.1:${port}/health`).then((r) => r.ok, () => false)); tries++) await Bun.sleep(100);
    writeFileSync(join(state, "mgmt-key"), "fixture-management-key");
    await expect(servingDaemon(port, state)).rejects.toThrow("401");
  } finally {
    second.kill("SIGTERM");
    await second.exited;
  }
}, 60_000);

test.skipIf(!procEvidence)("a saved seatd launched directly shows which build ran, even after its directory was exchanged", async () => {
  const { repoRoot } = layout();
  const dir = tempDir("recut-seatd-");
  const archives = new Map<string, { archive: string; exe: string }>();
  for (const build of ["original", "candidate"]) {
    const here = join(dir, build);
    mkdirSync(here);
    const fixture = seatdFixture(repoRoot, here, build);
    const platform = currentSeatdPlatform();
    const archive = join(fixture.upstream, fixture.pin.platforms[platform].asset);
    const exe = await executableDigest(archive, `seatd-${fixture.pin.version}-${platform}/seatd`);
    archives.set(build, { archive, exe });
  }
  expect(archives.get("original")!.exe).not.toBe(archives.get("candidate")!.exe);
  const unpack = (build: string, to: string) => {
    mkdirSync(to, { recursive: true });
    const result = Bun.spawnSync(["tar", "-xzf", archives.get(build)!.archive, "-C", to, "--strip-components=1"]);
    expect(result.exitCode, result.stderr.toString()).toBe(0);
  };
  const live = join(dir, "share/seatd/0.1.0");
  const saved = join(dir, "share/seatd/.rollback/0.1.0-saved");
  unpack("original", live);
  const ready = join(dir, "ready");
  const running: Launched[] = [];
  try {
    const original = await launchServing(join(live, "seatd-daemon"), {}, ready);
    running.push(original);
    expect(ranBytes(original.evidence, archives.get("original")!.exe)).toBe(true);
    expect(readFileSync(ready, "utf8").trim().split(" ")[1]).toBe("original");

    // The recut: the candidate takes the live path, the original is saved beside it, as the installer exchanges them.
    unpack("candidate", saved);
    const swap = join(dir, "share/seatd/.swap");
    renameSync(live, swap);
    renameSync(saved, live);
    renameSync(swap, saved);
    expect(await sha256File(join(live, "seatd"))).toBe(archives.get("candidate")!.exe);
    expect(await sha256File(join(saved, "seatd"))).toBe(archives.get("original")!.exe);

    // The daemon that was already up still ran the original, though its path is now the saved one and the live path says otherwise.
    const kept = await observeProcess(original.pid);
    expect(ranBytes(kept, archives.get("original")!.exe)).toBe(true);
    expect(ranBytes(kept, archives.get("candidate")!.exe)).toBe(false);
    expect(kept.held[0]!.target.startsWith(realpathSync(saved))).toBe(true); // the kernel names real paths
    expect(kept.startTicks).toBe(original.evidence.startTicks);

    // Launching each directory by its own path is told apart by the process and by what it says of itself.
    const fromSaved = await launchServing(join(saved, "seatd-daemon"), {}, ready);
    running.push(fromSaved);
    expect(ranBytes(fromSaved.evidence, archives.get("original")!.exe)).toBe(true);
    expect(readFileSync(ready, "utf8").trim().split(" ")[1]).toBe("original");
    const fromLive = await launchServing(join(live, "seatd-daemon"), {}, ready);
    running.push(fromLive);
    expect(ranBytes(fromLive.evidence, archives.get("candidate")!.exe)).toBe(true);
    expect(ranBytes(fromLive.evidence, archives.get("original")!.exe)).toBe(false);
    expect(readFileSync(ready, "utf8").trim().split(" ")[1]).toBe("candidate");
    expect(new Set([original.pid, fromSaved.pid, fromLive.pid]).size).toBe(3);
  } finally {
    for (const launched of running) await launched.stop();
  }
}, 60_000);

test("a daemon that names no version or no boot is not taken for a serving one", async () => {
  const state = tempDir("recut-unnamed-");
  writeFileSync(join(state, "mgmt-key"), "fixture-management-key");
  const build = `compiled-artifact-inputs-sha256:${fingerprintOf("unnamed")}`;
  const answering = (health: object, identity: object) => Bun.serve({ hostname: "127.0.0.1", port: 0, fetch(request) {
    return Response.json(new URL(request.url).pathname === "/health" ? { ok: true, pid: process.pid, ...health } : { process_id: process.pid, identity });
  } });
  const whole = answering({ version: "0.7.0" }, { build, bootId: "boot-one" });
  const versionless = answering({}, { build, bootId: "boot-one" });
  const bootless = answering({ version: "0.7.0" }, { build });
  try {
    expect(await servingDaemon(whole.port!, state)).toEqual({ pid: process.pid, version: "0.7.0", fingerprint: fingerprintOf("unnamed"), bootId: "boot-one" });
    await expect(servingDaemon(versionless.port!, state)).rejects.toThrow("names no version");
    await expect(servingDaemon(bootless.port!, state)).rejects.toThrow("names no boot");
  } finally {
    for (const server of [whole, versionless, bootless]) server.stop(true);
  }
});

test.skipIf(!procEvidence)("a launch that cannot be observed leaves no process behind", async () => {
  const dir = tempDir("recut-unobserved-");
  const program = join(dir, "serving");
  // It holds itself open on descriptor 3, so the look at its open files reaches `holds`.
  writeFileSync(program, `#!/bin/sh\nexec 3<"$0"\necho $$ > "$SEATD_FIXTURE_READY"\nexec sleep 60\n`, { mode: 0o755 });
  const ready = join(dir, "ready");
  await expect(launchServing(program, {}, ready, () => {
    throw new Error("the look failed");
  })).rejects.toThrow("the look failed");
  const pid = Number(readFileSync(ready, "utf8"));
  try {
    expect(pid).toBeGreaterThan(0);
    expect(alive(pid), "the launch outlived its failed observation").toBe(false);
  } finally {
    if (alive(pid)) process.kill(pid, "SIGKILL");
  }
});

test("sandbox stop ends a detached launch without trusting the control listener", async () => {
  const sb = await createEnvSandbox({ gatewayVersion: "0.7.0", versionUrl: "http://127.0.0.1:1/v0.7.0" });
  const forgotten: Array<ReturnType<typeof Bun.spawn>> = [];
  const impostors: Array<ReturnType<typeof Bun.serve>> = [];
  try {
    writeFileSync(join(sb.state, "mgmt-key"), "fixture-management-key");
    const jar = join(sb.box.dir, "splice.jar");
    await stubJar(jar, fingerprintOf("harness"));
    const wrapper = Bun.spawn([join(sb.tools, "nohup"), process.execPath, join(import.meta.dir, "../fixtures/recut-daemon.ts"),
      "--jar", jar, "--port", String(sb.controlPort), "--state", sb.state],
      { env: sb.env(), stdin: "ignore", stdout: "ignore", stderr: "inherit" });
    forgotten.push(wrapper);
    const serving = await awaitServing(sb.controlPort, sb.state);
    await sb.stopDaemon();
    expect(await gone(serving.pid), "the daemon outlived the sandbox's stop").toBe(true);

    // A successor arriving after stop must fail before running its payload.
    const lateMarker = join(sb.box.dir, "late-child");
    const late = Bun.spawn([join(sb.tools, "nohup"), "touch", lateMarker], { env: sb.env() });
    expect(await late.exited).not.toBe(0);
    expect(existsSync(lateMarker)).toBe(false);

    // A bystander whose cwd is inside the sandbox, and an impostor that answers on the control port with the
    // bystander's pid: neither was started by the sandbox, and the management key must never reach the impostor.
    const bystander = Bun.spawn(["sleep", "60"], { cwd: sb.box.work, stdin: "ignore", stdout: "ignore", stderr: "ignore" });
    forgotten.push(bystander);
    const seen: Array<string | null> = [];
    impostors.push(Bun.serve({ hostname: "127.0.0.1", port: sb.controlPort, fetch(request) {
      seen.push(request.headers.get("authorization"));
      return Response.json({ ok: true, version: "0.7.0", pid: bystander.pid });
    } }));
    await sb.stopDaemon();
    expect(alive(bystander.pid), "the sandbox ended a process it did not launch").toBe(true);
    expect(seen, "teardown must not contact the listener at all").toEqual([]);
  } finally {
    for (const impostor of impostors) impostor.stop(true);
    for (const proc of forgotten) if (proc.exitCode === null) proc.kill("SIGKILL");
    await Promise.all(forgotten.map((proc) => proc.exited));
    await sb.cleanup();
  }
}, 60_000);
