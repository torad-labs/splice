// The scratch git repositories git-hooks.test.ts and gradle-inputs.test.ts judge: the walls, one gradle module and a base commit.
// Each suite calls scratchRepos once and gets its own folders and teardown. Nothing here starts gradle.
import { afterAll } from "bun:test";
import { cpSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();

/** The settings of a scratch repository: one module, `:core`. */
export const MODULE_SETTINGS = 'rootProject.name = "scratch"\ninclude(":core")\nproject(":core").projectDir = file("core")\n';

/** The fixture's own identity and no signing, for every git command that writes a commit: the fixtures read no ambient git
 *  config, and a runner with no identity of its own (CI) cannot auto-detect one. */
export const IDENTITY = ["-c", "user.name=test", "-c", "user.email=test@test", "-c", "commit.gpgsign=false"] as const;

export function git(cwd: string, args: readonly string[]): void {
  const proc = Bun.spawnSync(["git", ...args], { cwd, stdout: "pipe", stderr: "pipe" });
  if (proc.exitCode !== 0) throw new Error(`git ${args.join(" ")}: ${proc.stderr.toString()}`);
}

/** A commit with the fixture's own identity and no signing. It runs the hooks the fixture has, and no others. */
export function commit(root: string, subject: string): void {
  git(root, [...IDENTITY, "commit", "-q", "-m", subject]);
}

export function writeFile(root: string, path: string, content: string): void {
  mkdirSync(dirname(join(root, path)), { recursive: true });
  writeFileSync(join(root, path), content);
}

export interface ScratchRepos {
  /** A new folder under the system's temporary one, removed after the suite. */
  readonly dir: (prefix: string) => string;
  /** A scratch repository with the walls, one gradle module (`:core`), and the real ast-grep. Its scaffold is one base
   *  commit, and the symlinks and gradle's output are excluded, so every dirty path a test sees is one the test wrote. */
  readonly wallsRepo: () => string;
}

/** The scratch folders of one suite, their names starting with [prefix]. Until the suite ends, git reads no ambient config:
 *  not the operator's global hooks, filters or identity, and not the system's. */
export function scratchRepos(prefix: string): ScratchRepos {
  const scratch: string[] = [];
  const dir = (name: string): string => {
    const path = mkdtempSync(join(tmpdir(), name));
    scratch.push(path);
    return path;
  };
  const ambientGit = { GIT_CONFIG_GLOBAL: Bun.env.GIT_CONFIG_GLOBAL, GIT_CONFIG_NOSYSTEM: Bun.env.GIT_CONFIG_NOSYSTEM };
  const emptyConfig = join(dir(`${prefix}-config-`), "gitconfig");
  writeFileSync(emptyConfig, "");
  Bun.env.GIT_CONFIG_GLOBAL = emptyConfig;
  Bun.env.GIT_CONFIG_NOSYSTEM = "1";

  afterAll(() => {
    for (const path of scratch) rmSync(path, { recursive: true, force: true });
    for (const [key, value] of Object.entries(ambientGit)) {
      if (value === undefined) delete Bun.env[key];
      else Bun.env[key] = value;
    }
  });

  const wallsRepo = (): string => {
    const root = dir(`${prefix}-git-`);
    git(root, ["init", "-q"]);
    writeFileSync(join(root, ".git", "info", "exclude"), "node_modules\ngradlew\ngradle\n.gradle\nbuild\n");
    cpSync(join(repoRoot, "sgconfig.yml"), join(root, "sgconfig.yml"));
    cpSync(join(repoRoot, "quality", "rules"), join(root, "quality", "rules"), { recursive: true });
    symlinkSync(join(repoRoot, "node_modules"), join(root, "node_modules"));
    writeFileSync(join(root, "settings.gradle.kts"), MODULE_SETTINGS);
    writeFile(root, "gradle/module-law.txt", ":core ->\n");
    git(root, ["add", "--", "sgconfig.yml", "quality", "settings.gradle.kts"]);
    git(root, ["add", "-f", "--", "gradle/module-law.txt"]);
    commit(root, "chore(test): scratch scaffold");
    // The scaffold is what origin/main is in this repository, so a new branch's base is the scaffold.
    git(root, ["update-ref", "refs/remotes/origin/main", "HEAD"]);
    return root;
  };
  return { dir, wallsRepo };
}
