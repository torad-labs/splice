// What a person is told, in each place they would look, about a part a start left out: a wrong part of splice.toml or
// of splice's own modes is off and said, and the rest runs (0.8.0).

import { expect } from "bun:test";
import { readFileSync } from "node:fs";
import type { Splice } from "./harness.ts";

// biome-ignore lint/suspicious/noControlCharactersInRegex: the escape that starts a terminal colour
const plain = (text: string) => text.replace(/\u001b\[[0-9;]*m/g, "").split("\n");

/** The lines of each place: the daemon log's OFF lines, `splice status`, `splice doctor`, and `splice check-config`,
 *  which exits 3 on a file with a part that is off. */
export function told(s: Splice): Record<string, string[]> {
  const check = s.cli(["check-config"]);
  expect(check.code, `${check.out}${check.err}`).toBe(3);
  return {
    "the daemon log": plain(readFileSync(s.log, "utf8")).filter((line) => line.includes("OFF:")),
    "splice status": plain(s.cli(["status"]).out),
    "splice doctor": plain(s.cli(["doctor"]).out),
    "splice check-config": plain(check.out + check.err),
  };
}

/** Every finding is said in every place, each on a line holding all of its words; gives the places back. */
export function expectTold(s: Splice, ...findings: string[][]): Record<string, string[]> {
  const places = told(s);
  for (const [where, lines] of Object.entries(places)) {
    for (const words of findings) {
      expect(lines.some((line) => words.every((w) => line.includes(w))), `${where} says ${words.join(" ... ")}:\n${lines.join("\n")}`).toBe(true);
    }
  }
  return places;
}

/** The capabilities `splice status` lists as declared, by name. */
export function capabilitiesListed(s: Splice): string[] {
  return plain(s.cli(["status"]).out).flatMap((line) => /^\s*capability\s+(\S+)/.exec(line)?.[1] ?? []);
}
