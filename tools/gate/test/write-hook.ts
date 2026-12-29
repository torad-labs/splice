// Runs the write-time wall as .claude/settings.json does, against a repository of the test's own.
import { expect } from "bun:test";
import { cpSync, mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();

export interface HookAnswer {
  readonly decision: Record<string, unknown> | null;
  readonly stderr: string;
}

/** A folder that holds this repository's rules and nothing they judge. */
export function hookRoot(): string {
  const root = mkdtempSync(join(tmpdir(), "splice-hook-test-"));
  cpSync(join(repoRoot, "sgconfig.yml"), join(root, "sgconfig.yml"));
  cpSync(join(repoRoot, "quality", "rules"), join(root, "quality", "rules"), { recursive: true });
  return root;
}

export function runHookAt(root: string, lifecycle: string, event: Record<string, unknown>, envExtra: Record<string, string> = {}): HookAnswer {
  const proc = Bun.spawnSync([process.execPath, join(repoRoot, "tools", "gate", "index.ts"), "rules", "--stdin", lifecycle], {
    stdin: Buffer.from(JSON.stringify(event)),
    env: { ...(process.env as Record<string, string>), SPLICE_HOOK_ROOT: root, ...envExtra },
    stdout: "pipe",
    stderr: "pipe",
    timeout: 60000,
  });
  const stdout = proc.stdout.toString();
  const stderr = proc.stderr.toString();
  expect(proc.exitCode, `hook ${lifecycle} must exit 0 (stderr: ${stderr})`).toBe(0);
  return { decision: stdout.trim() ? (JSON.parse(stdout) as Record<string, unknown>) : null, stderr };
}

export const writeEventAt = (root: string, rel: string, content: string): Record<string, unknown> => ({
  tool_name: "Write",
  tool_input: { file_path: join(root, rel), content },
  cwd: root,
});

/** The reason the hook gave for the block it must have answered with. */
export function expectBlock(answer: HookAnswer, msg?: string): string {
  expect(answer.decision, msg ?? "expected a block decision").not.toBeNull();
  expect(answer.decision?.decision, msg ?? "expected a block").toBe("block");
  return String(answer.decision?.reason ?? "");
}
