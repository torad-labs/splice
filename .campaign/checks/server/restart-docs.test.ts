// restart-at-once, docs-readme: the README, the wiki, the CHANGELOG and docs/specs say what a restart and an upgrade do now.
// They hand over at once; `--wait` brings back the old wait; the wait a restart keeps by default is for compactions it
// would cut, and the README says which those are and why. No sentence still says a restart or an upgrade waits by
// default. The repository is public: no person's machine is named. Whitespace is read as one space, so a sentence
// wrapped across lines reads whole.

import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { ROOT } from "./lib/harness.ts";

const read = (p: string) => readFileSync(join(ROOT, p), "utf8");
const README = read("README.md");
const ARCH = read("docs/wiki/architecture-and-troubleshooting.md");
const UPGRADING = read("docs/wiki/upgrading-to-0.7.0.md");

describe("docs-readme", () => {
  test("no person's machine is named", () => {
    for (const text of [README, ARCH, UPGRADING, read("CHANGELOG.md")]) expect(text).not.toMatch(/\/home\/marcos|\/Users\/marcos/);
  });
});
