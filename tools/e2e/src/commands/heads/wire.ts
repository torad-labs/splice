import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { errorMessage, recordHandledError } from "../../../../gate/src/lib/handled-error.ts";
import { exitStatusOf } from "../../../../gate/src/lib/status.ts";
import { FatalError, note, authed, type Head, type Context } from "./context.ts";

// ── the request-byte contract receipt (#924 Phase 1) ─────────────────────────
// On a tier-1 200, drop a receipt beside the goldens. The FULL binding — sha256 of the exact
// UPSTREAM request bytes the head sent, checked against sha256(builderOutput) so a blind
// golden-regenerate can't go green — needs a head-side upstream-request tap that does NOT exist yet
// (the head doesn't surface the bytes its RequestBuilder produced). Until that lands, this records
// what IS observable client-side and marks contract_bound=false. See docs/architecture/request-byte-contracts.md for the
// tap + the enforcement it unlocks. This makes the receipt file + emission point real, not the
// binding — so wiring the tap is a localized change.
// DR-111: E2E_RECEIPT_DIR redirects emission for harness selftests — a loopback run against a
// real head KEY must never fabricate that head's in-repo receipt (the binding would grade fakes).
export const RECEIPT_NOTE =
  "upstream-request-bytes tap not wired; sha256(builderOutput)==receipt.hash inactive — see docs/architecture/request-byte-contracts.md";

export function receiptDir(root: string): string {
  return process.env.E2E_RECEIPT_DIR || join(root, "tools/e2e/receipts");
}

function emitReceipt(dir: string, key: string, model: string, httpStatus: number): void {
  mkdirSync(dir, { recursive: true });
  const path = join(dir, `${key}.json`);
  writeFileSync(
    path,
    JSON.stringify(
      {
        head: key,
        model,
        http_status: httpStatus,
        observed_at: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
        contract_bound: false,
        note: RECEIPT_NOTE,
      },
      null,
      2,
    ) + "\n",
  );
  note(`    receipt: ${path} (contract_bound=false — see docs/architecture/request-byte-contracts.md)`);
}

const DISCOVERY_FIELDS = ["key", "label", "port", "healthy", "authKind"] as const;

/**
 * authKind is load-bearing, not decoration: it is the ONLY thing that tells tier 1 whether a head
 * holds a splice credential or forwards the caller's own upstream (see probeBearer). A daemon too
 * old to report the field is a HARD failure rather than a default — guessing "probably not
 * client-auth" is exactly the assumption that leaks the mgmt key.
 */
export function parseHeads(payload: string): Head[] {
  const rows = (JSON.parse(payload) as { heads?: Array<Record<string, unknown>> }).heads ?? [];
  return rows.map((h) => {
    const missing = DISCOVERY_FIELDS.filter((k) => !(k in h));
    if (missing.length) {
      throw new FatalError(
        `/api/heads row ${JSON.stringify(h["key"] ?? null)} lacks ${JSON.stringify(missing)} — daemon predates this harness`,
      );
    }
    return Object.fromEntries(DISCOVERY_FIELDS.map((k) => [k, String(h[k])])) as unknown as Head;
  });
}

// The cheap tier of every dialect this harness can meet. `haiku` was the missing one and it was a
// COST TRAP, not a cosmetic gap: the Anthropic catalog is fable/opus/sonnet/haiku
// (app/src/main/resources/splice.example.toml:275-289), none of which matched `mini|spark|flash|lite`, so an
// anthropic-passthrough head fell through to rows[0] — claude-fable-5, simultaneously the most
// expensive row and the head's pinned_model. Verified live: grok (grok-4.6/4.5/4.3) and kimi
// (k3-256k/kimi-for-coding/k3[1m]) match nothing either and take that same fallback today.
export const DEFAULT_CHEAP_MODEL_RE = "haiku|mini|spark|flash|lite|nano";

/** The model a probe will spend on, and WHY it was chosen. No silent fallback: tier 1 spends real
 *  provider quota, so a run that cannot find a cheap row must SAY it is about to bill the catalog
 *  head — the failure mode this replaces was invisible. */
