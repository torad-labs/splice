// What `release beta`, `release hub` and `release verify` share: running a build's commands, and the hashes that say
// which MCP hub pair is the qualified one.
import { readFileSync } from "node:fs";
import { join } from "node:path";

export const HUB_PINS = "tools/release/mcp-hub.sha256";

/** Why a verb stops, in the words its caller reads. */
export class Refusal extends Error {}

/** Runs a command for `release <verb>`: quiet, its trimmed stdout; not quiet, straight to the terminal. A command that
 *  fails is a Refusal with its exit status or signal, and with what it said when it was quiet. */
export function runner(verb: string) {
  return (argv: string[], cwd: string, { env = Bun.env, quiet = true }: { env?: Record<string, string | undefined>; quiet?: boolean } = {}): string => {
    const child = Bun.spawnSync(argv, { cwd, env, stdin: "ignore", stdout: quiet ? "pipe" : "inherit", stderr: quiet ? "pipe" : "inherit" });
    if (child.exitCode !== 0) {
      const said = quiet ? `\n${child.stderr?.toString() ?? ""}${child.stdout?.toString() ?? ""}`.trimEnd() : "";
      throw new Refusal(`release ${verb}: ${argv.join(" ")} exited ${child.exitCode ?? child.signalCode}${said}`);
    }
    return quiet ? (child.stdout?.toString() ?? "").trim() : "";
  };
}

export function sha256(path: string): string {
  return new Bun.CryptoHasher("sha256").update(readFileSync(path)).digest("hex");
}

/** The checkout's pins file as name to hash; a line without both is not a pin. */
export function hubPins(repoRoot: string): Map<string, string> {
  const found = new Map<string, string>();
  for (const line of readFileSync(join(repoRoot, HUB_PINS), "utf8").split("\n")) {
    const [hash, name] = line.trim().split(/\s+/);
    if (hash && name) found.set(name, hash);
  }
  return found;
}
