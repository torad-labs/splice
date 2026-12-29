// Scratch checkouts holding this repository's own gate CLI, for tests that start it there as a person does.
import { cpSync, mkdirSync, mkdtempSync, realpathSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";
import { git } from "./git.ts";

const { repoRoot } = layout();
const IDENTITY = ["-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "core.hooksPath=/dev/null"];

/** Puts each of [files] into [dir], executable, so a fixture can hold the programs the gate starts. */
export function put(dir: string, files: Readonly<Record<string, string>>): void {
  for (const [path, text] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), text, { mode: 0o755 });
  }
}

/** Commits everything in [dir] and returns the commit. */
export function commit(dir: string): string {
  git(dir, "add", "-A");
  git(dir, ...IDENTITY, "commit", "-q", "-m", "fixture");
  return git(dir, "rev-parse", "HEAD");
}

/** A repository of its own that holds the gate CLI, links to [linked], and [files], which replace what it copied. The caller
 *  removes it. */
export function gateCheckout(files: Readonly<Record<string, string>>, linked: readonly string[] = ["node_modules"]): string {
  const dir = realpathSync(mkdtempSync(join(tmpdir(), "gate-checkout-")));
  git(dir, "init", "-q");
  for (const path of ["tools/gate/index.ts", "tools/gate/src", "tools/gate/config", "settings.gradle.kts"]) cpSync(join(repoRoot, path), join(dir, path), { recursive: true });
  for (const path of [...linked, "tools/e2e", "tools/release"]) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    symlinkSync(join(repoRoot, path), join(dir, path));
  }
  put(dir, files);
  return dir;
}

export interface StandInScanner {
  readonly dir: string;
  readonly gate: (...args: string[]) => { status: number | null; stdout: string; stderr: string };
}

/** A checkout whose pinned ast-grep is a stand-in with the shell body [astGrep]; the ast-grep on PATH only fails. */
export function standInScanner(files: Readonly<Record<string, string>>, astGrep = "echo '[]'"): StandInScanner {
  const dir = gateCheckout({
    "settings.gradle.kts": "",
    "node_modules/.bin/ast-grep": `#!/bin/sh\n${astGrep}\n`,
    "bin/ast-grep": '#!/bin/sh\necho "this is the ast-grep on PATH" >&2\nexit 70\n',
    ...files,
  }, ["node_modules/typescript", "node_modules/web-tree-sitter"]);
  const gate = (...args: string[]) => {
    const ran = Bun.spawnSync([process.execPath, join(dir, "tools/gate/index.ts"), ...args], {
      cwd: dir,
      env: { PATH: `${join(dir, "bin")}:/usr/bin:/bin`, HOME: dir, SPLICE_GRADLE_HERE: "1" },
    });
    return { status: ran.exitCode, stdout: ran.stdout.toString(), stderr: ran.stderr.toString() };
  };
  return { dir, gate };
}
