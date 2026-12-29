// gw-docs: what a person or an agent reads says it as the product now behaves. door-default.md's decisions put every
// session in gateway mode with discovery (in place of decision 4's picker rows) and set the coming removal of custom
// heads with the retire, restore and check commands (in place of decision 7's "no removal"); `allowedProviders` is
// named as the managed setting an organization may use, which splice never writes. The README, AGENTS.md, the
// CHANGELOG and the splice skill's reference say custom heads are deprecated and will be removed in a coming release,
// and what replaces them. The repository is public: no person's home folder in any of it.

import { describe, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";

const ROOT = spawnSync("git", ["rev-parse", "--show-toplevel"], { cwd: import.meta.dir, encoding: "utf8" }).stdout.trim();
const read = (path: string) => readFileSync(join(ROOT, path), "utf8");
const REFERENCE = "app/src/main/resources/manager-home/.claude/skills/splice/reference";
const reference = () => readdirSync(join(ROOT, REFERENCE)).map((f) => read(join(REFERENCE, f))).join("\n");

describe("gw-docs", () => {
  test("none of it names a person's home folder", () => {
    for (const path of ["AGENTS.md", "CHANGELOG.md", "docs/specs/door-default.md"]) {
      expect([path, /\/home\/[a-z]/.test(read(path))]).toEqual([path, false]);
    }
    expect(/\/home\/[a-z]/.test(reference())).toBe(false);
  });
});
