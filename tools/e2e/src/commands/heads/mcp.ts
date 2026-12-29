import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { recordHandledError } from "../../../../gate/src/lib/handled-error.ts";
import { note, type Report } from "./context.ts";

// ── the operator-shaped tool surface ─────────────────────────────────────────
// Operator 2026-09-15: claude-muse 400d with "name must be at most 64 characters, got 68".
// The live offender was this composed MCP tool name. Tier 2 used to launch in an empty
// mktemp dir, so the session never carried an operator-shaped tool surface. Planting this
// name into the scratch dir is the cheapest honest stand-in that does not depend on which
// plugins happen to be installed. Length is load-bearing: keep it over 64.
//
// THE NAME IS COMPOSED, NOT DECLARED. Claude Code spells an MCP tool mcp__<server key>__<tool>,
// so the 68 characters come from the .mcp.json KEY plus the name the server advertises in its
// tools/list — never from a string anybody writes out in full. Both halves live here; the server
// owns only its short half (tools/e2e/fixtures/mcp_overlong_tool_server.ts).
//
// REDO 2026-09-17 — the first version of this arm was inert. It planted an INLINE `-c` one-liner
// that exits before the first byte of the stdio handshake, and it wrote no settings, so the
// project MCP server was never even enabled. Claude Code registered zero tools, the 68-char name
// never reached the wire, and the arm could not have caught the 400 it exists to catch. Both
// halves are fixed below: a REAL server, and the settings line that enables it non-interactively.
export const OVERLONG_MCP_SERVER = "plugin_desktop-commander_desktop-commander";
export const OVERLONG_MCP_TOOL = "read_process_output";
export const OVERLONG_TOOL_NAME = `mcp__${OVERLONG_MCP_SERVER}__${OVERLONG_MCP_TOOL}`;
/** The longest tool name the upstream accepts. */
const NAME_CAP = 64;
export const OVERLONG_MCP_LOG_NAME = "mcp-handshake.jsonl";
export const OVERLONG_MCP_SERVER_SCRIPT = "tools/e2e/fixtures/mcp_overlong_tool_server.ts";

/**
 * Plants the server AND enables it. A project-scoped .mcp.json is INERT on its own: Claude Code
 * asks the operator to approve it on first sight, and tier 2 drives a TUI with nobody to answer,
 * so an unapproved server silently contributes no tools. `enabledMcpjsonServers` names this one
 * server; `enableAllProjectMcpServers` is the blanket form of the same permission — both are read
 * from project settings (scratch/.claude/settings.local.json, the same file Claude Code writes
 * itself when a human clicks approve). VERIFIED SEPARATELY against Claude Code 2.1.257 on
 * 2026-09-17: each key ALONE makes the client spawn the planted server and pull its tools (the
 * server's handshake receipt lands either way), so neither is decoration and either one is a
 * sufficient enable — which is why the selftest accepts either. Both are written because the
 * scratch dir is thrown away at the end of the head, so there is nothing to keep tidy.
 *
 * `claude mcp list` is NOT the oracle here and says "Pending approval" for this server no matter
 * what these settings say: it reports the per-project approval recorded in ~/.claude.json, which
 * the harness deliberately does not touch (it is the operator's own global file). The oracle is
 * whether the server is actually spawned — which is what mcpSurfaceOk reads.
 */
export function plantOverlongMcp(scratch: string, root: string): void {
  // The server's path rides into the args array as an ABSOLUTE path: the server is spawned with
  // the scratch as cwd today, but the receipt the gate reads must not depend on that staying true.
  writeFileSync(
    join(scratch, ".mcp.json"),
    JSON.stringify(
      {
        mcpServers: {
          [OVERLONG_MCP_SERVER]: {
            command: "bun",
            args: [join(root, OVERLONG_MCP_SERVER_SCRIPT)],
            env: { SPLICE_E2E_MCP_LOG: join(scratch, OVERLONG_MCP_LOG_NAME) },
          },
        },
      },
      null,
      2,
    ) + "\n",
  );
  const settings = join(scratch, ".claude");
  mkdirSync(settings, { recursive: true });
  writeFileSync(
    join(settings, "settings.local.json"),
    JSON.stringify({ enabledMcpjsonServers: [OVERLONG_MCP_SERVER], enableAllProjectMcpServers: true }, null, 2) + "\n",
  );
}

