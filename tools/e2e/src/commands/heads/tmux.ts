import { randomUUID } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { recordHandledError } from "../../../../gate/src/lib/handled-error.ts";
import { exitStatusOf } from "../../../../gate/src/lib/status.ts";
import { note, sleep, type Head, type Context } from "./context.ts";
import { perfGate } from "./perf.ts";
import { plantOverlongMcp, mcpSurfaceGate } from "./mcp.ts";

// ── tier 2: tmux TUI drive ───────────────────────────────────────────────────
/** One tmux server per run, so two runs that drive the same head never touch each other's session. */
const TMUX_SOCK = `splice-e2e-${randomUUID().slice(0, 8)}`;

export function tmux(args: string[]): { status: number; stdout: string } {
  const child = Bun.spawnSync(["tmux", "-L", TMUX_SOCK, ...args], { stdio: ["ignore", "pipe", "pipe"] });
  return { status: exitStatusOf(child), stdout: child.stdout.toString() };
}

function pane(sess: string): string {
  const r = tmux(["capture-pane", "-pt", sess, "-S", "-160"]);
  return r.status === 0 ? r.stdout : "";
}

/**
 * Wait until the pane matches `want`. Auto-answers first-run dialogs along the way. Returns
 * "ready", "timeout" or "auth". NB: the first-run TRUST dialog draws its selection cursor
 * with the SAME `❯` glyph the input prompt uses — so readiness MUST key on the main-screen status
 * bar ("bypass permissions" / "for shortcuts"), never on `❯` (that false-matched the trust screen
 * and the harness typed prompts into a dialog that swallowed them).
 */
async function waitPane(sess: string, deadlineS: number, want: RegExp): Promise<"ready" | "timeout" | "auth"> {
  const end = Date.now() + deadlineS * 1000;
  while (Date.now() < end) {
    const p = pane(sess);
    // dialogs first — they can sit UNDER a spurious readiness match otherwise
    // The trust dialog's DEFAULT SELECTION IS "No, exit" (verified against Claude Code 2.1.257 in
    // a fresh mktemp dir, which is the only kind of dir tier 2 ever launches in — so it is always
    // untrusted and this dialog is always drawn). A bare Enter therefore ANSWERED NO and killed
    // the wrapper before a single turn; the drive then died in waitPane's 90s timeout as "TUI
    // never became ready", which reads like a head problem and is not one. `--dangerously-skip-
    // permissions` does not skip it either. So: move the cursor, then CONFIRM the trusting option
    // is the selected one before pressing Enter — a reordered or re-worded dialog stalls to the
    // timeout instead of silently answering No again.
    if (/trust this folder|do you trust/i.test(p)) {
      tmux(["send-keys", "-t", sess, /❯[ \t]*Yes/.test(p) ? "Enter" : "Down"]);
      await sleep(1000);
      continue;
    }
    if (/text style|theme to use|choose the text/i.test(p)) {
      tmux(["send-keys", "-t", sess, "Enter"]);
      await sleep(1000);
      continue;
    }
    if (/sign in|\/login to authenticate|run: .* login|not logged in/i.test(p)) return "auth";
    if (want.test(p)) return "ready";
    await sleep(1000);
  }
  return "timeout";
}

async function sendPrompt(sess: string, text: string): Promise<void> {
  tmux(["send-keys", "-t", sess, "-l", text]);
  await sleep(300);
  tmux(["send-keys", "-t", sess, "Enter"]);
}

function tier2Cleanup(key: string, sess: string, scratch: string): void {
  if (process.env.E2E_KEEP_TMUX) {
    note(`    (kept tmux session '${sess}' on socket -L ${TMUX_SOCK} and ${scratch})`);
    return;
  }
  try {
    const capture = join(tmpdir(), `${TMUX_SOCK}-${key}-pane.txt`);
    writeFileSync(capture, pane(sess));
    note(`    pane: ${capture}`);
  } catch (err) {
    recordHandledError("e2e.heads.tier2-pane-capture", err);
  }
  tmux(["kill-session", "-t", sess]);
  rmSync(scratch, { recursive: true, force: true });
}

