// restart-at-once, docs-skill: the splice skill's reference and the manager's own CLAUDE.md tell the manager agent
// what a restart does now: the change applies at once and what is answering finishes, except where a restart still
// stops the daemon whole; `--wait` brings back the old wait. No sentence still tells it to warn that a restart cuts
// every turn in flight. Whitespace is read as one space, so a sentence wrapped across lines reads whole.

import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { ROOT } from "./lib/harness.ts";

const HOME = "app/src/main/resources/manager-home";
const REF = `${HOME}/.claude/skills/splice/reference`;
const read = (p: string) => readFileSync(join(ROOT, p), "utf8");

describe("docs-skill", () => {
  test("no person's machine is named", () => {
    for (const p of [`${HOME}/CLAUDE.md`, `${REF}/cli.md`, `${REF}/operations.md`, `${REF}/reliability-mcp-install.md`, `${REF}/heads-and-backends.md`]) {
      expect(read(p)).not.toMatch(/\/home\/marcos|\/Users\/marcos/);
    }
  });
});
