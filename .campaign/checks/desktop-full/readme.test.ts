// df-readme: a person learns the two ways to put Claude Desktop on splice from the wiki's Claude Desktop page, and what
// splice writes for them from the wiki's disk page.

import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";

const PAGE = readFileSync("docs/wiki/claude-desktop.md", "utf8");
const DISK = readFileSync("docs/wiki/disk-and-privacy.md", "utf8");

/** The text under `heading` up to the next heading of the same level, or "" when there is no such heading. */
function section(text: string, heading: string): string {
  const lines = text.split("\n");
  const start = lines.findIndex((l) => l.trim() === heading);
  if (start < 0) return "";
  const level = heading.match(/^#+/)?.[0] ?? "##";
  const rest = lines.slice(start + 1);
  const end = rest.findIndex((l) => l.startsWith(`${level} `));
  return rest.slice(0, end < 0 ? rest.length : end).join("\n");
}

/** The disk page's table rows (lines starting with `|`) whose first cell names `needle`. */
function fileRows(needle: string): string[] {
  return DISK.split("\n").filter((l) => l.startsWith("|") && (l.split("|")[1] ?? "").includes(needle));
}

const DESKTOP = section(PAGE, "## Claude Desktop on splice");

describe("df-readme", () => {
  test("the Claude Desktop page explains both ways and the commands a person types", () => {
    expect(DESKTOP).toContain("splice desktop on --replace-default --yes");
    expect(DESKTOP).toContain("splice launch claude-desktop");
    expect(DESKTOP).toContain("splice desktop off");
    for (const mode of ["app", "side_by_side", "standard", "other", "off"]) expect(DESKTOP).toContain(`\`${mode}\``);
    expect(DESKTOP).toContain("Chat and Cowork");
    expect(DESKTOP).toContain("Claude Desktop → Settings → Claude Code → Environment variables");
    expect(DESKTOP).toContain("quit and reopen Claude Desktop");
  });

  test("the Claude Desktop page says where the configuration lives and how the key reaches Desktop without being written", () => {
    expect(DESKTOP).toContain("Claude-3p/configLibrary");
    expect(DESKTOP).toContain("splice desktop credential");
    expect(DESKTOP).toContain("/etc/claude-desktop/managed-settings.json");
  });

  test("the Claude Desktop page points at the diagnostics and the way out by uninstalling", () => {
    expect(DESKTOP).toContain("splice doctor");
    expect(DESKTOP).toContain("splice uninstall");
  });

  test("the disk page's files table has a row for each file splice writes for Desktop", () => {
    expect(fileRows("desktop-credential").length).toBe(1);
    expect(fileRows("configLibrary").length).toBeGreaterThanOrEqual(1);
    expect(fileRows("configLibrary").join("\n")).toContain("_meta.json");
  });
});
