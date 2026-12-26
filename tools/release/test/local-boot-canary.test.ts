// `release local` installs through install.sh, so its isolated boot canary runs on the local build path too: a
// candidate whose check-boot fails is refused with the jar's reason and leaves share/bin untouched.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { shimMarkers } from "../src/lib/shim.ts";

const { repoRoot } = layout();
const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});
const scratch = (prefix: string) => {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  dirs.push(dir);
  return dir;
};

test("release local refuses a candidate whose check-boot fails and installs nothing", () => {
  const tempRepo = scratch("release-local-repo-");
  mkdirSync(join(tempRepo, "tools/e2e"), { recursive: true });
  writeFileSync(join(tempRepo, "tools/e2e/index.ts"), "process.exit(0);\n");
  const shimDir = join(tempRepo, "app/src/main/dist/bin");
  mkdirSync(shimDir, { recursive: true });
  copyFileSync(join(repoRoot, "app/src/main/dist/bin/splice-launch"), join(shimDir, "splice-launch"));
  copyFileSync(join(repoRoot, "install.sh"), join(tempRepo, "install.sh"));
  const markers = shimMarkers(join(repoRoot, "app/src/main/dist/bin/splice-launch"));
  if (markers instanceof Error) throw markers;
  const jar = join(tempRepo, "candidate.jar");
  writeFileSync(jar, "synthetic local jar\n");

  const fakeBin = scratch("release-local-bin-");
  writeFileSync(
    join(fakeBin, "java"),
    `#!/bin/sh
case "$*" in
  -version) echo 'openjdk version "21.0.4" 2024-07-16' >&2 ;;
  *" version") echo "splice ${markers.gateway}" ;;
  *" shim-version") echo "${markers.shim}" ;;
  *" check-code-mode") exit 0 ;;
  *" check-boot") echo "splice: the candidate jar failed its isolated boot check: test refusal"; exit 1 ;;
  *) : ;;
esac
`,
  );
  chmodSync(join(fakeBin, "java"), 0o755);
  writeFileSync(join(fakeBin, "claude"), "#!/bin/sh\nexit 0\n");
  chmodSync(join(fakeBin, "claude"), 0o755);

  const home = scratch("release-local-home-");
  const share = join(home, "share");
  const bin = join(home, "bin");
  const script = `
    import { localInstall } from ${JSON.stringify(join(repoRoot, "tools/release/src/commands/local.ts"))};
    process.exit(await localInstall(["--jar", process.env.LOCAL_JAR], process.env.LOCAL_TEMP_REPO));
  `;
  const r = spawnSync("bun", ["-e", script], {
    cwd: tempRepo,
    encoding: "utf8",
    env: {
      HOME: home,
      PATH: `${fakeBin}:${dirname(process.execPath)}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin`,
      SPLICE_SHARE_DIR: share,
      SPLICE_BIN_DIR: bin,
      SPLICE_NO_JAVA_DOWNLOAD: "1",
      SPLICE_NONINTERACTIVE: "1",
      LOCAL_JAR: jar,
      LOCAL_TEMP_REPO: tempRepo,
    },
  });
  const out = `${r.stdout ?? ""}${r.stderr ?? ""}`;
  expect(r.status, out).toBe(1);
  expect(out).toContain("splice: the candidate jar failed its isolated boot check: test refusal");
  expect(out).toContain("splice: nothing was installed");
  expect(existsSync(share) ? readdirSync(share) : []).toEqual([]);
  expect(existsSync(bin) ? readdirSync(bin) : []).toEqual([]);
});
