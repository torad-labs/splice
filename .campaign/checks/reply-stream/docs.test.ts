// live-docs: the live route is documented for anyone who runs splice, beside the other control routes: what it
// answers, every event and its fields, the snapshot on joining, the ping, the key it needs, and what is never sent.
// The repository is public, so the page names no person, app or machine.

import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";

const ROOT = join(import.meta.dir, "..", "..", "..");
const PAGE = join(ROOT, "docs", "live-reply.md");

describe("live-docs", () => {
  test("the page names no person, app or machine", () => {
    const page = readFileSync(PAGE, "utf8");
    for (const word of [/marcos/i, /\beli\b/i, /telegram/i, /torad/i, /\bpanel\b/i, /vast\.ai/i, /macbook/i, /mac mini/i, /\/home\//]) {
      expect(page).not.toMatch(word);
    }
  });

});
