import { recordHandledError } from "../../../../gate/src/lib/handled-error.ts";

/** The exit status for a harness failure — a fact about the RUN, never a verdict about a head.
 *  Same vocabulary as `e2e oracle` and `e2e code-mode`. */
export const HARNESS_EXIT = 2;

/** A harness-FATAL: the shell's `exit 1` after a FATAL line, carried as a throw so no arm has to
 *  invent a return path for it. `probe_bearer`'s FATAL could not `exit` from inside a command
 *  substitution's subshell (DR-49a); a throw has no subshell to die in. */
export class FatalError extends Error {}

// ── the run report ───────────────────────────────────────────────────────────
export const note = (line: string): void => {
  process.stderr.write(`${line}\n`);
};

export class Report {
  readonly pass: string[] = [];
  readonly fail: string[] = [];
  readonly skip: string[] = [];

  ok(what: string): void {
    this.pass.push(what);
    note(`  ✓ ${what}`);
  }

  bad(what: string, why: string): void {
    this.fail.push(`${what}: ${why}`);
    note(`  ✗ ${what} — ${why}`);
  }

  // ⊘ not ✓ or -: a skip used to look like a quiet pass in a long log, which is how
  // muse was skipped all campaign. The word SKIP is in the live line, not only the summary.
  skipped(what: string, why: string): void {
    this.skip.push(`${what}: ${why}`);
    note(`  ⊘ SKIP ${what} — ${why}`);
  }

  summarize(): number {
    note("");
    note("── e2e summary ──");
    note(`  pass: ${this.pass.length}  fail: ${this.fail.length}  skip: ${this.skip.length}`);
    if (this.skip.length !== 0) note(`  ⚠ ${this.skip.length} skipped — a skip is not a pass`);
    for (const s of this.skip) note(`  SKIP ${s}`);
    for (const f of this.fail) note(`  FAIL ${f}`);
    return this.fail.length === 0 ? 0 : 1;
  }
}

// ── HTTP, with the credential off argv ───────────────────────────────────────
// Credentials never ride on argv. Every argument of a running process is world-readable through
// /proc/<pid>/cmdline, so `ps -ef` during a probe exposed the daemon management key, and on a
// client-auth head the caller's own vendor token. The shell fed curl a config file on STDIN for
// exactly that reason (review 2026-08-28, PR 99, comment 31); in-process fetch has no argv and no
// config file at all, which is the same property bought more cheaply. The ONE child that still
// needs the bearer — stream_probe.ts — receives it through the environment, never as a flag.
interface Fetched {
  status: number;
  body: string;
}

export async function authed(bearer: string, url: string, timeoutMs: number, init: RequestInit = {}): Promise<Fetched> {
  const res = await fetch(url, {
    ...init,
    headers: { ...(init.headers as Record<string, string> | undefined), Authorization: `Bearer ${bearer}` },
    signal: AbortSignal.timeout(timeoutMs),
  });
  return { status: res.status, body: await res.text() };
}

export async function reachable(url: string, timeoutMs: number): Promise<boolean> {
  try {
    const res = await fetch(url, { signal: AbortSignal.timeout(timeoutMs), redirect: "error" });
    if (!res.ok) return false;
    const health: unknown = await res.json();
    return !!health && typeof health === "object" && "version" in health &&
      typeof health.version === "string" && health.version.length > 0;
  } catch (err) {
    recordHandledError("e2e.heads.reachable", err);
    return false;
  }
}

export const sleep = (ms: number): Promise<void> => new Promise((r) => setTimeout(r, ms));

// ── discovery ────────────────────────────────────────────────────────────────
export interface Head {
  key: string;
  label: string;
  port: string;
  healthy: string;
  authKind: string;
}

export interface Context {
  root: string;
  stateDir: string;
  control: string;
  mgmt: string;
  clientToken: string | undefined;
  receipts: string;
  report: Report;
}
