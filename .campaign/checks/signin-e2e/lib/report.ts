// signin-e2e: the sign-in check's report (`bun tools/e2e signin --json FILE`), run and judged the same way by every
// check of the feature. The kinds come from the code's own registry, read here on their own, so a report that leaves a
// kind out cannot pass by leaving it out.

import { expect } from "bun:test";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

export const ROOT = spawnSync("git", ["rev-parse", "--show-toplevel"], { cwd: import.meta.dir, encoding: "utf8" }).stdout.trim();

/** The sentence the console shows when the provider's page is closed before a sign-in finishes. */
export const PAGE_CLOSED = "The sign-in page was closed before the sign-in finished.";

/** How each kind splice has today signs in. A kind added later may sign in either way. */
export const FLOWS: Record<string, "loopback" | "device" | "paste"> = {
  "chatgpt-oauth": "loopback",
  "grok-oauth": "loopback",
  "kimi-oauth": "device",
  "muse-oauth": "device",
  client: "paste",
};

/** What the Console says when a sign-in is refused, by flow: splice's own authored sentence, never the provider's response
 *  (LoginIo.failed: "only an authored diagnosis crosses into the console"; OAuthLoginFlow never prints the provider's body). */
const REFUSED: Record<"loopback" | "device" | "paste", string> = {
  loopback: "token exchange failed (HTTP 400)",
  device: "login was declined.",
  paste: "Claude Code's sign-in ended without signing in an account",
};

/** The provider stand-in's own refusal and expiry words. They reach splice, and must not reach the Console. */
const PROVIDER_WORDS = ["synthetic provider refused authorization", "The authorization code expired", "access_denied", "expired_token"];

/** The word the Console puts on a sign-in that did not complete. */
const NOT_COMPLETED = "Not completed";

const LOOPBACK = new Set(["127.0.0.1", "localhost", "[::1]", "::1"]);

/** The auth kinds splice signs in: AuthKindRegistry's KNOWN list in AuthKind.kt, each by its wire spelling. */
export function registryKinds(): string[] {
  const text = readFileSync(join(ROOT, "core/src/main/kotlin/splice/core/topology/AuthKind.kt"), "utf8");
  const known = /val KNOWN\s*:\s*List<AuthKind>\s*=\s*listOf\(([\s\S]*?)\)/.exec(text)?.[1] ?? "";
  const kinds = [...known.matchAll(/AuthKind\.(\w+)/g)].map(([, name]) => {
    const wire = new RegExp(`data object ${name}\\s*:\\s*\\w+\\(\\s*"([^"]+)"`).exec(text)?.[1];
    if (!wire) throw new Error(`AuthKind.kt names AuthKind.${name} in KNOWN and no wire kind for it was read`);
    return wire;
  });
  if (kinds.length < Object.keys(FLOWS).length) throw new Error(`read ${kinds.length} kinds from AuthKind.kt: its shape changed`);
  return kinds;
}

export interface Step {
  step: number;
  name: string;
  ok: boolean;
  said: string;
  seen: Record<string, unknown>;
}

export interface KindReport {
  kind: string;
  flow: string;
  head: string;
  ok: boolean;
  steps: Step[];
}

export interface Report {
  ok: boolean;
  jar: string;
  missing: string[];
  kinds: KindReport[];
}

export interface Ran {
  code: number;
  out: string;
  report: Report | null;
}

