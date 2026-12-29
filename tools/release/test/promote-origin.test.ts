// `release promote` acts on what origin says now. When origin does not answer, or another promotion gets there first, it
// stops: no pull request that describes an old main, and no push to prod that its operator did not confirm.
//
// origin is a real bare repository. git is the real one behind a wrapper that can refuse a command the way a lost
// connection does (exit 128), and gh is a stand-in that writes down what it is asked.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { SHIM_RELATIVE } from "../src/lib/shim.ts";

const REPO = join(import.meta.dir, "..", "..", "..");
const GIT = Bun.which("git")!;
const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});

const IDENTITY = {
  GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null",
  GIT_AUTHOR_NAME: "dev", GIT_AUTHOR_EMAIL: "dev@example.invalid", GIT_COMMITTER_NAME: "dev", GIT_COMMITTER_EMAIL: "dev@example.invalid",
};

function git(cwd: string, ...argv: string[]): string {
  const run = Bun.spawnSync([GIT, ...argv], { cwd, env: { ...process.env, ...IDENTITY }, stdout: "pipe", stderr: "pipe" });
  if (run.exitCode !== 0) throw new Error(`git ${argv.join(" ")} failed: ${run.stderr.toString()}`);
  return run.stdout.toString().trim();
}

/** A checkout whose origin has main at version 1.0.0 with one commit before it. */
function fixture() {
  const dir = mkdtempSync(join(tmpdir(), "promote-origin-"));
  dirs.push(dir);
  const [origin, work, colleague, bin] = ["origin.git", "work", "colleague", "bin"].map((name) => join(dir, name)) as [string, string, string, string];
  git(dir, "init", "-q", "--bare", "-b", "main", origin);
  git(dir, "clone", "-q", origin, work);
  git(work, "symbolic-ref", "HEAD", "refs/heads/main");
  git(work, "commit", "-q", "--allow-empty", "-m", "before");
  const parent = git(work, "rev-parse", "HEAD");
  const release = (cwd: string, version: string): string => {
    mkdirSync(dirname(join(cwd, SHIM_RELATIVE)), { recursive: true });
    writeFileSync(join(cwd, SHIM_RELATIVE), `#!/bin/sh\nSPLICE_GATEWAY_VERSION="${version}"\n`);
    git(cwd, "add", "-A");
    git(cwd, "commit", "-q", "-m", version);
    git(cwd, "push", "-q", "origin", "HEAD:main");
    return git(cwd, "rev-parse", "HEAD");
  };
  const main = release(work, "1.0.0");
  git(work, "fetch", "-q", "origin");
  git(dir, "clone", "-q", origin, colleague);

  mkdirSync(bin);
  const refused = join(dir, "refused");
  const asked = join(dir, "gh.log");
  writeFileSync(join(bin, "git"), `#!/bin/sh
if [ -f "${refused}" ]; then
  while read -r pattern; do
    case "$*" in $pattern) echo "fatal: unable to access origin" >&2; exit 128 ;; esac
  done < "${refused}"
fi
exec "${GIT}" "$@"
`);
  writeFileSync(join(bin, "gh"), `#!/bin/sh\necho "$*" >> "${asked}"\n`);
  for (const tool of ["git", "gh"]) chmodSync(join(bin, tool), 0o755);

  return {
    origin, work, colleague, refused, parent, main, release,
    prod: (): string => git(work, "ls-remote", origin, "refs/heads/prod").split("\t")[0]!,
    gh: (): string => (existsSync(asked) ? readFileSync(asked, "utf8") : ""),
    /** origin stops answering a git command that matches [pattern] */
    refuse: (pattern: string) => writeFileSync(refused, `${pattern}\n`),
    /** `release promote`; [during] is a shell command that runs while it waits for its confirmation */
    promote(during = "") {
      const script =
        `import { promote } from ${JSON.stringify(join(REPO, "tools/release/src/commands/promote.ts"))};\n` +
        `const prompt = () => { Bun.spawnSync(["sh", "-ec", ${JSON.stringify(during)}]); return "1.0.0"; };\n` +
        `process.exit(await promote([], ${JSON.stringify(work)}, { prompt }));`;
      const run = Bun.spawnSync([process.execPath, "-e", script], {
        cwd: work,
        env: { ...process.env, ...IDENTITY, PROMOTE_YES: "", PATH: `${bin}:${process.env.PATH}` },
        stdout: "pipe",
        stderr: "pipe",
      });
      return { code: run.exitCode, output: `${run.stdout.toString()}${run.stderr.toString()}` };
    },
  };
}

describe("a promotion pull request", () => {
  test("is not opened for the main of an earlier fetch when origin cannot be fetched", () => {
    const f = fixture();
    git(f.work, "push", "-q", "origin", `${f.parent}:refs/heads/prod`);
    f.release(f.colleague, "1.1.0");
    f.refuse("fetch*");
    const run = f.promote();
    expect(run.output).toContain("promote: git fetch origin failed, so main may have moved");
    expect(run.output).toContain("fatal: unable to access origin");
    expect(run.code).toBe(1);
    expect(f.gh()).toBe("");
  });

  test("is not opened when origin does not say whether the version is tagged", () => {
    const f = fixture();
    git(f.work, "push", "-q", "origin", `${f.parent}:refs/heads/prod`, `${f.main}:refs/tags/v1.0.0`);
    f.refuse("ls-remote*refs/tags/*");
    const run = f.promote();
    expect(run.output).toContain("promote: origin did not say whether refs/tags/v1.0.0 exists");
    expect(run.code).toBe(1);
    expect(f.gh()).toBe("");
  });
});

describe("the first promotion", () => {
  test("creates prod at the confirmed commit when nothing changed meanwhile", () => {
    const f = fixture();
    const run = f.promote();
    expect(run.output).toContain(`promote: prod created at ${f.main}`);
    expect(run.code).toBe(0);
    expect(f.prod()).toBe(f.main);
  });

  test("does not start when origin does not say whether prod exists", () => {
    const f = fixture();
    git(f.work, "push", "-q", "origin", `${f.parent}:refs/heads/prod`);
    f.refuse("ls-remote*refs/heads/prod");
    const run = f.promote();
    expect(run.output).toContain("promote: origin did not say whether refs/heads/prod exists");
    expect(run.code).toBe(1);
    expect(f.prod()).toBe(f.parent);
  });

  test("does not push a commit it could not compare with origin's main after the confirmation", () => {
    const f = fixture();
    const run = f.promote(`"${GIT}" -C "${f.colleague}" commit -q --allow-empty -m later
      "${GIT}" -C "${f.colleague}" push -q origin HEAD:main
      echo 'fetch*' > "${f.refused}"`);
    expect(run.output).toContain("promote: git fetch origin failed, so main may have moved");
    expect(run.code).toBe(1);
    expect(f.prod()).toBe("");
  });

  test("does not move a prod that another promotion created during the confirmation", () => {
    const f = fixture();
    const run = f.promote(`"${GIT}" -C "${f.colleague}" push -q origin ${f.parent}:refs/heads/prod`);
    expect(run.output).toContain("stale info");
    expect(run.code).toBe(1);
    expect(f.prod()).toBe(f.parent);
  });
});
