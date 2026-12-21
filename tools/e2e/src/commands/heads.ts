/**
 * `e2e heads [--tier 1|2|all|perf-oracle|mcp-oracle|plant-oracle] [--head KEY] [--list]`
 * `e2e heads reasoning-cache` (alias `--probe reasoning-cache`)
 * — FULL-STACK E2E OVER EVERY CONFIGURED HEAD (codex, grok, kimi, ...), plus the reasoning-cache
 * wire probe. Merged from checks/e2e/heads-e2e.sh, checks/e2e/heads-e2e-selftest.sh and
 * checks/e2e/reasoning-cache-probe.sh (restructure PR 5): one verb, no shell. (The former
 * tools/e2e/test/heads.test.ts selftest was removed in fd528798e3.)
 *
 * Head-agnostic by design: heads are DISCOVERED from the live daemon (/api/heads), so adding a
 * head to ~/.config/splice/splice.toml makes it run here with zero harness changes. Discovery is
 * the ONLY roster: a hardcoded want-list of "interesting but absent" heads used to sit here and
 * rotted into a false report — it named `kimi` while the configured key is `claude-kimi`
 * (splice.toml:196), so every full run printed "kimi: no head configured" about a head that
 * exists and works. A head that is genuinely missing is missing from splice.toml, which is the
 * operator's own file; the harness has no business second-guessing it.
 *
 *   tier 1  wire probe   — real streaming turn straight at the head port; validates the Anthropic
 *                          SSE contract + latency budgets client-side (stream_probe.ts), plus a
 *                          count_tokens sanity call. Cheap, provider-billed, seconds per head.
 *   tier 2  tmux drive   — launches the head's REAL Claude Code wrapper (claudex / claude-grok /
 *                          claude-kimi …) inside an isolated tmux server, answers first-run
 *                          prompts, plants an OPERATOR-SHAPED tool surface (a real stdio MCP
 *                          server whose composed tool name is over 64 chars — see
 *                          plantOverlongMcp), sends live prompts, asserts the answers render
 *                          and that the tool surface really formed, then runs the perf-JSONL
 *                          oracle (perfRowsOk) over the drive window.
 *
 * COST — tier 2 spends REAL provider quota on EVERY head, deliberately and without a gate,
 * including a client-auth head. That is not an oversight of tier 1's credential gate: the two
 * protect different things. Tier 1's gate exists because probing a client-auth head with $MGMT
 * would ship the daemon's own management key to the vendor (see probeBearer) — a LEAK. Tier 2
 * cannot leak it (LaunchService withholds ANTHROPIC_AUTH_TOKEN from such a head, so the wrapper
 * rides the operator's own `claude` login), it only spends. Every other head tier 2 drives spends
 * an OAuth subscription too, so gating the client-auth one alone would single out a cost that is
 * already universal. Instead the spend is announced per head at dispatch time — see tier2().
 *
 *   (perf-oracle:  selftest hook — tier 2's perf gate alone, over E2E_PERF_SINCE/E2E_PERF_WANT)
 *   (mcp-oracle:   selftest hook — tier 2's tool-surface gate alone, over E2E_MCP_SCRATCH)
 *   (plant-oracle: selftest hook — plant the MCP server + its enable settings into E2E_MCP_SCRATCH)
 * Env:
 *   E2E_TTFB_MS / E2E_FIRST_DELTA_MS / E2E_TOTAL_MS / E2E_GAP_MS   latency budgets (ms)
 *   E2E_MODEL_<HEADKEY>   full discovery model id override (default: cheapest-looking row)
 *   E2E_CHEAP_MODEL_RE    override the cheap-tier model regex (default below)
 *   E2E_KEEP_TMUX=1       keep the tmux session + scratch dir on failure for post-mortem
 *   E2E_RECEIPT_DIR       redirect tier-1 receipt emission (DR-111 — see emitReceipt)
 *   SPLICE_E2E_CLIENT_TOKEN  a REAL caller credential for client-auth heads. Without it those
 *                         heads SKIP tier 1 rather than be probed with the mgmt key — see
 *                         probeBearer() for why that would ship the key to the vendor. Setting
 *                         it to the mgmt key is a FATAL preflight error, not a shortcut.
 *
 * EXIT  0 = no FAIL row (a SKIP is not a FAIL); 1 = a FAIL row, or a harness-FATAL; 2 = bad argv,
 *       or a missing fat jar on the reasoning-cache arm (the same HARNESS_EXIT vocabulary as
 *       `e2e oracle` and `e2e code-mode`). No command here calls process.exit — the verb returns
 *       a status to tools/e2e/index.ts, and a signalled child reports as a shell would
 *       (128+signum, tools/gate/src/lib/status.ts).
 */

