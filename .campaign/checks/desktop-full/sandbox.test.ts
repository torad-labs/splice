// df-sandbox: `tools/desktop-sandbox` runs the installed Claude Desktop in a sandbox of its own, and never writes the
// person's own Desktop, Claude, splice or keyring folders: a sandbox that would is refused. Its `check` command drives a
// whole round with a real Claude Desktop, which CI has none of, so it is run by hand.

import { describe, expect, setDefaultTimeout, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readdirSync, rmSync, symlinkSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ROOT, jar } from "../server/lib/harness.ts";

setDefaultTimeout(900_000);

const TOOL = join(ROOT, "tools", "desktop-sandbox", "main.ts");

function sandbox(args: string[], env: Record<string, string> = {}) {
  const r = spawnSync("bun", [TOOL, ...args], { cwd: ROOT, encoding: "utf8", timeout: 840_000, env: { ...process.env, SPLICE_JAR: jar(), ...env } });
  return { code: r.status ?? -1, out: `${r.stdout ?? ""}${r.stderr ?? ""}` };
}

describe("df-sandbox", () => {
  test("a sandbox whose folder resolves into the person's own Desktop data is refused, and nothing is made", () => {
    const fake = mkdtempSync(join(tmpdir(), "df-sandbox-home-"));
    try {
      mkdirSync(join(fake, ".config", "Claude"), { recursive: true });
      const link = join(fake, "looks-harmless");
      symlinkSync(join(fake, ".config", "Claude"), link);
      const r = sandbox(["start", "--root", join(link, "sandbox")], { HOME: fake, XDG_CONFIG_HOME: join(fake, ".config") });
      expect(r.code).not.toBe(0);
      expect(r.out).toMatch(/refus/i);
      expect(readdirSync(join(fake, ".config", "Claude"))).toEqual([]);
    } finally {
      rmSync(fake, { recursive: true, force: true });
    }
  });
});
