import { createHash } from "node:crypto";
import { chmodSync, mkdirSync, readFileSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { readSeatdPin, type SeatdPin } from "../src/lib/seatd.ts";

const SYMLINKS = [
  "seat",
  "seatd-pipe",
  "seatd-daemon",
  "seatd-holder",
  "seatd-attach",
  "seatd-send",
  "seatd-web",
  "seatd-workflows",
] as const;

const LINUX_FILES = [
  "libseatd_screen.so",
  "seatd.service",
  "seatd-holder.service",
  "seatd-web.service",
  "seatd-agy-mirror.service",
  "seatd-workflows.service",
] as const;

const DARWIN_FILES = [
  "libseatd_screen.dylib",
  "ai.torad.seatd.plist",
  "ai.torad.seatd-holder.plist",
  "ai.torad.seatd-web.plist",
  "ai.torad.seatd-workflows.plist",
] as const;

/**
 * What a rehearsal build of seatd is. With no `build`, the program prints "<version> <platform>" and exits, as it
 * always did. A named build is a different program of the same version: the same output, so a version string or a
 * run cannot tell two builds apart, but different bytes. It also answers to its multi-call name, as the real one does:
 * launched as `seatd-daemon` it serves (writes "<pid> <build>" to $SEATD_FIXTURE_READY, then waits for SIGTERM), and
 * `--build` names the build, so a test can compare what the program says of itself with what the kernel shows of it.
 */
function bundleProgram(version: string, platform: string, build: string): string {
  if (build === "") return `#!/bin/sh\nprintf '%s\\n' '${version} ${platform}'\n`;
  return [
    "#!/bin/sh",
    `# rehearsal build: ${build}`,
    'case "${0##*/}" in',
    "  seatd-daemon)",
    "    trap 'exit 0' TERM",
    `    [ -z "\$SEATD_FIXTURE_READY" ] || printf '%s %s\\n' "\$\$" '${build}' >"\$SEATD_FIXTURE_READY"`,
    "    while :; do sleep 1 & wait \$!; done ;;",
    "esac",
    `[ "\$1" != --build ] || { printf '%s\\n' '${build}'; exit 0; }`,
    `printf '%s\\n' '${version} ${platform}'`,
    "",
  ].join("\n");
}

/** The real pin's coordinates, but hashes from locally built stand-ins, never from upstream. */
export function seatdFixture(repoRoot: string, scratch: string, build = "") {
  const original = readSeatdPin(repoRoot);
  const payloadRoot = join(scratch, "payload");
  const upstream = join(scratch, "upstream");
  mkdirSync(payloadRoot);
  mkdirSync(upstream);
  const platforms = { ...original.platforms };
  const urls = new Map<string, string>();
  for (const platform of Object.keys(platforms) as (keyof typeof platforms)[]) {
    const { asset } = platforms[platform];
    const dirName = `seatd-${original.version}-${platform}`;
    const bundleDir = join(payloadRoot, dirName);
    mkdirSync(bundleDir);
    const program = join(bundleDir, "seatd");
    writeFileSync(program, bundleProgram(original.version, platform, build));
    chmodSync(program, 0o755);
    writeFileSync(join(bundleDir, "LICENSE"), "MIT (rehearsal fixture)\n");
    writeFileSync(join(bundleDir, "THIRD_PARTY_NOTICES.md"), "# Fixture notices\n");
    const extras = platform.startsWith("linux-") ? LINUX_FILES : DARWIN_FILES;
    for (const file of extras) {
      writeFileSync(join(bundleDir, file), `fixture ${file}\n`);
      chmodSync(join(bundleDir, file), 0o644);
    }
    for (const link of SYMLINKS) {
      symlinkSync("seatd", join(bundleDir, link));
    }
    const archive = join(upstream, asset);
    const result = Bun.spawnSync(
      ["tar", "--format=ustar", "-czf", archive, "-C", payloadRoot, dirName],
      { stderr: "pipe" },
    );
    if (result.exitCode !== 0) throw new Error(`could not build ${asset}: ${result.stderr.toString()}`);
    const sha256 = createHash("sha256").update(readFileSync(archive)).digest("hex");
    platforms[platform] = { asset, sha256 };
    urls.set(`${original.repository}/releases/download/v${original.version}/${asset}`, archive);
  }

  const pin: SeatdPin = { ...original, platforms };
  const fetcher = async (input: URL | Request | string): Promise<Response> => {
    const path = urls.get(String(input));
    return path === undefined ? new Response("not a pinned seatd release asset", { status: 404 }) : new Response(Bun.file(path));
  };
  return { pin, fetcher, upstream, payloadRoot };
}