export function pickModel(catalog: string, cheapRe: string): { model: string; why: string } {
  const rows = ((JSON.parse(catalog) as { data?: Array<{ id: string }> }).data ?? []).map((d) => d.id);
  if (!rows.length) throw new FatalError("/v1/models returned an empty catalog");
  const cheap = rows.filter((r) => new RegExp(cheapRe).test(r));
  const why = cheap.length
    ? `cheap tier, matched /${cheapRe}/`
    : `NO row matched /${cheapRe}/ — falling back to the catalog head, the MOST EXPENSIVE row of ${JSON.stringify(rows)}`;
  return { model: (cheap[0] ?? rows[0])!, why };
}

/**
 * The bearer a tier-1 probe presents to a head, or a refusal when it must not be probed.
 *
 * SAFETY (HD-15): a client-auth head holds NO splice credential. ClientAuth.authorize lets its
 * callers through and ClientAuth.forwardedClientHeaders copies the inbound Authorization header
 * VERBATIM to the vendor, via TurnPreparation (both in features/turns, splice.head.ClientAuth).
 * Presenting $MGMT there shipped the daemon's own 32-byte management key to api.anthropic.com; the
 * head now refuses a turn carrying splice's own keys (ClientAuth.allowUnlessOwnKey), so the probe
 * gets a 401 instead — and ClientAuthProvider.allowRefreshAfterFailure is false, so that 401
 * surfaces bare and reads like a product bug. Cited by symbol, never by line: the line numbers went
 * stale. Such a head is probed ONLY with a real caller credential, or not at all.
 * ALLOWLIST, not a blocklist. `authKind !== "client"` recognized exactly one dangerous value and
 * treated every other string as safe, including strings nobody has verified — a gate that fails
 * OPEN, eight lines below discovery's own law that guessing is what leaks the key. authKind is
 * ctx.providerCfg.auth.kind, the operator's raw TOML string (ManagedHeadFactory.kt:58), and
 * AuthKindRegistry.from() deliberately tolerates a custom kind by returning null, so an
 * unrecognized value here is reachable by config alone. Whether such a head forwards the caller's
 * Authorization upstream is exactly what we do not know, so it is refused rather than probed with
 * $MGMT. Review 2026-08-28 (PR 99, comment 3).
 *
 * "skip" is the legit client-auth skip; the unknown kind THROWS (DR-49a): the shell's `exit 1`
 * died inside tier1's command-substitution subshell, the parent read the same rc as the legit
 * skip, and the FATAL text scrolled past as decoration on a run that exited 0.
 */
export function probeBearer(authKind: string, mgmt: string, clientToken: string | undefined): string | "skip" {
  switch (authKind) {
    case "client":
      return clientToken ? clientToken : "skip";
    case "chatgpt-oauth":
    case "grok-oauth":
    case "kimi-oauth":
    case "muse-oauth":
    case "api-key":
      return mgmt;
    default:
      throw new FatalError(
        `unrecognized authKind '${authKind}' — refusing to probe. A head whose auth kind this\n` +
          "       harness does not know may forward the Authorization header upstream, so\n" +
          "       presenting $MGMT could leak the daemon management key to a vendor. Add the\n" +
          "       kind to probeBearer() once you have confirmed which side holds the credential.",
      );
  }
}

