// signin-e2e judge: the feature's own checks fail when what they are handed is wrong. Each is run as a person runs it,
// with a made-up program in front of the real one on PATH: `bun tools/e2e signin` that writes a report given to it, and
// a `git` that cannot list this tree's files.
import { afterAll, expect, setDefaultTimeout, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PAGE_CLOSED, ROOT } from "./lib/report.ts";

setDefaultTimeout(120_000);

const dirs: string[] = [];
afterAll(() => {
  for (const d of dirs) rmSync(d, { recursive: true, force: true });
});

/** A folder holding [program], a shell script that runs [body]. */
function standIn(program: string, body: string): string {
  const dir = mkdtempSync(join(tmpdir(), "signin-e2e-judge-"));
  dirs.push(dir);
  writeFileSync(join(dir, program), `#!/bin/sh\n${body}\n`);
  chmodSync(join(dir, program), 0o755);
  return dir;
}

function check(file: string, name: string, first: string, env: Record<string, string> = {}): { code: number | null; out: string } {
  const r = spawnSync(process.execPath, ["test", `./.campaign/checks/signin-e2e/${file}`, "-t", name], {
    cwd: ROOT, encoding: "utf8", env: { ...process.env, ...env, PATH: `${first}:${process.env.PATH}` },
  });
  return { code: r.status, out: `${r.stdout}${r.stderr}` };
}

/** The kinds check on a report whose sign-in opened [opened], on a provider whose page is https://id.test/login. */
function kindsCheck(opened: string): { code: number | null; out: string } {
  const failed = { word: "Not completed", reason: "token exchange failed (HTTP 400)" };
  const seen = [
    { console_tab: opened, provider_page: "https://id.test/login", cli_page: opened },
    { label: null, card: "Signed in", reloaded: false, again_label: "work", again_card: "Signed in as work" },
    { reply: "r", expected_reply: "r", minted: "B", credential: "B", removed: "A", others: [] },
    { refused: failed, expired: failed, page_closed: { card: PAGE_CLOSED, cancelled: true }, unnamed: { tab_closed: true, word: "Not completed", reason: "the sign-in could not start" } },
  ];
  const steps = seen.map((s, i) => ({ step: i + 1, name: `step-${i + 1}`, ok: true, said: "ok", seen: s }));
  const report = { ok: true, jar: "made-up.jar", missing: [], kinds: [{ kind: "chatgpt-oauth", flow: "loopback", head: "codex", ok: true, steps }] };
  // the report's file is the last argument
  const dir = standIn("bun", 'for file; do :; done\ncp "$MADE_UP_REPORT" "$file"');
  writeFileSync(join(dir, "report.json"), JSON.stringify(report));
  return check("kinds.test.ts", "chatgpt-oauth signs in", dir, { MADE_UP_REPORT: join(dir, "report.json") });
}

test("a sign-in on the provider's page passes, with the query it adds", () => {
  const r = kindsCheck("https://id.test/login?state=made-up");
  expect(r.code, r.out).toBe(0);
});

test("a sign-in on another page whose address starts the same fails", () => {
  const r = kindsCheck("https://id.test/login-other");
  expect(r.code, r.out).toBe(1);
  expect(r.out).toContain("the tab is on https://id.test/login, not https://id.test/login-other");
});

test("a break is never built on a copy that lost this tree's files", () => {
  const git = standIn("git", `if [ "$1" = ls-files ]; then echo "fatal: made-up list failure" >&2; exit 128; fi\nexec "${Bun.which("git")}" "$@"`);
  // no Java, so a check that goes on past the failed list stops at its build
  const r = check("breaks.test.ts", "chatgpt-oauth", git, { JAVA_HOME: join(git, "no-java") });
  expect(r.code, r.out).toBe(1);
  expect(r.out).toContain("fatal: made-up list failure");
});
