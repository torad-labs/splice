import { describe, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { rawNulProblems } from "../src/lib/raw-nul.ts";
import { layout } from "../src/lib/repo.ts";

function writeBytes(root: string, rel: string, content: Uint8Array | string): void {
  const full = join(root, rel);
  mkdirSync(dirname(full), { recursive: true });
  writeFileSync(full, content);
}

describe("raw NUL byte wall for tracked TypeScript sources", () => {
  test("scans tracked .ts, .mts, and .cts files, reports all hits per file, and ignores untracked files", () => {
    const root = mkdtempSync(join(tmpdir(), "splice-raw-nul-"));
    try {
      const init = spawnSync("git", ["-C", root, "init", "-q"]);
      expect(init.status).toBe(0);
      writeBytes(root, "src/clean.ts", 'export const ok = "\\u0000";\n');
      writeBytes(root, "src/bad.ts", Buffer.from("a\0b\nc\0d\0e\n", "latin1"));
      writeBytes(root, "src/bad.mts", Buffer.from("\0", "latin1"));
      writeBytes(root, "src/bad.cts", Buffer.from("ok\n\0x\n", "latin1"));
      const add = spawnSync("git", ["-C", root, "add", "src/clean.ts", "src/bad.ts", "src/bad.mts", "src/bad.cts"]);
      expect(add.status).toBe(0);
      writeBytes(root, "src/untracked.ts", Buffer.from("\0\0", "latin1"));

      expect(rawNulProblems(root)).toEqual([
        "src/bad.cts:2 (byte 3)",
        "src/bad.mts:1 (byte 0)",
        "src/bad.ts:1 (byte 1)",
        "src/bad.ts:2 (byte 5)",
        "src/bad.ts:2 (byte 7)",
      ]);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  test("this repository has zero raw 0x00 bytes in tracked .ts, .mts, and .cts files", () => {
    expect(rawNulProblems(layout().repoRoot)).toEqual([]);
  });
});
