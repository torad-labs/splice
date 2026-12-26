import { copyFileSync, mkdirSync, readFileSync, realpathSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { readManifest } from "../../release/src/lib/dist.ts";
import { platformJar } from "../../release/src/lib/sandbox.ts";
import { shimMarkers } from "../../release/src/lib/shim.ts";
import { journeyAssets } from "../src/matrix/journey-results.ts";
import { stageReleaseDigests } from "../src/matrix/in-cell-mocks.ts";
import type { MatrixSharedBundle } from "../src/matrix/seeders.ts";
import { jarFingerprint, recutJar, sha256Stream } from "./recut-rehearsal.ts";

export interface Release {
  version: string;
  fingerprint: string;
}

async function command(args: string[]) {
  const child = Bun.spawn(args, { stdout: "ignore", stderr: "inherit" });
  if (await child.exited !== 0) throw new Error(`Could not prepare systemd fixture with ${args[0]}`);
}

// Versions.kt declares const vals, not a resource: Kotlin inlines them, including into "splice X"
// in Command.Version. Replace equal-width ASCII markers only in Splice's own classes in a test copy.
// A different launcher generation makes systemd run the unit's start hooks rather than signal HUP.
export async function distinctRelease(bundle: MatrixSharedBundle, root: string, shared: string): Promise<Release> {
  const version = bundle.gatewayVersion.replace(/^\d/, (digit) => digit === "9" ? "8" : "9");
  const shim = bundle.shimVersion.replace(/\d$/, (digit) => digit === "0" ? "1" : String(Number(digit) - 1));
  if (version === bundle.gatewayVersion || version === "99.9.9" || shim === bundle.shimVersion) {
    throw new Error("Cannot construct a distinct supervisor fixture from these version markers");
  }
  const jar = join(shared, "candidate.jar");
  const fingerprint = await recutJar(bundle.jarPath, jar, "systemd-distinct");
  const classes = join(root, "classes");
  mkdirSync(classes);
  await command(["unzip", "-qq", jar, "splice/*.class", "-d", classes]);
  const jarTool = Bun.which("jar") ?? join(dirname(realpathSync(Bun.which("java")!)), "jar");
  const update = [jarTool, "--update", "--file", jar];
  for await (const name of new Bun.Glob("splice/**/*.class").scan(classes)) {
    const path = join(classes, name);
    const bytes = readFileSync(path);
    let changed = false;
    for (const [from, to] of [[bundle.gatewayVersion, version], [bundle.shimVersion, shim]] as const) {
      for (let i = bytes.indexOf(from); i !== -1; i = bytes.indexOf(from, i + from.length)) {
        bytes.write(to, i, "ascii");
        changed = true;
      }
    }
    if (!changed) continue;
    writeFileSync(path, bytes);
    update.push("-C", classes, name);
  }
  await command(update);
  const launcher = join(shared, "candidate-launch");
  const source = readFileSync(bundle.shimFile, "utf8");
  writeFileSync(launcher, source.replaceAll(bundle.gatewayVersion, version).replaceAll(bundle.shimVersion, shim), {
    mode: 0o755,
  });
  stageReleaseDigests(jar, launcher, bundle.installerPath);
  return { version, fingerprint };
}

export function previousStableDir(): string | undefined {
  const manifest = journeyAssets()?.previousManifest;
  return manifest ? dirname(manifest) : process.env.SPLICE_E2E_PREVIOUS_STABLE_DIR;
}

// The caller stages the published release chosen by the Docker upgrade job. Never use the matrix's
// synthetic "previousVersion" or relabel a recut as that release. Verify the original manifest before
// handing the assets to the offline mock (which generates its own manifest).
export async function previousRelease(
  kind: "stable" | "recut", bundle: MatrixSharedBundle, shared: string,
): Promise<Release> {
  const jar = join(shared, "previous.jar");
  const shim = join(shared, "previous-launch");
  if (kind === "recut") {
    copyFileSync(bundle.shimFile, shim);
    const fingerprint = await recutJar(bundle.jarPath, jar, "systemd-recut");
    return { version: bundle.gatewayVersion, fingerprint };
  }

  const dir = previousStableDir()!;
  const manifest = readManifest(dir);
  if (manifest instanceof Error) throw manifest;
  const platform = platformJar();
  const asset = platform && manifest.sums.has(platform) ? platform : "splice.jar";
  for (const [name, dest] of [
    [asset, jar], ["splice-launch", shim], ["install.sh", join(shared, "previous-install.sh")],
  ] as const) {
    copyFileSync(join(dir, name), dest);
    if (await sha256Stream(dest) !== manifest.sums.get(name)) throw new Error(`Previous stable checksum mismatch: ${name}`);
  }
  const markers = shimMarkers(shim);
  if (markers instanceof Error) throw markers;
  const version = markers.gateway;
  if (!/^\d+\.\d+\.\d+$/.test(version) || Bun.semver.order(version, bundle.gatewayVersion) >= 0) {
    throw new Error(`Expected a stable release older than ${bundle.gatewayVersion}, got ${version}`);
  }
  return { version, fingerprint: await jarFingerprint(jar) };
}
