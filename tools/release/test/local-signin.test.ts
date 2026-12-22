// Verifies `release local [--jar PATH]` refuses to install when the sign-in check fails,
// prints the refusal naming the sign-in check, and leaves share/bin directories untouched. A check that ran on
// another machine stands in for it only by a report on this very jar that shows every provider passing.
import { afterAll, expect, setDefaultTimeout, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { chmodSync, existsSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readRegistryKinds } from "../../e2e/src/lib/signin-registry.ts";
import { layout } from "../../gate/src/lib/repo.ts";

setDefaultTimeout(30_000);

const { repoRoot } = layout();
const dirs: string[] = [];
afterAll(() => {
  for (const d of dirs) rmSync(d, { recursive: true, force: true });
});
const scratch = (prefix: string) => {
  const d = mkdtempSync(join(tmpdir(), prefix));
  dirs.push(d);
  return d;
};

const JAR = "synthetic jar\n";

/** `release local` on a jar that cannot start, in a home of its own, with [report] beside it when given. */
function install(report?: unknown) {
  const home = scratch("release-local-home-");
  const jar = join(scratch("release-local-jar-"), "app-all.jar");
  writeFileSync(jar, JAR);
  const fakeJava = scratch("release-local-java-");
  writeFileSync(join(fakeJava, "java"), '#!/bin/sh\necho "no daemon in synthetic jar" >&2\nexit 1\n');
  chmodSync(join(fakeJava, "java"), 0o755);
  const file = join(home, "signin.json");
  if (report !== undefined) writeFileSync(file, JSON.stringify(report));

  const share = join(home, ".local/share/splice");
  const bin = join(home, ".local/bin");
  const r = spawnSync("bun", ["tools/release", "local", "--jar", jar, ...(report === undefined ? [] : ["--signin-report", file])], {
    cwd: repoRoot,
    encoding: "utf8",
    env: {
      ...process.env,
      HOME: home,
      PATH: `${fakeJava}:${process.env.PATH ?? ""}`,
      SPLICE_SHARE_DIR: share,
      SPLICE_BIN_DIR: bin,
      SPLICE_NO_JAVA_DOWNLOAD: "1",
    },
  });
  const installed = [share, bin].flatMap((dir) => (existsSync(dir) ? readdirSync(dir) : []));
  return { status: r.status, out: `${r.stdout ?? ""}${r.stderr ?? ""}`, installed };
}

/** The report `bun tools/e2e signin --json` writes when every provider passes on the jar above. */
const passing = () => ({
  ok: true,
  jar: "/elsewhere/app-all.jar",
  jarSha256: createHash("sha256").update(JAR).digest("hex"),
  missing: [] as string[],
  kinds: readRegistryKinds(repoRoot).map((kind) => ({ kind, flow: "loopback", head: kind, ok: true, steps: [] })),
});

test("release local refuses install when the sign-in check fails and installs nothing", () => {
  const { status, out, installed } = install();
  expect(status, out).toBe(1);
  expect(out).toContain("release local: the sign-in check failed; nothing was installed");
  expect(out).toMatch(/^signin: FAIL /m);
  expect(installed).toEqual([]);
});

test("a report that this jar passed goes on to the install without running the check here", () => {
  const { out } = install(passing());
  expect(out).toContain("release local: this jar already passed the sign-in check, so it is not run again");
  expect(out).toContain("splice: checking this machine's prerequisites");
  expect(out).not.toMatch(/^signin: /m);
});

test("a report on another jar, a partial or a failed check installs nothing", () => {
  const one = passing();
  const first = one.kinds[0]!.kind;
  const cases: [unknown, string][] = [
    [{ ...one, jarSha256: "0".repeat(64) }, "it is about another jar"],
    [{ ...one, kinds: one.kinds.slice(1) }, `it shows no passing sign-in for ${first}`],
    [{ ...one, ok: false, kinds: one.kinds.map((k) => (k.kind === first ? { ...k, ok: false } : k)) }, `it shows no passing sign-in for ${first}`],
    [{ ...one, ok: false }, "the check it reports did not pass"],
    ["not a report", "it is about another jar"],
    [null, "it is about another jar"],
  ];
  for (const [report, why] of cases) {
    const { status, out, installed } = install(report);
    expect(status, out).toBe(1);
    expect(out).toContain(`release local: the sign-in report does not cover this jar: ${why}; nothing was installed`);
    expect(installed).toEqual([]);
  }
});
