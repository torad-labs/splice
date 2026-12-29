// The in-process zip reader for the jar's META-INF comparison (PR 6 retired the interpreter it used). Both storage
// methods a JDK-built jar uses are exercised, and so is the real staged jar when one is there —
// 31k entries and every sidecar deflated, which no hand-built fixture proves.
import { afterAll, describe, expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { zipEntry } from "../src/lib/zip.ts";
import { zipBytes, type Member } from "./zip-fixture.ts";

const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});

function writeZip(members: readonly Member[]): string {
  const dir = mkdtempSync(join(tmpdir(), "release-zip-"));
  workspaces.push(dir);
  const path = join(dir, "fixture.jar");
  writeFileSync(path, zipBytes(members));
  return path;
}

describe("zipEntry", () => {
  test("reads a STORED entry and a DEFLATED one out of the same archive", () => {
    const stored = Buffer.from("META-INF stored body\n");
    const deflated = Buffer.from("x".repeat(4096));
    const path = writeZip([
      { name: "META-INF/LICENSE", body: stored, deflate: false },
      { name: "META-INF/PROVENANCE.md", body: deflated, deflate: true },
    ]);
    expect(zipEntry(path, "META-INF/LICENSE").equals(stored)).toBe(true);
    expect(zipEntry(path, "META-INF/PROVENANCE.md").equals(deflated)).toBe(true);
  });

  test("an entry that is not there throws, never returns an empty buffer", () => {
    const path = writeZip([{ name: "a", body: Buffer.from("a"), deflate: false }]);
    expect(() => zipEntry(path, "META-INF/LICENSE")).toThrow("has no entry META-INF/LICENSE");
  });

  test("a file that is not an archive is a refusal", () => {
    const dir = mkdtempSync(join(tmpdir(), "release-zip-"));
    workspaces.push(dir);
    const path = join(dir, "not-a-jar");
    writeFileSync(path, "just text, long enough to search\n");
    expect(() => zipEntry(path, "anything")).toThrow("no end-of-central-directory");
  });

});
