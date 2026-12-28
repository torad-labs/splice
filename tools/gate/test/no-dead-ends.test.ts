import { describe, expect, test } from "bun:test";
import { cpSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { NO_DEAD_ENDS_RULE, noDeadEndsProblems, scanNoDeadEndsInFile } from "../src/lib/no-dead-ends.ts";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();

describe("no-dead-ends gate check", () => {
  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("whole repository passes with zero dead-end violations", () => {
    expect(noDeadEndsProblems(repoRoot)).toEqual([]);
  });

  test("blocks 'nothing was done, stop your work first' in both production sources and test files", () => {
    const prod = 'class Bad {\n    fun msg() = "nothing was done, stop your work first"\n}\n';
    const testCode = 'class BadTest {\n    fun pin() = assertTrue("nothing was done, stop your work first" in out)\n}\n';

    const prodHits = scanNoDeadEndsInFile("features/setup/src/main/kotlin/splice/setup/Bad.kt", prod);
    expect(prodHits.length).toBe(1);
    expect(prodHits[0]?.ruleId).toBe(NO_DEAD_ENDS_RULE);
    expect(prodHits[0]?.line).toBe(2);

    const testHits = scanNoDeadEndsInFile("features/setup/src/test/kotlin/splice/setup/BadTest.kt", testCode);
    expect(testHits.length).toBe(1);
    expect(testHits[0]?.line).toBe(2);
  });

  test("allows stop-work prompt when it offers an explicit named --flag override inline", () => {
    const withChoice =
      'class Good {\n    fun msg() = "nothing was changed; stop your work first or pass --replace-now to proceed"\n}\n';
    expect(scanNoDeadEndsInFile("features/setup/src/main/kotlin/splice/setup/Good.kt", withChoice)).toEqual([]);
  });

  test("blocks non-blocking busy and concurrent-edit refusals and zero-wait tryLock refusals", () => {
    const poolBusy = 'class Pool {\n    fun fail() = "antigravity door session pool is busy (8 active)"\n}\n';
    expect(scanNoDeadEndsInFile("integrations/providers/antigravity/src/main/kotlin/Pool.kt", poolBusy).length).toBe(1);

    const loginBusy = 'class Login {\n    fun fail() = "this native login is being edited; launch after it finishes"\n}\n';
    expect(scanNoDeadEndsInFile("features/auth/src/main/kotlin/Login.kt", loginBusy).length).toBe(1);

    const tryLockCode = [
      "class Delivery {",
      "    suspend fun send(): SendOutcome {",
      '        if (!lock.tryLock()) return SendOutcome.Failed("cannot send right now")',
      "        return SendOutcome.Delivered",
      "    }",
      "}",
    ].join("\n");
    const tryLockHits = scanNoDeadEndsInFile("features/sessions/src/main/kotlin/Delivery.kt", tryLockCode);
    expect(tryLockHits.length).toBe(1);
    expect(tryLockHits[0]?.line).toBe(3);
  });

  test("blocks unmeasured ACP session/prompt in production TypeScript while allowing test fixtures and comments", () => {
    const tsProd = 'export const send = (rpc: any) => rpc.post("session/prompt", {});\n';
    expect(scanNoDeadEndsInFile("tools/bridge/main.ts", tsProd).length).toBe(1);
    expect(scanNoDeadEndsInFile("tools/bridge/main.test.ts", tsProd)).toEqual([]);

    const commented = '// Do not say "nothing was done, stop your work first"\nclass Clean { fun ok() = "done" }\n';
    expect(scanNoDeadEndsInFile("core/src/main/kotlin/Clean.kt", commented)).toEqual([]);
  });

  test("PreToolUse write-time hook blocks dead-end writes on both Kotlin and TypeScript files", () => {
    const dir = mkdtempSync(join(tmpdir(), "splice-nde-hook-"));
    try {
      cpSync(join(repoRoot, "sgconfig.yml"), join(dir, "sgconfig.yml"));
      cpSync(join(repoRoot, "quality", "rules"), join(dir, "quality", "rules"), { recursive: true });
      const gate = join(repoRoot, "tools", "gate", "index.ts");

      for (const [rel, content] of [
        ["features/setup/src/main/kotlin/Bad.kt", 'class Bad {\n    val x = "stop your work first"\n}\n'],
        ["tools/cowork/bad.ts", 'throw new Error("nothing was sent, stop your work first");\n'],
      ] as const) {
        const proc = Bun.spawnSync([process.execPath, gate, "rules", "--stdin", "pretooluse"], {
          stdin: Buffer.from(
            JSON.stringify({
              tool_name: "Write",
              tool_input: { file_path: join(dir, rel), content },
              cwd: dir,
            }),
          ),
          env: { ...(process.env as Record<string, string>), SPLICE_HOOK_ROOT: dir },
          stdout: "pipe",
          stderr: "pipe",
        });
        expect(proc.exitCode).toBe(0);
        const decision = JSON.parse(proc.stdout.toString()) as { decision: string; reason: string };
        expect(decision.decision).toBe("block");
        expect(decision.reason).toContain(NO_DEAD_ENDS_RULE);
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
