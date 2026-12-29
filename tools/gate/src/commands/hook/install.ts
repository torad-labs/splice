import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { gitText, shellQuote } from "./refs.ts";

export const SHIM_BEGIN = "# >>> splice gate hook >>> written by `bun tools/gate hook install`; reinstall replaces it";
export const SHIM_END = "# <<< splice gate hook <<<";
export const HOOK_VERBS = ["pre-commit", "pre-push"] as const;

/** A gate that has this file lints a push once and starts no JVM for a commit. One without it is older than that. */
export const LINTS_AT_PUSH = "tools/gate/src/commands/hook/lint-leg.ts";

/** One hook shim: an exec of this CLI, so the verdict and the exit code are the CLI's own. A tree is judged by the gate it
 *  carries, as CI judges a PR head with that head's gate. [shared] judges a tree that carries none (one older than tools/gate,
 *  or a `rev-parse` that fails) and, in a checkout that names a runner (elsewhere.ts), a tree whose gate is older than
 *  [LINTS_AT_PUSH]: that one would start two JVMs for each commit on a machine many sessions share. */
export function shimText(bun: string, shared: string, verb: string): string {
  return [
    "#!/bin/sh",
    SHIM_BEGIN,
    `root="$(git rev-parse --show-toplevel 2>/dev/null)"`,
    `gate="$root/tools/gate/index.ts"`,
    `if [ ! -f "$gate" ] || { [ ! -f "$root/${LINTS_AT_PUSH}" ] && git config --local --get-regexp '^splice\\.gradlerunner' >/dev/null 2>&1; }; then gate=${shellQuote(shared)}; fi`,
    `exec ${shellQuote(bun)} "$gate" hook ${verb} "$@"`,
    SHIM_END,
    "",
  ].join("\n");
}

/** The shared gate: the commit [root] stands on, checked out in a tree of its own under git's common directory. No session works
 *  there, so the hooks never run a gate some session's branch switch brought, and removing the worktree install ran from
 *  leaves it whole. Install again moves it to the commit install runs from. */
export function sharedGate(root: string): string {
  const tree = join(gitText(root, ["rev-parse", "--path-format=absolute", "--git-common-dir"]), "splice-gate");
  const commit = gitText(root, ["rev-parse", "HEAD"]);
  if (existsSync(tree)) gitText(tree, ["checkout", "--quiet", "--force", "--detach", commit]);
  else gitText(root, ["worktree", "add", "--quiet", "--lock", "--detach", tree, commit]);
  return join(tree, "tools", "gate", "index.ts");
}

/** Whether [text] is a shim install wrote and nothing else: one fence with only the interpreter line outside it. Any version's
 *  shim passes, since what is inside the fence is install's own. */
function isShim(text: string): boolean {
  const close = `\n${SHIM_END}\n`;
  return text.startsWith(`#!/bin/sh\n${SHIM_BEGIN}\n`) && text.endsWith(close) && text.split(close).length === 2;
}

/** Writes both shims into [hooksDir]. Idempotent. Refuses to replace a hook that holds anything but a splice shim, and leaves every
 *  other hook in the directory (fence's post-commit) untouched. */
export function installShims(hooksDir: string, bun: string, gate: string): string[] {
  for (const verb of HOOK_VERBS) {
    const path = join(hooksDir, verb);
    if (existsSync(path) && !isShim(readFileSync(path, "utf8"))) {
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
