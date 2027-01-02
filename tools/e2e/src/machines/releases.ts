// The two things a row installs: a published release, exactly as its own manifest describes it, and the build under
// test. Both reach the machine through one loopback server on the host, which keeps a line for every file it served.
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../../../gate/src/lib/repo.ts";
import { shimMarkers } from "../../../release/src/lib/shim.ts";
import type { Arch, Host } from "./host.ts";

const SUMS = "sha256sums.txt";
const CDN = "https://splice.torad.ai/download";
/** Releases older than the download site are on GitHub only. */
const GITHUB = "https://github.com/torad-labs/splice/releases/download";
const TAG = /^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;

export interface Assets {
  /** Where the files are on the host. */
  readonly dir: string;
  /** The version the launcher in it says it is. */
  readonly version: string;
  /** Every file its manifest lists, with the checksum the manifest gives. */
  readonly sums: ReadonlyMap<string, string>;
  /** Where a listed file that is not in `dir` yet is fetched from. */
  readonly origin?: string;
}

export function sha256(bytes: Uint8Array | string): string {
  return createHash("sha256").update(bytes).digest("hex");
}

export function parseSums(text: string): Map<string, string> {
  const sums = new Map<string, string>();
  for (const line of text.split("\n")) {
    const match = /^([0-9a-fA-F]{64})\s+\*?(\S+)$/.exec(line.trim());
    if (match) sums.set(match[2]!, match[1]!.toLowerCase());
  }
  return sums;
}

/** The jar an installer on the machine picks from a manifest: the one cut for Linux on its CPU, else the universal one. */
export function guestJar(arch: Arch, sums: ReadonlyMap<string, string>): string {
  const cut = arch === "aarch64" ? "splice-linux-aarch64.jar" : "splice-linux-amd64.jar";
  return sums.has(cut) ? cut : "splice.jar";
}

async function download(url: string): Promise<Uint8Array | number> {
  const response = await fetch(url, { redirect: "follow" });
  return response.ok ? new Uint8Array(await response.arrayBuffer()) : response.status;
}

/** One listed file of a release, from the cache or from the release's origin, never kept unless its checksum matches. */
export async function asset(assets: Assets, name: string): Promise<Uint8Array | Error> {
  const wanted = assets.sums.get(name);
  if (!/^[A-Za-z0-9._-]+$/.test(name) || (!wanted && name !== SUMS)) return new Error(`${name} is not a file of this release`);
  const path = join(assets.dir, name);
  if (existsSync(path)) return readFileSync(path);
  if (!wanted || !assets.origin) return new Error(`${name} is not in this release's folder`);
  const bytes = await download(`${assets.origin}/${name}`);
  if (typeof bytes === "number") return new Error(`${assets.origin}/${name} answered ${bytes}`);
  if (sha256(bytes) !== wanted) return new Error(`${name} does not match the checksum its release lists`);
  const part = `${path}.${process.pid}.part`;
  writeFileSync(part, bytes);
  renameSync(part, path);
  return bytes;
}

/** A published release: its manifest, installer, launcher and the jar the machine will pick, verified and cached. */
export async function published(host: Host, tag: string): Promise<Assets> {
  if (!TAG.test(tag)) throw new Error(`machines: "${tag}" is not a release tag (vX.Y.Z)`);
  const dir = join(host.cache, "releases", tag);
  mkdirSync(dir, { recursive: true });
  let origin = `${CDN}/${tag}`;
  if (!existsSync(join(dir, SUMS))) {
    let manifest = await download(`${origin}/${SUMS}`);
    if (manifest === 404) {
      origin = `${GITHUB}/${tag}`;
      manifest = await download(`${origin}/${SUMS}`);
    }
    if (typeof manifest === "number") throw new Error(`machines: no manifest for ${tag} (${origin}/${SUMS} answered ${manifest})`);
    writeFileSync(join(dir, "origin"), origin);
    writeFileSync(join(dir, SUMS), manifest);
  }
  origin = readFileSync(join(dir, "origin"), "utf8");
  const sums = parseSums(readFileSync(join(dir, SUMS), "utf8"));
  const assets: Assets = { dir, version: tag.slice(1), sums, origin };
  for (const name of ["install.sh", "splice-launch", guestJar(host.arch, sums)]) {
    const got = await asset(assets, name);
    if (got instanceof Error) throw new Error(`machines: ${tag}: ${got.message}`);
  }
  const markers = shimMarkers(join(dir, "splice-launch"));
  if (markers instanceof Error) throw markers;
  if (markers.gateway !== assets.version) throw new Error(`machines: ${tag}'s launcher says it is ${markers.gateway}`);
  return assets;
}