export async function tier2(ctx: Context, head: Head): Promise<void> {
  const { key, label, authKind } = head;
  const sess = `e2e-${key}`;
  if (exitStatusOf(Bun.spawnSync(["sh", "-c", `command -v ${JSON.stringify(label)}`], { stdio: ["ignore", "pipe", "pipe"] })) !== 0) {
    ctx.report.skipped(`${key}/tui`, `wrapper '${label}' not on PATH (run: splice install)`);
    return;
  }
  // Deliberate, announced spend — not a gap in tier 1's credential gate. See the COST note in the
  // file header: tier 2 cannot leak the mgmt key on a client-auth head (LaunchService withholds
  // ANTHROPIC_AUTH_TOKEN, so the wrapper rides the operator's own login), it can only bill it.
  if (authKind === "client") {
    note("    NOTE: client-auth head — these 2 turns bill YOUR personal Anthropic subscription, not a splice credential");
  }
  const scratch = mkdtempSync(join(tmpdir(), `splice-e2e-${key}.`));
  plantOverlongMcp(scratch, ctx.root);
  // MILLISECONDS, not seconds. A second-resolution window let any row written earlier in that same
  // second fall inside it — and under `--tier all` the gap between tier 1's own perf row and this
  // line is one count_tokens call plus a mkdtemp, tens of ms. That bled tier 1 into tier 2 nearly
  // always: a tier-1 failure was re-reported as a tier-2 perf-rows failure for one event, and a
  // passing tier-1 ok row counted toward tier 2's ">= 2 ok rows", so tier 2 could go green having
  // seen only one of its own two turns.
  const startMs = Date.now();
  note(`[${key}] tier2 tmux drive: launching '${label}' in ${scratch}`);
  // keep the pane alive after exit so a crash is post-mortem-able
  tmux(["new-session", "-d", "-s", sess, "-x", "200", "-y", "50", "-c", scratch,
    `sh -c '${label}; echo E2E_WRAPPER_EXITED=$?; sleep 600'`]);

  // DR-110: the not-logged-in verdict must survive as a SKIP — the shell's bare call errexited the
  // harness before its rc was read, so the README-promised SKIP path never ran: the first
  // not-logged-in head killed the run mid-roster (no summary, no cleanup, tmux session and scratch
  // leaked).
  const ready = await waitPane(sess, 90, /bypass permissions|for shortcuts/);
  if (ready === "auth") {
    ctx.report.skipped(`${key}/tui`, "head not logged in");
    tier2Cleanup(key, sess, scratch);
    return;
  }
  if (ready !== "ready") {
    ctx.report.bad(`${key}/tui`, "TUI never became ready (90s)");
    tier2Cleanup(key, sess, scratch);
    return;
  }

  // The expected answers (ANSWER=42 / SECOND=DONE) deliberately do NOT appear in the prompt text,
  // so a match is the model's RESPONSE, never the echoed input line.
  await sendPrompt(sess, "Compute six times seven and reply with exactly ANSWER= followed by the number.");
  const turn1 = await waitPane(sess, 150, /ANSWER=42/);
  // BEFORE the early return, deliberately. When the over-long name is what broke the turn, the
  // handshake receipt is the diagnosis — a return that discards it leaves "no ANSWER=42" as the
  // only evidence, which is exactly the shape the operator's unexplained 400 already had.
  mcpSurfaceGate(ctx.report, key, scratch);
  if (turn1 !== "ready") {
    ctx.report.bad(`${key}/tui`, "no ANSWER=42 within 150s");
    tier2Cleanup(key, sess, scratch);
    return;
  }
  ctx.report.ok(`${key}/tui-turn1`);

  await sendPrompt(sess, "Reply with exactly the word SECOND followed by an equals sign and the word DONE.");
  if ((await waitPane(sess, 150, /SECOND=DONE/)) !== "ready") {
    ctx.report.bad(`${key}/tui`, "no SECOND=DONE within 150s (multi-turn)");
    tier2Cleanup(key, sess, scratch);
    return;
  }
  ctx.report.ok(`${key}/tui-turn2`);

  perfGate(ctx.report, ctx.stateDir, key, startMs, 2);
  tier2Cleanup(key, sess, scratch);
}
