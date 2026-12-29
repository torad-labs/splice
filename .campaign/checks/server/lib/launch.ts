// What a laptop's daemon answers a launch of a command, and the key helper it hands Claude Code.

import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import type { Splice } from "./harness.ts";

export interface Recipe {
  env: Record<string, string>;
  argv: string[];
}

/** What Claude Code would be launched with for `command` on `laptop`. */
export async function recipe(laptop: Splice, command: string): Promise<Recipe> {
  const body = new URLSearchParams({ dangerouslySkipPermissions: "0", cwd: laptop.home, launch: "1" });
  const r = await laptop.api(`/launch/${command}`, { method: "POST", body: body.toString(), headers: { "content-type": "application/x-www-form-urlencoded", accept: "application/json" } });
  if (r.status !== 200) throw new Error(`launching ${command} answered ${r.status}: ${await r.text()}`);
  return (await r.json()) as Recipe;
}

/** The apiKeyHelper the recipe hands Claude Code: from a --settings argument, or the command's settings.json. */
export function helperOf(rec: Recipe): string | null {
  const i = rec.argv.indexOf("--settings");
  const sources: string[] = [];
  if (i >= 0 && rec.argv[i + 1]) {
    const v = rec.argv[i + 1]!;
    sources.push(v.trim().startsWith("{") ? v : existsSync(v) ? readFileSync(v, "utf8") : "{}");
  }
  const dir = rec.env.CLAUDE_CONFIG_DIR;
  if (dir && existsSync(join(dir, "settings.json"))) sources.push(readFileSync(join(dir, "settings.json"), "utf8"));
  for (const s of sources) {
    const h = (JSON.parse(s) as { apiKeyHelper?: string }).apiKeyHelper;
    if (h) return h;
  }
  return null;
}