// ── tier 1: wire probe ───────────────────────────────────────────────────────
export async function tier1(ctx: Context, head: Head): Promise<void> {
  const { key, port, authKind } = head;
  // The credential decision comes FIRST — before /v1/models, before the turn, before count_tokens.
  // Every one of those presents a bearer to the head, so there is no safe "probe a little" state.
  // An unrecognized kind THROWS out of here as the harness-FATAL its text promises (DR-49a).
  const bearer = probeBearer(authKind, ctx.mgmt, ctx.clientToken);
  if (bearer === "skip") {
    ctx.report.skipped(
      `${key}/wire`,
      "client-auth head, no caller credential supplied (set SPLICE_E2E_CLIENT_TOKEN to probe it)",
    );
    ctx.report.skipped(`${key}/count_tokens`, "client-auth head, no caller credential supplied");
    return;
  }
  const modelVar = `E2E_MODEL_${key.toUpperCase().replaceAll("-", "_")}`;
  let model = process.env[modelVar] ?? "";
  let why = `${modelVar} override`;
  if (!model) {
    let picked: { model: string; why: string };
    try {
      // /v1/models sits behind the head's authorize() like every other head route, so discovery must
      // present a credential — the SAME one the probe itself will send, never unconditionally $MGMT.
      // Without it the head correctly answers authentication_error and discovery died on a KeyError.
      const catalog = await authed(bearer, `http://127.0.0.1:${port}/v1/models`, 5000);
      if (catalog.status !== 200) throw new FatalError(`/v1/models answered HTTP ${catalog.status}: ${catalog.body.slice(0, 120)}`);
      picked = pickModel(catalog.body, process.env.E2E_CHEAP_MODEL_RE || DEFAULT_CHEAP_MODEL_RE);
    } catch (err) {
      recordHandledError("e2e.heads.model-discovery", err);
      ctx.report.bad(`${key}/wire`, `model discovery failed: ${errorMessage(err)}`);
      return;
    }
    model = picked.model;
    why = picked.why;
  }
  note(`[${key}] tier1 wire probe on :${port} model=${model}`);
  note(`    model choice: ${why}`);
  const probe = Bun.spawnSync(
    [
      process.execPath,
      join(ctx.root, "tools/e2e/probes/stream_probe.ts"),
      "--head", key,
      "--port", port,
      "--model", model,
      "--ttfb-ms", process.env.E2E_TTFB_MS || "20000",
      "--first-delta-ms", process.env.E2E_FIRST_DELTA_MS || "45000",
      "--total-ms", process.env.E2E_TOTAL_MS || "120000",
      "--gap-ms", process.env.E2E_GAP_MS || "30000",
    ],
    { env: { ...process.env, SPLICE_PROBE_BEARER: bearer }, stdio: ["ignore", "pipe", "inherit"] },
  );
  const summary = probe.stdout.toString().trim();
  if (exitStatusOf(probe) === 0) {
    note(`    ${summary}`);
    ctx.report.ok(`${key}/wire`);
    emitReceipt(ctx.receipts, key, model, 200);
  } else {
    note(`    ${summary || "<no output>"}`);
    let why2 = "probe crashed";
    try {
      why2 = ((JSON.parse(summary) as { violations: string[] }).violations ?? []).join("; ").slice(0, 300);
    } catch (err) {
      if (!(err instanceof SyntaxError)) throw err;
      recordHandledError("e2e.heads.probe-summary-json", err);
    }
    ctx.report.bad(`${key}/wire`, why2);
  }
  // DR-113: a transport failure (refused/reset/timeout) errexited the WHOLE harness with curl's
  // exit code instead of recording a per-head fail — the parse below only ever saw payloads that
  // arrived rc=0. Same set -e family as DR-110/DR-49a; in-process that is a rejected promise, and
  // it is caught HERE rather than at the top.
  let ct: string;
  let status = 0;
  try {
    const res = await authed(bearer, `http://127.0.0.1:${port}/v1/messages/count_tokens`, 10_000, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ model, messages: [{ role: "user", content: "hello" }] }),
    });
    ct = res.body;
    status = res.status;
  } catch (e) {
    ct = `TRANSPORT FAILURE: count_tokens ${(e as Error).message}`;
  }
  let counted = false;
  try {
    const tokens = (JSON.parse(ct) as { input_tokens: number }).input_tokens;
    counted = status === 200 && Number.isInteger(tokens) && tokens >= 0;
  } catch (err) {
    if (!(err instanceof SyntaxError)) throw err;
    recordHandledError("e2e.heads.count-tokens-json", err);
    counted = false;
  }
  if (counted) ctx.report.ok(`${key}/count_tokens`);
  else ctx.report.bad(`${key}/count_tokens`, `bad payload (HTTP ${status}): ${ct.slice(0, 120)}`);
}
