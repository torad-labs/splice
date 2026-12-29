// Where the repository is, and where its Gradle build root is — both discovered, never hardcoded.
//
// checks/gradle-slot.sh:24-25 resolves both by position: ROOT is the script's parent and the build
// root is spelled out there. That spelling stopped being true when the build root moved to the
// repository root (restructure PR 2), and a lock file that silently changes path is two gradles in
// one project dir — the incident the slot exists to prevent. So the build root is the directory that
// OWNS settings.gradle.kts, found by looking.
import { existsSync, lstatSync, readdirSync, statSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { isErrno, recordHandledError } from "./handled-error.ts";

export interface Layout {
  /** the repository working tree root (the directory holding `.git`, or a gitless snapshot root) */
  readonly repoRoot: string;
  /** the directory holding the outermost `settings.gradle.kts` — since PR 2, `repoRoot` itself */
  readonly buildRoot: string;
}

/** Whether [root] is a git checkout or worktree (holding a `.git` directory or worktree pointer file). */
export function isGitCheckout(root: string): boolean {
  return existsSync(join(root, ".git"));
}

/** Whether [root] is a gitless Splice source snapshot (such as a remote runner streams without `.git`). */
export function isSnapshotRoot(root: string): boolean {
  return existsSync(join(root, "settings.gradle.kts")) && existsSync(join(root, "tools", "gate", "index.ts"));
}

/** Walk up from `from` until a `.git` entry appears. In a worktree `.git` is a FILE, not a dir.
 *  When no `.git` exists (a gitless remote snapshot a remote runner makes), fall back to the nearest
 *  ancestor holding both `settings.gradle.kts` and `tools/gate/index.ts`. */
export function findRepoRoot(from: string): string {
  const start = resolve(from);
  for (let dir = start; ; ) {
    if (isGitCheckout(dir)) return dir;
    const up = dirname(dir);
    if (up === dir) break;
    dir = up;
  }
  for (let dir = start; ; ) {
    if (isSnapshotRoot(dir)) return dir;
    const up = dirname(dir);
    if (up === dir) break;
    dir = up;
  }
  throw new Error(`gate: no .git found above ${from} — cannot locate the repository root`);
}

const SKIP = new Set(["node_modules", ".git", "build", ".gradle", ".kotlin", "dist", ".cache", ".idea"]);

/** Repo-relative file list for a gitless Splice snapshot (where the remote runner already excluded ignored paths
 *  except any worker-installed dependencies or build outputs). An entry removed while the walk runs is left out; a folder
 *  that cannot be read throws, because the walls would pass over the files it holds. */
export function snapshotTreeFiles(repoRoot: string): string[] {
  const out: string[] = [];
  const visit = (dir: string): void => {
    let entries: string[];
    try {
      entries = readdirSync(dir);
    } catch (err) {
      if (isErrno(err, "ENOENT")) return;
      throw err;
    }
    for (const name of entries) {
      if (SKIP.has(name) || name === ".DS_Store" || name.startsWith(".gradle-slot.lock")) continue;
      const full = join(dir, name);
      let st;
      try {
        st = lstatSync(full);
      } catch (err) {
        if (isErrno(err, "ENOENT")) continue;
        throw err;
      }
      if (st.isDirectory()) visit(full);
      else if (st.isFile() || st.isSymbolicLink()) {
        if (name.endsWith(".tsbuildinfo")) continue;
        out.push(relative(repoRoot, full).split("\\").join("/"));
      }
    }
  };
  visit(repoRoot);
  return out.sort();
}

/**
 * The SHALLOWEST `settings.gradle.kts` at or under `repoRoot` (depth <= 2) is the build root:
 * `build-logic/settings.gradle.kts` is an INCLUDED build and must never win over the root's own
 * `settings.gradle.kts`. Two candidates at the same depth is an ambiguity we refuse to guess at —
 * it names both and stops.
 */
export function findBuildRoot(repoRoot: string, maxDepth = 2): string {
  for (let depth = 0; depth <= maxDepth; depth++) {
    const hits = dirsAtDepth(repoRoot, depth).filter((d) => existsSync(join(d, "settings.gradle.kts")));
    if (hits.length === 1) return hits[0]!;
    if (hits.length > 1) {
      throw new Error(
        `gate: ${hits.length} settings.gradle.kts at the same depth under ${repoRoot} — ` +
          `cannot choose a build root between ${hits.join(" and ")}`,
      );
    }
  }
  throw new Error(`gate: no settings.gradle.kts within ${maxDepth} levels of ${repoRoot}`);
}

function dirsAtDepth(root: string, depth: number): string[] {
  if (depth === 0) return [root];
  return dirsAtDepth(root, depth - 1).flatMap((dir) => {
    let entries: string[];
    try {
      entries = readdirSync(dir);
    } catch (err) {
      if (!isErrno(err, "ENOENT", "EACCES", "ENOTDIR")) recordHandledError("repo.readDir", err);
      return [];
    }
    return entries
      .filter((name) => !SKIP.has(name) && !name.startsWith("."))
      .map((name) => join(dir, name))
      .filter((p) => {
        try {
          return statSync(p).isDirectory();
        } catch (err) {
          if (isErrno(err, "ENOENT", "EACCES", "ENOTDIR", "ELOOP")) return false;
          throw err;
        }
      });
  });
}

/** Resolve both roots. `from` defaults to this file, so the answer does not depend on the cwd. */
export function layout(from: string = import.meta.dir): Layout {
  const repoRoot = findRepoRoot(from);
  return { repoRoot, buildRoot: findBuildRoot(repoRoot) };
}