export interface Candidate extends Assets {
  /** The commit the build under test was built at, and the tree it names. */
  readonly commit: string;
  readonly tree: string;
  /** Files changed since that commit when the jar was staged. A receipt for a release has none. */
  readonly dirty: readonly string[];
  /** The fat jar's checksum. With the tree, this is what "that exact build" means on a receipt. */
  readonly jarSha256: string;
}

function git(args: string[]): string {
  const ran = Bun.spawnSync(["git", ...args], { cwd: layout().repoRoot, stdout: "pipe", stderr: "pipe" });
  if (ran.exitCode !== 0) throw new Error(`machines: git ${args.join(" ")}: ${ran.stderr.toString().trim()}`);
  return ran.stdout.toString().trim();
}

/** The tree this checkout is at: what receipts of one build are filed under. */
export function checkoutTree(): string {
  return git(["rev-parse", "HEAD^{tree}"]);
}

/**
 * The build under test, laid out as a release: the jar and launcher given (this checkout's own by default), this
 * checkout's installer, and a manifest over the three. It is what `splice upgrade` and the installer are pointed at.
 */
export function candidate(into: string, from: { jar?: string; shim?: string } = {}): Candidate {
  const { repoRoot } = layout();
  const jar = from.jar ?? join(repoRoot, "app/build/libs/app-all.jar");
  const shim = from.shim ?? join(repoRoot, "app/src/main/dist/bin/splice-launch");
  if (!existsSync(jar)) {
    throw new Error(`machines: no jar at ${jar}. Build it with ./gradlew :app:shadowJar -Psplice.allPlatforms=true, or pass --jar`);
  }
  rmSync(into, { recursive: true, force: true });
  mkdirSync(into, { recursive: true });
  copyFileSync(jar, join(into, "splice.jar"));
  copyFileSync(shim, join(into, "splice-launch"));
  copyFileSync(join(repoRoot, "install.sh"), join(into, "install.sh"));
  const sums = new Map<string, string>();
  for (const name of ["splice.jar", "splice-launch", "install.sh"]) sums.set(name, sha256(readFileSync(join(into, name))));
  writeFileSync(join(into, SUMS), [...sums].map(([name, sum]) => `${sum}  ${name}\n`).join(""));
  const markers = shimMarkers(join(into, "splice-launch"));
  if (markers instanceof Error) throw markers;
  const dirty = git(["status", "--porcelain"]).split("\n").filter((line) => line.trim() !== "");
  return {
    dir: into, version: markers.gateway, sums,
    commit: git(["rev-parse", "HEAD"]), tree: git(["rev-parse", "HEAD^{tree}"]), dirty, jarSha256: sums.get("splice.jar")!,
  };
}

export interface Served {
  readonly at: string;
  readonly path: string;
  readonly status: number;
}

/** Serves each mounted release under `/<name>/`, on the host's loopback, and remembers what it was asked for. */
export class ReleaseServer {
  readonly served: Served[] = [];
  private readonly mounts = new Map<string, Assets>();
  private readonly server = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: (request) => this.answer(request) });

  get port(): number {
    return this.server.port!;
  }

  mount(name: string, assets: Assets): void {
    this.mounts.set(name, assets);
  }

  private async answer(request: Request): Promise<Response> {
    const path = new URL(request.url).pathname;
    const [, mount, name, ...rest] = path.split("/");
    const assets = this.mounts.get(mount ?? "");
    const bytes = assets && name && rest.length === 0 ? await asset(assets, name) : new Error("no such release");
    const status = bytes instanceof Error ? 404 : 200;
    this.served.push({ at: new Date().toISOString(), path, status });
    return bytes instanceof Error ? new Response(`${bytes.message}\n`, { status }) : new Response(bytes);
  }

  stop(): void {
    this.server.stop(true);
  }
}
