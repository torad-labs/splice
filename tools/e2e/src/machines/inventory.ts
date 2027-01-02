// What is on a machine, read the way its owner could read it: the commands on their PATH, what their processes
// listen on, what `splice` itself lists, and the checksums of the files an upgrade must not lose or change.
import type { Machine } from "./machine.ts";
import type { Inventory } from "./receipt.ts";

export interface Where {
  /** The daemon's control port on loopback. */
  readonly controlPort: number;
  /** The state folder, as the person's shell would write it. */
  readonly stateDir: string;
}

export const DEFAULT_WHERE: Where = { controlPort: 3096, stateDir: "$HOME/.splice/state" };

const SCRIPT = (where: Where) => `
config="\${XDG_CONFIG_HOME:-$HOME/.config}/splice"
state="${where.stateDir}"
echo "@@cli"; splice version 2>&1 | head -1
echo "@@daemon"; curl -fsS -m 5 http://127.0.0.1:${where.controlPort}/health 2>/dev/null; echo
echo "@@config"; echo "$config/splice.toml"; sha256sum < "$config/splice.toml" | cut -d' ' -f1; base64 -w0 "$config/splice.toml"; echo
echo "@@commands"; for f in "$HOME"/.local/bin/*; do case "$(readlink -f "$f")" in */splice-launch|*/share/splice/splice*) basename "$f";; esac; done
echo "@@listeners"; ss -Hltnp 2>/dev/null | grep 'users:' | awk '{print $4}' | sort -u
echo "@@units"; systemctl --user list-units 'splice*' --all --no-legend --plain 2>/dev/null | awk '{print $1, $3, $4}' | grep -v '^splice-peer-host-' | sort
echo "@@models"; splice claude --json 2>/dev/null; echo
echo "@@accounts"; splice accounts --json 2>/dev/null; echo
echo "@@sessions"; find "$HOME" -maxdepth 4 -path '*/projects/*' -name '*.jsonl' -type f 2>/dev/null | sort | xargs -r sha256sum
echo "@@secrets"; for f in "$config"/keys.toml "$config"/auth/*.json "$state"/mgmt-key "$state"/desktop-key "$state"/terminal-key; do [ -f "$f" ] && sha256sum "$f"; done
echo "@@state"; (cd "$state" 2>/dev/null && find . -maxdepth 1 -mindepth 1 | sed 's|^\\./||' | sort)
true
`;

function sections(out: string): Map<string, string[]> {
  const found = new Map<string, string[]>();
  let current: string[] | undefined;
  for (const line of out.split("\n")) {
    if (line.startsWith("@@")) {
      current = [];
      found.set(line.slice(2), current);
    } else if (line !== "") current?.push(line);
  }
  return found;
}

function json(lines: string[] | undefined): Record<string, unknown> {
  const text = (lines ?? []).join("\n").trim();
  if (!text.startsWith("{")) return {};
  try {
    return JSON.parse(text) as Record<string, unknown>;
  } catch (error) {
    if (error instanceof SyntaxError) return {};
    throw error;
  }
}

const NESTED = new Set(["providers", "heads", "remote", "door", "server", "gateway", "projects"]);

/** The tables of a splice.toml, by name: `providers.acme`, `heads.claudex`, `door.commands.claude-acme`, `share`. */
export function tablesOf(toml: string): string[] {
  const names: string[] = [];
  const isTable = (value: unknown): value is Record<string, unknown> =>
    value !== null && typeof value === "object" && !Array.isArray(value);
  const root = Bun.TOML.parse(toml) as Record<string, unknown>;
  for (const [name, value] of Object.entries(root)) {
    if (!isTable(value)) continue;
    const inner = Object.entries(value).filter(([, child]) => isTable(child));
    if (!NESTED.has(name) || Object.keys(value).length > inner.length || inner.length === 0) names.push(name);
    for (const [child, table] of NESTED.has(name) ? inner : []) {
      if (name === "door" && child === "commands" && isTable(table)) {
        for (const command of Object.keys(table)) names.push(`door.commands.${command}`);
      } else names.push(`${name}.${child}`);
    }
  }
  return names.sort();
}

function checksums(lines: string[] | undefined, home: (path: string) => string): Record<string, string> {
  const sums: Record<string, string> = {};
  for (const line of lines ?? []) {
    const match = /^([0-9a-f]{64})\s+(.+)$/.exec(line);
    if (match) sums[home(match[2]!)] = match[1]!;
  }
  return sums;
}

export async function inventory(machine: Machine, where: Where = DEFAULT_WHERE): Promise<Inventory> {
  const ran = await machine.run("person", SCRIPT(where), { timeoutS: 180 });
  const part = sections(ran.out);
  const home = (path: string) => path.replace(/^\/home\/person\//, "~/");
  const [configPath = "", configSum = "", configBytes = ""] = part.get("config") ?? [];
  const toml = Buffer.from(configBytes, "base64").toString("utf8");
  const models = json(part.get("models")).models;
  const providers = json(part.get("accounts")).providers;
  const accounts: string[] = [];
  for (const provider of Array.isArray(providers) ? providers as Record<string, unknown>[] : []) {
    for (const account of Array.isArray(provider.accounts) ? provider.accounts as Record<string, unknown>[] : []) {
      accounts.push(`${String(provider.provider)}/${String(account.label)} (${String(account.kind)})`);
    }
  }
  return {
    cli: (part.get("cli")?.[0] ?? "").replace(/^splice /, ""),
    daemon: String(json(part.get("daemon")).version ?? ""),
    config: { path: home(configPath), sha256: configSum, tables: toml === "" ? [] : tablesOf(toml) },
    commands: (part.get("commands") ?? []).sort(),
    listeners: part.get("listeners") ?? [],
    units: part.get("units") ?? [],
    models: (Array.isArray(models) ? models as { model?: unknown }[] : []).map((row) => String(row.model)).sort(),
    accounts: accounts.sort(),
    sessions: checksums(part.get("sessions"), home),
    secrets: checksums(part.get("secrets"), home),
    state: part.get("state") ?? [],
  };
}
