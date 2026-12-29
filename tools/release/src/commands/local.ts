// `release local [--jar PATH] [--signin-report FILE]` — local install for a build on one machine without a
// version bump (signin-e2e). The candidate jar passes the sign-in check FIRST; if it fails, nothing is installed
// and the refusal names the check. The check drives a browser and starts a daemon per provider, minutes of load, so
// it can run on another machine: its `--json` report stands in for it here, for that very jar and every provider.
// Then stages a flat local bundle and runs install.sh against it.
import { createHash } from "node:crypto";
import { chmodSync, copyFileSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { readRegistryKinds, type KindReport, type Report } from "../../../e2e/src/lib/signin-registry.ts";

export const usage =
  "local [--jar PATH] [--signin-report FILE]   check every provider's sign-in on a local jar, or take the report of a " +
  "check that ran elsewhere, then install it with install.sh";

function sha256(path: string): string {
  return createHash("sha256").update(readFileSync(path)).digest("hex");
}

/** Why [file] does not show that this very jar passed the whole sign-in check; null when it does. */
function reportGap(file: string, jar: string, repoRoot: string): string | null {
  let report: Partial<Report>;
  try {
    report = (JSON.parse(readFileSync(file, "utf8")) ?? {}) as Partial<Report>;
  } catch (error) {
    return `it cannot be read: ${error instanceof Error ? error.message : String(error)}`;
  }
  if (report.jarSha256 !== sha256(jar)) return "it is about another jar";
  const kinds: unknown = report.kinds;
  if (!Array.isArray(kinds)) return "it has no list of sign-ins";
  const passed = new Set((kinds as (Partial<KindReport> | null)[]).filter((kind) => kind?.ok === true).map((kind) => kind?.kind));
  const open = readRegistryKinds(repoRoot).filter((kind) => !passed.has(kind));
  if (open.length > 0) return `it shows no passing sign-in for ${open.join(", ")}`;
  return report.ok === true ? null : "the check it reports did not pass";
}

function signinPasses(jar: string, repoRoot: string): boolean {
  const e2eCli = join(repoRoot, "tools/e2e/index.ts");
  const check = Bun.spawnSync(["bun", e2eCli, "signin", "--jar", jar], {
    cwd: repoRoot,
    env: Bun.env,
    stdout: "inherit",
    stderr: "inherit",
  });
  return check.exitCode === 0;
}

export async function localInstall(argv: readonly string[], repoRoot: string): Promise<number> {
  let jarArg: string | undefined;
  let reportArg: string | undefined;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (arg === "--jar") {
      const value = argv[++i];
      if (!value) {
        console.error("release local: --jar requires a path");
        return 2;
      }
      jarArg = value;
    } else if (arg === "--signin-report") {
      reportArg = argv[++i];
      if (!reportArg) {
        console.error("release local: --signin-report requires a path");
        return 2;
      }
    } else {
      console.error(`release local: unknown argument ${arg}`);
      return 2;
    }
  }
  const jar = resolve(jarArg ?? join(repoRoot, "app/build/libs/app-all.jar"));
  if (!existsSync(jar)) {
    console.error(`release local: jar not found at ${jar}`);
    return 1;
  }

  // Staged before the check, so that the bytes checked are the bytes installed: a build can replace the jar meanwhile.
  const stage = mkdtempSync(join(tmpdir(), "splice-release-local-"));
  try {
    const staged = join(stage, "splice.jar");
    copyFileSync(jar, staged);
    if (reportArg) {
      const gap = reportGap(resolve(reportArg), staged, repoRoot);
      if (gap) {
        console.error(`release local: the sign-in report does not cover this jar: ${gap}; nothing was installed`);
        return 1;
      }
      console.log("release local: this jar already passed the sign-in check, so it is not run again");
    } else if (!signinPasses(staged, repoRoot)) {
      console.error("release local: the sign-in check failed; nothing was installed");
      return 1;
    }

    const shim = join(repoRoot, "app/src/main/dist/bin/splice-launch");
    const installer = join(repoRoot, "install.sh");
    if (!existsSync(shim) || !existsSync(installer)) {
      console.error("release local: missing splice-launch or install.sh in repository");
      return 1;
    }
    copyFileSync(shim, join(stage, "splice-launch"));
    chmodSync(join(stage, "splice-launch"), 0o755);
    copyFileSync(installer, join(stage, "install.sh"));
    chmodSync(join(stage, "install.sh"), 0o755);
    const sums = ["splice.jar", "splice-launch", "install.sh"]
      .map((name) => `${sha256(join(stage, name))}  ${name}\n`)
      .join("");
    writeFileSync(join(stage, "sha256sums.txt"), sums);

    const run = Bun.spawnSync(["bash", join(stage, "install.sh")], {
      cwd: repoRoot,
      env: {
        ...Bun.env,
        SPLICE_RELEASE_BASE_URL: `file://${stage}`,
        SPLICE_JAR: undefined, // install.sh takes a prebuilt jar named here ahead of the release address
      },
      stdout: "inherit",
      stderr: "inherit",
    });
    return run.exitCode ?? 1;
  } finally {
    rmSync(stage, { recursive: true, force: true });
  }
}
