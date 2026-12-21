// The sign-in check's report is judged on what the Console showed: the exact sentence for a landed sign-in, and the
// exact word and reason for a refusal or an expiry, with no provider response and no credential in them. These run the
// judge on reports written by hand, in the shape `bun tools/e2e signin --json` writes; no daemon or browser runs.
import { describe, expect, test } from "bun:test";
import { judge, type KindReport } from "../../../.campaign/checks/signin-e2e/lib/report.ts";

const PAGE_CLOSED = "The sign-in page was closed before the sign-in finished.";
const DECLINED = {
  loopback: "token exchange failed (HTTP 400)",
  device: "login was declined.",
  paste: "Claude Code's sign-in ended without signing in an account",
} as const;

function report(kind: string, flow: keyof typeof DECLINED, head: string): KindReport {
  const page = `https://auth.example.test/${head}/authorize`;
  const expired = flow === "device" ? `login for '${head}' expired too many times; try again.` : DECLINED[flow];
  const seen: Record<string, unknown>[] = [
    { console_tab: page, provider_page: page, cli_page: page, ...(flow === "device" ? { card_code: "matched", page_code: "matched" } : {}) },
    { label: null, card: "Signed in", reloaded: false, again_label: "work", again_card: "Signed in as work" },
    { reply: "r", expected_reply: "r", minted: "B", credential: "B", removed: "A", others: [] },
    {
      refused: { word: "Not completed", reason: DECLINED[flow] },
      page_closed: { card: PAGE_CLOSED, cancelled: true },
      expired: { word: "Not completed", reason: expired },
      unnamed: { tab_closed: true, word: "Not completed", reason: "the sign-in could not start" },
    },
  ];
  const names = ["page-opens", "login-completes", "gateway-serves-turn", "failure-says-so"];
  return { kind, flow, head, ok: true, steps: seen.map((s, i) => ({ step: i + 1, name: names[i]!, ok: true, said: "ok", seen: s })) };
}

const KINDS = [["chatgpt-oauth", "loopback", "codex"], ["kimi-oauth", "device", "kimi"], ["client", "paste", "claude"]] as const;

interface Said { word: string; reason: string }
interface Four {
  refused: Said;
  page_closed: { card: string; cancelled: boolean };
  expired: Said;
  unnamed: Said & { tab_closed: boolean };
}

/** A copy of the report with its fourth step edited. */
function withFour(r: KindReport, edit: (four: Four) => void): KindReport {
  const copy = structuredClone(r);
  edit(copy.steps[3]!.seen as unknown as Four);
  return copy;
}

describe("the sign-in report", () => {
  for (const [kind, flow, head] of KINDS) {
    describe(kind, () => {
      const good = report(kind, flow, head);

      test("a landed sign-in, a refusal and an expiry in splice's own words pass", () => {
        expect(() => judge(good)).not.toThrow();
      });

      test("a refusal that repeats the provider's response fails", () => {
        const bad = withFour(good, (f) => { f.refused.reason = `${DECLINED[flow]}: synthetic provider refused authorization`; });
        expect(() => judge(bad)).toThrow();
      });

      test("an expiry the card does not say in splice's words fails", () => {
        const bad = withFour(good, (f) => { f.expired.reason = "explained"; });
        expect(() => judge(bad)).toThrow();
      });

      test("a failure that reads signed in fails", () => {
        const bad = withFour(good, (f) => { f.refused.word = "Signed in"; });
        expect(() => judge(bad)).toThrow();
      });

      test("a cancel the daemon did not take fails", () => {
        const bad = withFour(good, (f) => { f.page_closed.cancelled = false; });
        expect(() => judge(bad)).toThrow();
      });

      test("a card carrying a minted credential fails", () => {
        const bad = withFour(good, (f) => { f.unnamed.reason = `could not start tok-${kind}-first-3-0123abcd`; });
        expect(() => judge(bad)).toThrow();
      });
    });
  }

  test("a login that landed with a label says it, exactly", () => {
    const good = report("grok-oauth", "loopback", "grok");
    good.steps[1]!.seen = { label: "work", card: "Signed in as work", reloaded: false, again_label: null, again_card: "Signed in" };
    expect(() => judge(good)).not.toThrow();
    const loose = structuredClone(good);
    loose.steps[1]!.seen.card = "Signed in as work, and more";
    expect(() => judge(loose)).toThrow();
    const unnamed = structuredClone(good);
    unnamed.steps[1]!.seen.card = "Signed in";
    expect(() => judge(unnamed)).toThrow();
  });

  test("a label-less landing that names one fails", () => {
    const bad = report("grok-oauth", "loopback", "grok");
    bad.steps[1]!.seen.card = "Signed in as primary";
    expect(() => judge(bad)).toThrow();
  });
});
