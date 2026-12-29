import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { astGrepBin, FEW_FILES_THREADS } from "../../lib/astgrep.ts";
import { type Layout } from "../../lib/repo.ts";
import { type LintVerdict, lintable, type StagedLint, stagedLinters } from "../../lib/lint-staged.ts";
import { commitLegs, type Leg } from "../../lib/prepush-scope.ts";
import { type Finding, parseScan } from "../../lib/scan-verdict.ts";
import { git, gitPaths, gitText } from "./refs.ts";
import { KOTLIN, type GradleModule, gradleModules, checksFor } from "./selection.ts";
import { type HookDeps, keptOffHere } from "./gradle.ts";
import { LADDER } from "../../leg-inputs.ts";
import { seconds, parseLadder, runDirectLegs, errorText } from "./legs.ts";

/** Every path this commit changes, read from the index git is writing (GIT_INDEX_FILE when git sets one): added, copied,
 *  modified, type-changed and deleted. A rename is read as the two paths it moves between, so the module it leaves is
 *  checked too. */
export function changedPaths(root: string): string[] {
  return gitPaths(root, ["diff", "--cached", "--name-only", "--no-renames", "--diff-filter=ACMRTD", "-z"]);
}

/** The worktree's paths that differ from HEAD, tracked or untracked: the uncommitted work of every session. */
export function dirtyPaths(root: string): string[] {
  const tracked = gitPaths(root, ["diff", "--name-only", "-z", "HEAD"]);
  const untracked = gitPaths(root, ["ls-files", "--others", "--exclude-standard", "-z"]);
  return [...new Set([...tracked, ...untracked])].sort();
}

/** A staged blob, exactly as the commit holds it. The walls read the index, never the worktree. */
function indexBlob(root: string, path: string): Buffer {
  const r = git(root, ["show", `:${path}`]);
  if (r.status !== 0) throw new Error(`cannot read ${path} from the index: ${r.stderr.trim()}`);
  return r.stdout;
}

/** The staged blobs written under [dir] at their repo-relative paths, so each rule's files:/ignores: bind. */
function mirror(root: string, dir: string, paths: Iterable<string>): void {
  for (const path of paths) {
    const target = join(dir, path);
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, indexBlob(root, path));
  }
}

/** The staged files that decide how [kotlin] is judged: the settings and mode files that name the gradle modules, and every
 *  .editorconfig in a folder above one of the files, which ktlint reads. */
function judgedWith(indexed: ReadonlySet<string>, kotlin: readonly string[]): string[] {
  return [...indexed].filter(
    (path) =>
      path === "settings.gradle.kts" ||
      /^modes\/[^/]+\/mode\.toml$/.test(path) ||
      (/(?:^|\/)\.editorconfig$/.test(path) && kotlin.some((file) => file.startsWith(path.slice(0, -".editorconfig".length)))),
  );
}

/** Checks the whole index out under [dir], with the node modules [root] resolves: its own, or for a worktree without any, those
 *  of the checkout it lies in. */
function checkoutIndex(root: string, dir: string): void {
  gitText(root, ["checkout-index", "--all", `--prefix=${dir}/`]);
  let holder = root;
  while (!existsSync(join(holder, "node_modules")) && dirname(holder) !== holder) holder = dirname(holder);
  symlinkSync(join(holder, "node_modules"), join(dir, "node_modules"));
}

/** The walls over the mirrored files, with the repository's sgconfig. */
export function scanMirror(root: string, dir: string, targets: readonly string[]): Finding[] {
  const proc = spawnSync(astGrepBin(root), ["scan", ...FEW_FILES_THREADS, "--config", join(root, "sgconfig.yml"), "--json=compact", ...targets], {
    cwd: dir,
    encoding: "utf8",
    maxBuffer: 1 << 28,
  });
  if (proc.error) throw proc.error;
  return parseScan(proc.status ?? -1, proc.stdout ?? "", proc.stderr ?? "");
}

/** The ladder legs a commit can turn red and that need no gradle: every row whose `commit` globs match a path this commit
 *  changes runs here, from a checkout of the index, so a leg reads what the commit holds and never an unstaged edit. An
 *  unreadable ladder fails the commit: no leg could be chosen. */
