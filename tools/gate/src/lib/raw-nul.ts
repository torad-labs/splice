// Raw NUL-byte wall for tracked TypeScript sources (*.ts, *.mts, *.cts).
//
// A literal 0x00 byte inside a .ts file makes git diff, grep, and file readers treat the source as
// binary; escape NUL characters as \u0000 instead. Every occurrence in a file is reported so a single
// run lists every byte to fix rather than stopping at the first hit.
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { isErrno, recordHandledError } from "./handled-error.ts";
import { isGitCheckout, isSnapshotRoot, snapshotTreeFiles } from "./repo.ts";

export interface RawNulHit {
  readonly line: number;
  readonly byteOffset: number;
}

/** Return every raw 0x00 byte occurrence in [bytes] with 1-based line number and 0-based byte offset. */
export function findRawNulBytes(bytes: Uint8Array): RawNulHit[] {
  const hits: RawNulHit[] = [];
  let line = 1;
  for (let i = 0; i < bytes.length; i += 1) {
    const byte = bytes[i];
    if (byte === 0x0a) line += 1;
    else if (byte === 0x00) hits.push({ line, byteOffset: i });
  }
  return hits;
}

export function formatRawNulHit(relPath: string, hit: RawNulHit): string {
  return `${relPath}:${hit.line} (byte ${hit.byteOffset})`;
}

/** Every tracked *.ts, *.mts, *.cts file under [repoRoot], repo-relative and sorted. */
export function trackedTypeScriptSources(repoRoot: string): string[] {
  if (!isGitCheckout(repoRoot) && isSnapshotRoot(repoRoot)) {
    return snapshotTreeFiles(repoRoot).filter((f) => /\.(?:ts|mts|cts)$/.test(f));
  }
  const result = spawnSync("git", ["-C", repoRoot, "ls-files", "-z", "--", "*.ts", "*.mts", "*.cts"], {
    encoding: "utf8",
  });
  if (result.status !== 0) {
    throw new Error(
      `raw-nul: git ls-files failed (${(result.stderr || "").trim()}) — refusing to report a pass without a file list`,
    );
  }
  return result.stdout
    .split("\0")
    .filter((entry) => entry !== "")
    .sort();
}

/** Scan every tracked *.ts, *.mts, *.cts file for literal 0x00 bytes, reporting every hit. */
export function rawNulProblems(repoRoot: string): string[] {
  const files = trackedTypeScriptSources(repoRoot);
  if (files.length === 0) {
    throw new Error("raw-nul: enumerated zero tracked TypeScript files — refusing to pass vacuously");
  }
  const problems: string[] = [];
  for (const rel of files) {
    let bytes: Buffer;
    try {
      bytes = readFileSync(join(repoRoot, rel));
    } catch (err) {
      if (isErrno(err, "ENOENT")) {
        recordHandledError("rawNul.read", err);
        continue;
      }
      throw err;
    }
    for (const hit of findRawNulBytes(bytes)) {
      problems.push(formatRawNulHit(rel, hit));
    }
  }
  return problems;
}
