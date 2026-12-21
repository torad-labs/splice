import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { gitText } from "./refs.ts";

export const SHIM_BEGIN = "# >>> splice gate hook >>> written by `bun tools/gate hook install`; reinstall replaces it";
export const SHIM_END = "# <<< splice gate hook <<<";
export const HOOK_VERBS = ["pre-commit", "pre-push"] as const;

function shellQuote(text: string): string {
  return `'${text.replace(/'/g, `'\\''`)}'`;
}

/** One hook shim: an exec of this CLI, so the verdict and the exit code are the CLI's own. A tree is judged by the gate it
 *  carries: the shim runs the tools/gate of the tree git started it in, so a module that tree adds (a mode found by its
 *  folder listing) is known to the hook that judges it, as CI judges a PR head with that head's gate. [fallback], the
 *  main checkout's gate, judges a tree that carries none (one older than tools/gate, or a `rev-parse` that fails). */
export function shimText(bun: string, fallback: string, verb: string): string {
  return [
    "#!/bin/sh",
    SHIM_BEGIN,
    `gate="$(git rev-parse --show-toplevel 2>/dev/null)/tools/gate/index.ts"`,
    `[ -f "$gate" ] || gate=${shellQuote(fallback)}`,
    `exec ${shellQuote(bun)} "$gate" hook ${verb} "$@"`,
    SHIM_END,
    "",
  ].join("\n");
}

/** The gate a shim falls back to: the main checkout's, the folder above git's common directory, wherever install runs, so
 *  removing the worktree it ran from never leaves the shim pointing at nothing. */
export function fallbackGate(root: string): string {
  const common = gitText(root, ["rev-parse", "--path-format=absolute", "--git-common-dir"]);
  return join(dirname(common), "tools", "gate", "index.ts");
}

/** Writes both shims into [hooksDir]. Idempotent. Refuses to replace a hook that is not a splice shim, and leaves every
 *  other hook in the directory (fence's post-commit) untouched. */
export function installShims(hooksDir: string, bun: string, gate: string): string[] {
  for (const verb of HOOK_VERBS) {
    const path = join(hooksDir, verb);
    if (existsSync(path) && !readFileSync(path, "utf8").includes(SHIM_BEGIN)) {
      throw new Error(`${path} exists and is not a splice gate shim; refusing to replace it`);
    }
  }
  mkdirSync(hooksDir, { recursive: true });
  const written: string[] = [];
  for (const verb of HOOK_VERBS) {
    const path = join(hooksDir, verb);
    writeFileSync(path, shimText(bun, gate, verb));
    chmodSync(path, 0o755);
    written.push(path);
  }
  return written;
}
