// Rust sources as the resolver sees them: staged in a directory, scanned by the real ast-grep with the inventory's own rules.
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, resolve } from "node:path";
import { foreignMemberScope, type AstMatch, type ScopeFile } from "./current-foreign-scope";
import { astRules } from "./current-inventory";

/** The CodeMode crate is the root; [functions] gives the state of each function of a file whose node [matches]. */
export async function auditScope(sources: Record<string, string>, manifests: ScopeFile[], reverse = false) {
  const root = await mkdtemp(resolve(tmpdir(), "splice-scope-fixture-"));
  try {
    const files: ScopeFile[] = Object.entries(sources).map(([path, source]) => ({ path, source }));
    for (const file of files) { const path = resolve(root, file.path); await mkdir(dirname(path), { recursive: true }); await writeFile(path, file.source); }
    const child = Bun.spawn([resolve(import.meta.dir, "../../node_modules/.bin/ast-grep"), "scan", "--inline-rules", astRules(), "--json=compact", "--no-ignore", "hidden", root], { stdout: "pipe", stderr: "pipe" });
    const [stdout, stderr, exit] = await Promise.all([new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited]);
    if (exit !== 0) throw new Error(stderr);
    const raw: AstMatch[] = JSON.parse(stdout); if (reverse) raw.reverse();
    const result = foreignMemberScope(files, raw, root, ["codex-rs/code-mode"], manifests);
    const functions = (file: string, matches: (text: string) => boolean) => raw.filter(node => node.file === resolve(root, file) && node.ruleId === "function_item" && matches(node.text))
      .map(node => result.selections.get(`${file}#function_item@${node.range.byteOffset.start}`)?.state);
    return { ...result, functions };
  } finally { await rm(root, { recursive: true, force: true }); }
}
