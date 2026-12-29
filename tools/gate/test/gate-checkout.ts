import { cpSync, mkdirSync, mkdtempSync, realpathSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";

const REPO = resolve(import.meta.dir, "../../..");

/** Puts each of [files] into [dir], executable, so a fixture can hold the programs the gate starts. */
export function put(dir: string, files: Readonly<Record<string, string>>): void {
  for (const [path, text] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), text, { mode: 0o755 });
  }
}

/** git in [dir], without the GIT_* variables of a hook that runs the suite: they name the real repository. */
function git(dir: string, ...args: string[]): string {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_")));
  const ran = Bun.spawnSync(["git", "-C", dir, "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", ...args], { env });
  if (ran.exitCode !== 0) throw new Error(`git ${args.join(" ")}: ${ran.stderr.toString()}`);
  return ran.stdout.toString().trim();
}

/** Commits everything in [dir] and returns the commit. */
export function commit(dir: string): string {
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", "fixture");
  return git(dir, "rev-parse", "HEAD");
}

/** A repository of its own that holds the real gate CLI and [files], which replace what it copied. The caller removes it. */
export function gateCheckout(files: Readonly<Record<string, string>>): string {
  const dir = realpathSync(mkdtempSync(join(tmpdir(), "gate-checkout-")));
  git(dir, "init", "-q");
  for (const path of ["tools/gate/index.ts", "tools/gate/src", "tools/gate/config", "settings.gradle.kts"]) cpSync(join(REPO, path), join(dir, path), { recursive: true });
  for (const path of ["node_modules", "tools/e2e", "tools/release"]) symlinkSync(join(REPO, path), join(dir, path));
  put(dir, files);
  return dir;
}
