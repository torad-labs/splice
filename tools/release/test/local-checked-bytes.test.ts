// `release local` installs the jar whose sign-ins were checked: not one a build put in its place meanwhile, not one the
// caller's SPLICE_JAR names, and none on a report that does not say of every provider that it passed.
//
// The installer is the real install.sh in a home of its own. java is a stand-in that writes down the bytes of every jar
// it is given and refuses the boot check, so the installer goes as far as it can without changing anything.
import { afterAll, expect, setDefaultTimeout, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { readRegistryKinds } from "../../e2e/src/lib/signin-registry.ts";
import { shimMarkers } from "../src/lib/shim.ts";

setDefaultTimeout(30_000);

const REPO = join(import.meta.dir, "..", "..", "..");
const LAUNCHER = "app/src/main/dist/bin/splice-launch";
const REGISTRY = "core/src/main/kotlin/splice/core/topology/AuthKind.kt";
const CANDIDATE = "the candidate jar\n";
const REFUSED = "splice: the candidate jar failed its isolated boot check: stand-in java";
const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});
const scratch = (name: string) => {
  const dir = mkdtempSync(join(tmpdir(), `release-local-${name}-`));
  dirs.push(dir);
  return dir;
};

/** `release local` on the candidate jar; [check] is what the sign-in check does, a script that knows CANDIDATE_JAR. */
function install(options: { check?: string; report?: unknown; env?: Record<string, string> }) {
  const repo = scratch("repo");
  for (const path of [LAUNCHER, REGISTRY, "install.sh"]) {
    mkdirSync(dirname(join(repo, path)), { recursive: true });
    copyFileSync(join(REPO, path), join(repo, path));
  }
  mkdirSync(join(repo, "tools/e2e"), { recursive: true });
  writeFileSync(join(repo, "tools/e2e/index.ts"), options.check ?? "process.exit(1);\n");
  const jar = join(repo, "app-all.jar");
  writeFileSync(jar, CANDIDATE);

  const markers = shimMarkers(join(REPO, LAUNCHER));
  if (markers instanceof Error) throw markers;
  const bin = scratch("bin");
  const seen = join(bin, "seen");
  writeFileSync(join(bin, "java"), `#!/bin/sh
last=
for word in "$@"; do [ "$last" != -jar ] || cat "$word" >> "${seen}"; last=$word; done
case "$*" in
  -version) echo 'openjdk version "21.0.4" 2024-07-16' >&2 ;;
  *" version") echo "splice ${markers.gateway}" ;;
  *" shim-version") echo "${markers.shim}" ;;
  *" check-boot") echo "${REFUSED}"; exit 1 ;;
esac
`);
  writeFileSync(join(bin, "claude"), "#!/bin/sh\nexit 0\n");
  for (const tool of ["java", "claude"]) chmodSync(join(bin, tool), 0o755);

  const home = scratch("home");
  const argv = ["--jar", jar];
  if (options.report !== undefined) {
    const file = join(home, "report.json");
    writeFileSync(file, JSON.stringify(options.report));
    argv.push("--signin-report", file);
  }
  const script =
    `import { localInstall } from ${JSON.stringify(join(REPO, "tools/release/src/commands/local.ts"))};\n` +
    `process.exit(await localInstall(${JSON.stringify(argv)}, ${JSON.stringify(repo)}));`;
  const run = spawnSync(process.execPath, ["-e", script], {
    cwd: repo,
    encoding: "utf8",
    env: {
      HOME: home,
      PATH: `${bin}:${dirname(process.execPath)}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin`,
      SPLICE_SHARE_DIR: join(home, "share"),
      SPLICE_BIN_DIR: join(home, "bin"),
      SPLICE_NO_JAVA_DOWNLOAD: "1",
      SPLICE_NONINTERACTIVE: "1",
      CANDIDATE_JAR: jar,
      ...options.env,
    },
  });
  const lines = existsSync(seen) ? readFileSync(seen, "utf8").split("\n").filter(Boolean) : [];
  return { status: run.status, out: `${run.stdout}${run.stderr}`, jars: [...new Set(lines)] };
}

test("a jar rebuilt during the sign-in check is not the one installed", () => {
  const { status, out, jars } = install({
    check: 'import { writeFileSync } from "node:fs";\nwriteFileSync(process.env.CANDIDATE_JAR, "an unchecked jar\\n");\n',
  });
  expect(out).toContain(REFUSED);
  expect(status).toBe(1);
  expect(jars).toEqual([CANDIDATE.trim()]);
});

test("a jar the caller's SPLICE_JAR names is not installed in the checked one's place", () => {
  const other = scratch("other");
  writeFileSync(join(other, "splice.jar"), "the caller's jar\n");
  copyFileSync(join(REPO, LAUNCHER), join(other, "splice-launch"));
  const { out, jars } = install({ check: "process.exit(0);\n", env: { SPLICE_JAR: join(other, "splice.jar") } });
  expect(out).toContain(REFUSED);
  expect(jars).toEqual([CANDIDATE.trim()]);
});

test("a report counts a provider only when it says true, and one without a list of them is refused", () => {
  const kinds = readRegistryKinds(REPO);
  const report = { ok: true, jarSha256: createHash("sha256").update(CANDIDATE).digest("hex"), kinds: kinds.map((kind) => ({ kind, ok: true as unknown })) };
  const [first, ...rest] = report.kinds;
  const cases: [unknown, string][] = [
    [{ ...report, kinds: [{ ...first, ok: "false" }, ...rest] }, `it shows no passing sign-in for ${first!.kind}`],
    [{ ...report, kinds: [null, ...rest] }, `it shows no passing sign-in for ${first!.kind}`],
    [{ ...report, kinds: {} }, "it has no list of sign-ins"],
  ];
  for (const [given, why] of cases) {
    const { status, out, jars } = install({ report: given });
    expect(out).toContain(`release local: the sign-in report does not cover this jar: ${why}; nothing was installed`);
    expect(status).toBe(1);
    expect(jars).toEqual([]);
  }
  expect(install({ report }).jars).toEqual([CANDIDATE.trim()]);
});