export async function commitLegsLeg(lay: Layout, deps: HookDeps = {}): Promise<number> {
  const started = performance.now();
  let legs: readonly Leg[];
  try {
    legs = deps.legs ?? parseLadder(lay.repoRoot, indexBlob(lay.repoRoot, LADDER).toString("utf8"));
  } catch (error) {
    console.error(`pre-commit: ✗ cannot choose the ladder legs: ${errorText(error)}`);
    return 1;
  }
  const due = commitLegs(legs, changedPaths(lay.repoRoot));
  if (due.length === 0) return 0;
  console.error(`── ladder legs this commit can turn red: ${due.map((leg) => leg.task).join(", ")} ──`);
  const dir = mkdtempSync(join(tmpdir(), "splice-commit-legs-"));
  let failed: Leg[];
  try {
    checkoutIndex(lay.repoRoot, dir);
    failed = await runDirectLegs(dir, due.map((leg) => ({ ...leg, command: leg.commitCommand ?? leg.command })));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
  if (failed.length > 0) {
    console.error(`pre-commit: ✗ ${failed.map((leg) => leg.task).join(", ")} — ${seconds(started)}`);
    return 1;
  }
  return 0;
}

/** The pre-commit verb: the ladder legs the commit's paths trigger, then the commit's Kotlin judgement. A red
 *  leg ends it there. */
export async function commitGate(lay: Layout, deps: HookDeps = {}): Promise<number> {
  const legs = await commitLegsLeg(lay, deps);
  if (legs !== 0) return legs;
  // Where a runner is named, the push runs both linters over what it changes (lint-leg.ts): a commit starts no JVM.
  return preCommit(lay, deps.lint ?? (keptOffHere(lay.repoRoot) ? undefined : stagedLinters(lay.repoRoot)));
}

/** The pre-commit judgement of this commit. Returns the exit code. */
export async function preCommit(lay: Layout, lint?: StagedLint): Promise<number> {
  const started = performance.now();
  const root = lay.repoRoot;
  const changed = changedPaths(root);
  const touched = changed.filter((p) => KOTLIN.test(p));
  if (touched.length === 0) {
    console.error("pre-commit: no Kotlin in this commit; nothing to judge");
    return 0;
  }
  console.error(`══ pre-commit ══  ${touched.length} Kotlin file(s) in this commit`);
  // The walls scan the bytes a commit holds: a deletion has none to scan. Module selection covers every change.
  const indexed = new Set(gitPaths(root, ["ls-files", "-z"]));
  const kotlin = touched.filter((p) => indexed.has(p));
  let modules: GradleModule[] = [];
  if (kotlin.length > 0) {
    const dir = mkdtempSync(join(tmpdir(), "splice-precommit-"));
    let findings: Finding[];
    let linted: LintVerdict | undefined;
    try {
      mirror(root, dir, new Set([...kotlin, ...judgedWith(indexed, kotlin)]));
      modules = gradleModules(dir);
      findings = scanMirror(root, dir, kotlin);
      const sources = kotlin.filter(lintable);
      if (lint !== undefined && sources.length > 0) linted = await lint(dir, sources);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
    const errors = findings.filter((f) => f.severity === "error");
    for (const f of errors) console.error(`  ✗ ${f.ruleId}  ${f.file}: ${f.message ?? ""}`);
    if (errors.length > 0) {
      console.error(`pre-commit: ✗ walls (${errors.length} error finding(s)) — ${seconds(started)}`);
      return 1;
    }
    console.error("  ✓ walls");
    if (linted !== undefined) {
      if ("error" in linted) {
        console.error(`  ✗ ktlint/detekt could not judge: ${linted.error}`);
        console.error(`pre-commit: ✗ lint — ${seconds(started)}`);
        return 1;
      }
      for (const f of linted.findings) console.error(`  ✗ ${f.tool}  ${f.line}`);
      if (linted.findings.length > 0) {
        console.error(`pre-commit: ✗ ktlint/detekt (${linted.findings.length} finding(s) in the staged files) — ${seconds(started)}`);
        return 1;
      }
      console.error("  ✓ ktlint, detekt");
    } else if (kotlin.some(lintable)) console.error("  ktlint, detekt: they judge the push");
  }

  // A deleted file needs no check, and a deleted module maps none: only a file the commit still holds must be covered.
  const unmapped = kotlin.filter((path) => checksFor(modules, path) === undefined);
  if (unmapped.length > 0) {
    for (const path of unmapped) console.error(`  ✗ ${path}: no gradle check covers this file`);
    console.error(`pre-commit: ✗ ${unmapped.length} Kotlin file(s) with no check — ${seconds(started)}`);
    return 1;
  }

  // No gradle here: the compile, detekt and law legs this hook once ran are pre-push's, which compiles every module, runs `check`
  // for each module the push changes and requests lawSuites. This hook is the fast tier and finishes within a minute.
  console.error(`pre-commit: PASS — ${seconds(started)}`);
  return 0;
}