import { homedir } from "node:os";
import { layout } from "../../../gate/src/lib/repo.ts";
import { liveStateDir as sharedLiveStateDir, readMgmtKey } from "../../../lib/state.ts";
import { HARNESS_EXIT, FatalError, note, Report, authed, reachable, type Context } from "./heads/context.ts";
import { receiptDir, parseHeads, tier1 } from "./heads/wire.ts";
import { perfGate } from "./heads/perf.ts";
import { plantOverlongMcp, mcpSurfaceGate } from "./heads/mcp.ts";
import { tmux, tier2 } from "./heads/tmux.ts";
import { reasoningCacheProbe } from "./heads/reasoning-cache.ts";

export { HARNESS_EXIT, type Head } from "./heads/context.ts";
export { RECEIPT_NOTE, parseHeads, DEFAULT_CHEAP_MODEL_RE, pickModel, probeBearer } from "./heads/wire.ts";
export { perfRowsOk } from "./heads/perf.ts";
export {
  OVERLONG_MCP_SERVER, OVERLONG_MCP_TOOL, OVERLONG_TOOL_NAME, OVERLONG_MCP_LOG_NAME, OVERLONG_MCP_SERVER_SCRIPT,
  plantOverlongMcp, mcpSurfaceOk,
} from "./heads/mcp.ts";
export {
  type UpstreamRow, plan, assertWire, reasoningCacheHeadReady, reasoningCacheDaemonEnv,
} from "./heads/reasoning-cache.ts";

export const usage =
  "heads [--tier 1|2|all|perf-oracle|mcp-oracle|plant-oracle] [--head KEY] [--list] [--probe reasoning-cache]   " +
  "full-stack e2e over every configured head; `heads reasoning-cache` is the gateway-held reasoning-cache wire probe";

// ── the state root ───────────────────────────────────────────────────────────
/** V4-177: the same state-root rule as StatePaths.kt and app/src/main/dist/bin/splice-launch —
 *  SPLICE_STATE_DIR, then the pre-0.4 CLAUDEX_STATE_DIR, then ~/.splice/state, adopting
 *  ~/.claude-codex/state in place when that is the only root on the box.
 *
 *  Exported under this name because StateLayoutDoctorTest drives EVERY copy of the rule through
 *  production and pins this file by path: a copy that picks the other root reports "mgmt-key not
 *  found" on a healthy install, or cold-starts a second daemon against an empty state dir while
 *  the real one is serving. */
export function liveStateDir(home: string = homedir(), env: Record<string, string | undefined> = process.env): string {
  return sharedLiveStateDir(home, env);
}

// ── the heads run ────────────────────────────────────────────────────────────
function required(name: string, what: string): string {
  const v = process.env[name];
  if (!v) throw new FatalError(`set ${name} (${what})`);
  return v;
}