/**
 * The receipt that proves the tool surface was REAL, read from the JSONL the planted server
 * appends per JSON-RPC method it serves, and from the .mcp.json that named the server. The composed
 * name must be over the 64-character cap, and two facts are observable: Claude Code completed the
 * `initialize` handshake with the server, and it pulled `tools/list` and was answered with OVERLONG_MCP_TOOL. Since Claude Code composes
 * mcp__<server key>__<advertised tool>, a served tools/list IS the 68-char name entering this
 * session's tool surface — the surface the operator's muse turn carried when it 400d.
 *
 * WHY NOT THE WIRE BYTES. The stronger receipt — the exact request the head sent upstream — needs
 * the head-side tap docs/architecture/request-byte-contracts.md describes and that does not exist yet (the same gap
 * emitReceipt marks contract_bound=false for), and a perf row carries no tool names at all
 * (PerfStats.kt writes ts/model/outcome/marks/counters). So this gate asserts the name entered
 * the session and the turn assertions assert the head answered anyway: an unshortened over-cap
 * name comes back 400 and turn 1 never renders ANSWER=42. Together that is the catch.
 */
export function mcpSurfaceOk(scratch: string): { ok: boolean; verdict: string } {
  const path = join(scratch, OVERLONG_MCP_LOG_NAME);
  if (!existsSync(path)) {
    return {
      ok: false,
      verdict:
        `no MCP handshake receipt at ${path} — Claude Code never spawned the planted server ` +
        "(is it enabled in the scratch settings?)",
    };
  }
  const rows: Array<Record<string, unknown>> = [];
  for (const line of readFileSync(path, "utf8").split("\n")) {
    if (!line.trim()) continue;
    try {
      rows.push(JSON.parse(line) as Record<string, unknown>);
    } catch (err) {
      if (!(err instanceof SyntaxError)) throw err;
      recordHandledError("e2e.heads.mcp-receipt-json", err);
      continue;
    }
  }
  const methods = rows.map((r) => String(r["method"] ?? ""));
  if (!methods.includes("initialize")) {
    return {
      ok: false,
      verdict:
        `MCP receipt has no initialize row (methods: ${methods.length ? JSON.stringify(methods) : "<none>"}) — ` +
        "the stdio handshake never completed",
    };
  }
  const listed = rows
    .filter((r) => r["method"] === "tools/list")
    .flatMap((r) => ((r["tools"] as string[] | undefined) ?? []));
  if (!listed.length) {
    return {
      ok: false,
      verdict:
        `MCP receipt has no tools/list row (methods: ${JSON.stringify(methods)}) — the server initialized but its ` +
        "tools never entered the session",
    };
  }
  if (!listed.includes(OVERLONG_MCP_TOOL)) {
    return {
      ok: false,
      verdict:
        `MCP server advertised ${JSON.stringify(listed)}, not ${JSON.stringify(OVERLONG_MCP_TOOL)} — ` +
        `the composed name is no longer ${JSON.stringify(OVERLONG_TOOL_NAME)}`,
    };
  }
  const planted = JSON.parse(readFileSync(join(scratch, ".mcp.json"), "utf8")) as { mcpServers: Record<string, unknown> };
  const composed = `mcp__${Object.keys(planted.mcpServers).join()}__${OVERLONG_MCP_TOOL}`;
  if (composed.length <= NAME_CAP) {
    return {
      ok: false,
      verdict: `the planted tool composes to ${JSON.stringify(composed)}, ${composed.length} chars: not over the ${NAME_CAP}-char cap this arm exists to cross`,
    };
  }
  return {
    ok: true,
    verdict:
      `initialize + tools/list served; ${JSON.stringify(OVERLONG_MCP_TOOL)} advertised, so ` +
      `${JSON.stringify(composed)} (${composed.length} chars) entered the session tool surface`,
  };
}

/** pass/fail wrapper, shared by tier 2 and the mcp-oracle tier so the selftest exercises the exact
 *  gate tier 2 runs (same shape as perfGate above, for the same reason). */
export function mcpSurfaceGate(report: Report, key: string, scratch: string): void {
  const { ok, verdict } = mcpSurfaceOk(scratch);
  if (ok) {
    note(`    tool surface: ${verdict}`);
    report.ok(`${key}/mcp-tool-surface`);
  } else {
    report.bad(`${key}/mcp-tool-surface`, verdict);
  }
}
