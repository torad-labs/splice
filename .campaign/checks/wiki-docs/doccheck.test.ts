// doccheck links: a link that is only a query and a fragment names a heading of the page it stands on.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const root = mkdtempSync(join(tmpdir(), "doccheck-"));
afterAll(() => rmSync(root, { recursive: true, force: true }));

test("a query-only link is checked against its own page's headings", () => {
  expect(spawnSync("git", ["init", "-q", root]).status).toBe(0);
  mkdirSync(join(root, "docs/wiki"), { recursive: true });
  writeFileSync(join(root, "README.md"), "# Made up\n");
  writeFileSync(join(root, "docs/wiki/tides.md"), "# Tides\n\n[here](?x#tides) and [nowhere](?x#missing)\n");
  const r = spawnSync(process.execPath, [join(import.meta.dir, "doccheck.ts"), "links"], { cwd: root, encoding: "utf8" });
  expect(r.stdout).toBe('links: 1 problem(s)\n  - docs/wiki/tides.md:3: ?x#missing: anchor "#missing" not in docs/wiki/tides.md\n');
  expect(r.status).toBe(1);
});