/** The installed CLI resolves both fields together. This probe owns no live daemon. */
function liveTarget(): { stateDir: string; controlPort: number } {
  const command = Bun.which("splice");
  if (!command) throw new FatalError("splice is not installed on PATH; cannot read the live target");
  const result = Bun.spawnSync([command, "target", "--json"], {
    env: { ...process.env, SPLICE_HEAD: "splice" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  if (result.exitCode !== 0) throw new FatalError("splice target --json failed; check the installed CLI and config");
  let target: unknown;
  try {
    target = JSON.parse(result.stdout.toString());
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error;
    throw new FatalError("splice target --json did not return JSON");
  }
  if (!target || typeof target !== "object" || !("stateDir" in target) || !("controlPort" in target) ||
      typeof target.stateDir !== "string" || !target.stateDir.startsWith("/") ||
      typeof target.controlPort !== "number" || !Number.isInteger(target.controlPort) ||
      target.controlPort < 1 || target.controlPort > 65535) {
    throw new FatalError("splice target --json did not return an absolute stateDir and a controlPort");
  }
  return { stateDir: target.stateDir, controlPort: target.controlPort };
}

async function runHeads(tier: string, onlyHead: string, list: boolean): Promise<number> {
  const root = layout().repoRoot;
  const { stateDir, controlPort } = liveTarget();
  const control = `http://127.0.0.1:${controlPort}`;
  const report = new Report();

  // ── preflight ──────────────────────────────────────────────────────────────
  if (!(await reachable(`${control}/health`, 3000))) {
    throw new FatalError(`control plane not answering on :${controlPort}; start splice before probing live heads`);
  }
  let mgmt: string;
  try {
    mgmt = readMgmtKey(stateDir);
  } catch (err) {
    if (err instanceof Error && err.message.startsWith("mgmt-key ")) {
      throw new FatalError(err.message);
    }
    throw err;
  }

  // The whole point of SPLICE_E2E_CLIENT_TOKEN is that it is NOT the mgmt key: it rides into the
  // exact Authorization header a client-auth head forwards verbatim to api.anthropic.com
  // (ClientAuth.forwardedClientHeaders). Reaching for "the token the harness already has" would
  // re-create the leak this gate exists to prevent, so refuse before a single byte reaches a head.
  const clientToken = process.env.SPLICE_E2E_CLIENT_TOKEN || undefined;
  if (clientToken !== undefined && clientToken === mgmt) {
    throw new FatalError(
      "SPLICE_E2E_CLIENT_TOKEN is the daemon mgmt key. A client-auth head forwards that header " +
        "VERBATIM to the vendor — supply a REAL caller credential or unset it.",
    );
  }

  // ── discovery ──────────────────────────────────────────────────────────────
  const discovered = await authed(mgmt, `${control}/api/heads`, 5000);
  const heads = parseHeads(discovered.body);
  if (!heads.length) throw new FatalError("/api/heads returned no heads");

  if (list) {
    for (const h of heads) {
      process.stdout.write(`${h.key}\t${h.label}\t${h.port}\t${h.healthy}\t${h.authKind}\n`);
    }
    return 0;
  }

  const ctx: Context = { root, stateDir, control, mgmt, clientToken, receipts: receiptDir(root), report };

  let matched = false;
  for (const head of heads) {
    if (onlyHead && head.key !== onlyHead) continue;
    matched = true;
    if (head.healthy !== "True" && head.healthy !== "true") {
      report.bad(head.key, "head reported unhealthy by /api/heads");
      continue;
    }
    note(`== head: ${head.key} (label=${head.label} port=${head.port} auth=${head.authKind})`);
    switch (tier) {
      case "1":
        await tier1(ctx, head);
        break;
      case "2":
        await tier2(ctx, head);
        break;
      case "all":
        await tier1(ctx, head);
        await tier2(ctx, head);
        break;
      // Selftest hook (DR-49b): run tier 2's perf gate alone over an E2E_PERF_SINCE/WANT window,
      // so the oracle's pairing rules are red/green provable without a tmux drive or provider spend.
      case "perf-oracle":
        perfGate(
          report,
          stateDir,
          head.key,
          Number(required("E2E_PERF_SINCE", "epoch ms")),
          Number(required("E2E_PERF_WANT", "min ok rows")),
        );
        break;
      // Selftest hook (V4-33), same shape and same reason as perf-oracle: run tier 2's tool-surface
      // gate alone over an E2E_MCP_SCRATCH dir, so the gate is red/green provable against a receipt
      // written by the REAL server without a tmux drive or provider spend.
      case "mcp-oracle":
        mcpSurfaceGate(report, head.key, required("E2E_MCP_SCRATCH", "scratch dir holding the handshake receipt"));
        break;
      // Selftest hook (V4-33): run the PLANT alone into E2E_MCP_SCRATCH. The selftest then reads the
      // config this produced and spawns the server from it — command, args and env exactly as
      // planted, nothing retyped. A check that greps this file for the word "enabledMcpjsonServers"
      // passes on the COMMENT that explains it; only running the plant can tell the two apart.
      case "plant-oracle":
        plantOverlongMcp(required("E2E_MCP_SCRATCH", "dir to plant into"), root);
        report.ok(`${head.key}/mcp-plant`);
        break;
      default:
        process.stderr.write(`bad --tier ${tier}\n`);
        return HARNESS_EXIT;
    }
  }

  if (onlyHead && !matched) report.bad(onlyHead, `requested head '${onlyHead}' was not returned by /api/heads`);

  // leave no stray tmux server when every session was cleaned
  if (tmux(["list-sessions"]).status !== 0) tmux(["kill-server"]);

  return report.summarize();
}

// ── the verb ─────────────────────────────────────────────────────────────────
export async function heads(argv: readonly string[]): Promise<number> {
  const args = [...argv];
  let tier = "all";
  let onlyHead = "";
  let list = false;
  let probe = "";
  if (args[0] === "reasoning-cache") {
    probe = args.shift()!;
  }
  while (args.length) {
    const a = args.shift()!;
    switch (a) {
      case "--tier":
        tier = args.shift() ?? "";
        break;
      case "--head":
        onlyHead = args.shift() ?? "";
        break;
      case "--list":
        list = true;
        break;
      case "--probe":
        probe = args.shift() ?? "";
        break;
      default:
        process.stderr.write(`unknown arg: ${a}\n`);
        return HARNESS_EXIT;
    }
  }
  try {
    if (probe) {
      if (probe !== "reasoning-cache") {
        process.stderr.write(`e2e heads: no such probe "${probe}" — expected reasoning-cache\n`);
        return HARNESS_EXIT;
      }
      return await reasoningCacheProbe();
    }
    return await runHeads(tier, onlyHead, list);
  } catch (e) {
    if (e instanceof FatalError) {
      note(`FATAL: ${e.message}`);
      return 1;
    }
    throw e;
  }
}