/** `bun tools/e2e signin <args> --json <file>` from the repository's root, read to its end. */
export function runCheck(args: string[]): Ran {
  const dir = mkdtempSync(join(tmpdir(), "signin-e2e-check-"));
  const file = join(dir, "report.json");
  try {
    const r = spawnSync("bun", ["tools/e2e", "signin", ...args, "--json", file], { cwd: ROOT, encoding: "utf8", maxBuffer: 256 << 20 });
    const out = `${r.stdout ?? ""}${r.stderr ?? ""}`;
    const report = existsSync(file) ? (JSON.parse(readFileSync(file, "utf8")) as Report) : null;
    return { code: r.status ?? -1, out, report };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

const str = (v: unknown): string => (typeof v === "string" ? v : "");
const obj = (v: unknown): Record<string, unknown> => (v && typeof v === "object" ? (v as Record<string, unknown>) : {});

/** The page an address names: its origin and path, without the query a sign-in adds. */
const pageOf = (address: string): string => {
  const { origin, pathname } = new URL(address || "about:blank");
  return `${origin}${pathname}`;
};

/** Every step of one kind passed, and what the report says it saw is what passing means. */
export function judge(k: KindReport): void {
  const at = (n: number, what: string) => `${k.kind}, step ${n}: ${what}`;
  expect(k.steps.map((s) => s.step), `${k.kind}: the report has its four steps`).toEqual([1, 2, 3, 4]);
  for (const s of k.steps) expect(s.ok, at(s.step, `${s.name} failed: ${s.said}`)).toBe(true);
  expect(k.ok, `${k.kind}: the kind passed`).toBe(true);
  if (FLOWS[k.kind]) expect(k.flow, `${k.kind}: signs in by its own flow`).toBe(FLOWS[k.kind]!);
  const [one, two, three, four] = k.steps.map((s) => s.seen);
  // The report holds public text and role names only: no credential the stand-in minted, no code or key of the run.
  expect(JSON.stringify(k), `${k.kind}: the report carries a credential`).not.toMatch(
    /\b(?:tok|ref|muse-key)-[\w-]+-\d+-[0-9a-f]{8}\b|eyJ[\w-]{10,}\.|synthetic-(?:auth|paste)-code|splice-terminal-[0-9a-f]{16}/,
  );

  // 1. The page opens: the tab the press opened is on the provider's own page, and splice login opens the same page.
  const tab = str(one!.console_tab);
  const page = str(one!.provider_page);
  expect(page, at(1, "names the provider's sign-in page")).not.toBe("");
  expect(pageOf(tab), at(1, `the tab is on ${page}, not ${tab}`)).toBe(pageOf(page));
  const tabUrl = new URL(tab);
  expect(tabUrl.protocol, at(1, "the tab is on the provider's https page")).toBe("https:");
  expect(LOOPBACK.has(tabUrl.hostname), at(1, "the tab is on the provider's address, not this machine's")).toBe(false);
  expect(pageOf(str(one!.cli_page)), at(1, "splice login opens the same page")).toBe(pageOf(tab));
  if (k.flow === "device") {
    expect(str(one!.card_code), at(1, "the card shows the code")).not.toBe("");
    expect(str(one!.page_code), at(1, "the page asks for the code the card shows")).toBe(str(one!.card_code));
  }

  // 2. The login completes: the card says so by the login's label, without a reload, and again after a removal.
  // A head's first login carries no label and the card says just "Signed in" (LoginSessions: landed); any other names it.
  const landed = (card: unknown, label: unknown, what: string) => {
    expect(label === null || (typeof label === "string" && label !== ""), at(2, `${what}: the label is a name or none, not "${String(label)}"`)).toBe(true);
    expect(card, at(2, `${what}: the card says exactly that the login landed`)).toBe(label === null ? "Signed in" : `Signed in as ${label}`);
  };
  landed(two!.card, two!.label, "the login");
  expect(two!.reloaded, at(2, "the page was not reloaded")).toBe(false);
  landed(two!.again_card, two!.again_label, "the login that replaced the removed one");

  // 3. The gateway serves a turn on the login just made, with its credential and no other.
  expect(str(three!.reply), at(3, "the turn is answered")).not.toBe("");
  expect(str(three!.reply), at(3, "the answer is the provider's")).toBe(str(three!.expected_reply));
  expect(str(three!.minted), at(3, "names the credential the provider minted for this login")).not.toBe("");
  expect(str(three!.credential), at(3, "the turn carries this login's credential")).toBe(str(three!.minted));
  expect(str(three!.removed), at(3, "names the removed login's credential")).not.toBe("");
  expect(str(three!.credential), at(3, "the turn does not carry the removed login's credential")).not.toBe(str(three!.removed));
  expect(three!.others, at(3, "the turn carries no other credential")).toEqual([]);

  // 4. A failure says so on the card, and a tab that never got a page is closed.
  // A refusal and an expiry each end on the card with the Console's word and splice's own sentence for them, exact, and
  // with nothing of the provider's response or of any credential in them.
  const flow = k.flow as keyof typeof REFUSED;
  const outcome = (name: string, said: Record<string, unknown>, reason: string) => {
    expect(str(said.word), at(4, `${name}: the card's word`)).toBe(NOT_COMPLETED);
    expect(str(said.reason), at(4, `${name}: the card says why, in splice's words`)).toBe(reason);
    for (const theirs of PROVIDER_WORDS) expect(str(said.reason), at(4, `${name}: the card repeats the provider's response`)).not.toContain(theirs);
  };
  expect(REFUSED[flow], `${k.kind}: the check knows what a refusal says on a ${k.flow} sign-in`).toBeDefined();
  outcome("refused", obj(four!.refused), REFUSED[flow]);
  const closed = obj(four!.page_closed);
  expect(str(closed.card), at(4, "the card says the page was closed")).toBe(PAGE_CLOSED);
  expect(closed.cancelled, at(4, "Cancel ended the pending sign-in on the daemon")).toBe(true);
  // Only a device sign-in knows its code expired: it asks for a fresh one, and says so when the fresh ones expire too.
  // A loopback or paste sign-in learns only that the exchange or Claude Code's sign-in did not complete.
  outcome("expired", obj(four!.expired), flow === "device" ? `login for '${k.head}' expired too many times; try again.` : REFUSED[flow]);
  const unnamed = obj(four!.unnamed);
  expect(unnamed.tab_closed, at(4, "the tab of a sign-in that never named a page is closed")).toBe(true);
  expect(str(unnamed.word), at(4, "the card says a sign-in with no page did not land")).not.toMatch(/^Signed in/i);
  expect(str(unnamed.word), at(4, "the card has a word for a sign-in with no page")).not.toBe("");
  expect(str(unnamed.reason), at(4, "the card says why a sign-in with no page ended")).not.toBe("");
  for (const theirs of PROVIDER_WORDS) expect(str(unnamed.reason), at(4, "the card repeats the provider's response")).not.toContain(theirs);
}

/** One kind's run, judged: it exits 0 and its report holds the kind, passed. */
export function judgeRun(kind: string): void {
  const r = runCheck(["--kind", kind]);
  expect(r.report, `no report was written:\n${r.out.slice(-6000)}`).not.toBeNull();
  const k = r.report!.kinds.find((x) => x.kind === kind);
  expect(k, `the report has no ${kind}:\n${r.out.slice(-6000)}`).toBeDefined();
  judge(k!);
  expect(r.code, r.out.slice(-6000)).toBe(0);
}
