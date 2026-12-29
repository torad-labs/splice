// Running ast-grep: which binary, on how many threads, and the status it ends with.
import { existsSync } from "node:fs";
import { join } from "node:path";
import { exitStatusOf } from "./status.ts";

/** ast-grep takes one thread per core unless told otherwise, so a few scans at once took every core
 *  of a machine others were using. A scan reads a few thousand files; four threads keep it to seconds.
 *  Every `scan` of the tree passes this; `ast-grep test` has no such flag. */
export const SCAN_THREADS: readonly string[] = ["--threads", "4"];

/** A scan of the few files a commit stages or an edit proposes: one thread reads them as fast. */
export const FEW_FILES_THREADS: readonly string[] = ["--threads", "1"];

/** npm puts node_modules/.bin first on PATH; `npm run gate:rules` therefore prefers the pinned CLI. */
export function astGrepBin(repoRoot: string): string {
  const local = join(repoRoot, "node_modules", ".bin", "ast-grep");
  if (existsSync(local)) return local;
  const onPath = Bun.which("ast-grep");
  if (onPath) return onPath;
  throw new Error("gate: ast-grep is not installed (no node_modules/.bin/ast-grep and none on PATH)");
}

export function runAstGrep(repoRoot: string, args: readonly string[]): number {
  const proc = Bun.spawnSync([astGrepBin(repoRoot), ...args], {
    cwd: repoRoot,
    stdio: ["inherit", "inherit", "inherit"],
  });
  // Through `exitStatusOf`, never `proc.exitCode ?? 1`: a scan the operator ^C'd or the OOM killer
  // took is 130/137 under the npm chain this leg replaces, and reporting it as 1 says "rules failed"
  // about a run that never finished.
  return exitStatusOf(proc);
}
