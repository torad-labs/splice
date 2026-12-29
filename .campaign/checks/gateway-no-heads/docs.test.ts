// gnh-docs: the decision that the Splice gateway serves every provider itself is written where splice records its
// decisions (docs/specs/door-default.md), in the README's provider section and in the splice skill's reference, in the
// same words: the selector `claude-<provider>--<model id>` (a Claude model keeping its own Anthropic id), the
// `[door.selector_aliases]` table, and the values a provider now carries for the gateway. The repository is public, so no
// example names a provider or model of anyone's own setup.

import { describe, expect, test } from "bun:test";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { ROOT } from "../server/lib/harness.ts";

const read = (p: string) => readFileSync(join(ROOT, p), "utf8");

/** The text of `doc` from the heading that matches `heading` to the next heading of the same level or higher. */
function section(doc: string, heading: RegExp): string {
  const lines = doc.split("\n");
  const start = lines.findIndex((l) => /^#{2,4} /.test(l) && heading.test(l));
  if (start < 0) return "";
  const level = lines[start]!.match(/^#+/)![0].length;
  const end = lines.findIndex((l, i) => i > start && /^#+ /.test(l) && l.match(/^#+/)![0].length <= level);
  return lines.slice(start, end < 0 ? undefined : end).join("\n");
}

const doorDefault = read("docs/specs/door-default.md");
const decision = section(doorDefault, /gateway serves every provider/i);
const readme = section(read("docs/wiki/providers-and-accounts.md"), /^## Provider support/);
const referenceDir = "app/src/main/resources/manager-home/.claude/skills/splice/reference";
const reference = readdirSync(join(ROOT, referenceDir))
  .map((f) => read(join(referenceDir, f)))
  .join("\n");

describe("gnh-docs", () => {
  test("no example names a provider of anyone's own setup", () => {
    for (const text of [decision, readme, reference]) expect(text.toLowerCase()).not.toContain("inkling");
  });
});
