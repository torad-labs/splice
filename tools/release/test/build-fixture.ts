// A checkout with an origin of its own, for the verbs that build in a throwaway worktree (`release beta`, `release hub`).
// Its gate and its own release CLI are stand-ins that run the scripts a test gives, inside that worktree; git is real.
import { chmodSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";

const REPO = join(import.meta.dir, "..", "..", "..");
const GIT = Bun.which("git")!;
export const VERSION = "1.0.0-beta.1";
const HUB = { "splice-mcp-holder": "the qualified holder\n", "splice-mcp-front": "the qualified front\n" };

const dirs: string[] = [];
/** Removes every checkout, and [more]. Call it from afterAll. */
export function removeCheckouts(more: readonly string[] = []): void {
  for (const dir of [...dirs, ...more]) rmSync(dir, { recursive: true, force: true });
}

const IDENTITY = {
  GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null",
  GIT_AUTHOR_NAME: "dev", GIT_AUTHOR_EMAIL: "dev@example.invalid", GIT_COMMITTER_NAME: "dev", GIT_COMMITTER_EMAIL: "dev@example.invalid",
};

export function checkout(scripts: { gate: string; release?: string }) {
  const dir = mkdtempSync(join(tmpdir(), "release-build-"));
  dirs.push(dir);
  const [origin, root, bin] = [join(dir, "origin.git"), join(dir, "repo"), join(dir, "bin")];
  const git = (...argv: string[]): string => {
    const run = Bun.spawnSync([GIT, ...argv], { cwd: root, env: { ...process.env, ...IDENTITY }, stdout: "pipe", stderr: "pipe" });
    if (run.exitCode !== 0) throw new Error(`git ${argv.join(" ")} failed: ${run.stderr.toString()}`);
    return run.stdout.toString().trim();
  };
  const files: Record<string, string> = {
    "package.json": `{\n  "version": "${VERSION}",\n  "private": true\n}\n`,
    "app/src/main/dist/bin/splice-launch": `#!/bin/sh\nSPLICE_GATEWAY_VERSION="${VERSION}"\nSPLICE_SHIM_VERSION="shim-1"\n`,
    "core/src/main/kotlin/splice/core/Versions.kt": `public const val GATEWAY_VERSION: String = "${VERSION}"\n`,
    "CHANGELOG.md": `# Changelog\n\n## splice v${VERSION}: a beta - Dec 1, 2026\n\nWhat changed.\n`,
    "docs/PROVENANCE.md": "# Provenance\n",
    "install.sh": "true\n",
    "tools/release/mcp-hub.sha256": Object.entries(HUB).map(([name, body]) => `${createHash("sha256").update(body).digest("hex")}  ${name}\n`).join(""),
    "tools/gate/index.ts": scripts.gate,
    "tools/release/index.ts": scripts.release ?? "",
  };
  mkdirSync(root);
  mkdirSync(bin);
  git("init", "-q", "--bare", "-b", "main", origin);
  git("init", "-q", "-b", "main", ".");
  git("remote", "add", "origin", origin);
  for (const [path, body] of Object.entries(files)) {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), body);
  }
  /** A commit on origin's main, and its id. */
  const commit = (message: string): string => {
    git("add", "-A");
    git("commit", "-q", "--allow-empty", "-m", message);
    git("push", "-q", "origin", "HEAD:main");
    return git("rev-parse", "HEAD");
  };
  const first = commit("first");

  const kept = join(dir, "artifacts/mcp-hub");
  const refused = join(dir, "refused");
  const tool = (name: string, body: string): void => {
    writeFileSync(join(bin, name), `#!/bin/sh\n${body}\n`);
    chmodSync(join(bin, name), 0o755);
  };
  // A git whose origin can stop answering, and a bun that finds nothing to install.
  tool("git", `if [ -f "${refused}" ]; then
  while read -r pattern; do
    case "$*" in $pattern) echo "fatal: unable to access origin" >&2; exit 128 ;; esac
  done < "${refused}"
fi
exec "${GIT}" "$@"`);
  tool("bun", `[ "$1" != install ] || exit 0\nexec "${process.execPath}" "$@"`);

  return {
    dir, origin, root, kept, first, git, commit,
    /** the qualified pair, where an earlier `release hub` left it */
    keepHub(): void {
      mkdirSync(join(kept, "qualified"), { recursive: true });
      for (const [name, body] of Object.entries(HUB)) writeFileSync(join(kept, "qualified", name), body);
    },
    /** origin stops answering a git command that matches [pattern] */
    refuse: (pattern: string): void => writeFileSync(refused, `${pattern}\n`),
    /** `release <verb> <argument>` in this checkout. splice.torad.ai is [site], when a test runs one. */
    start(verb: "beta" | "hub", argument: string, env: Record<string, string> = {}, site = "http://127.0.0.1:1") {
      const script =
        `import { ${verb} } from ${JSON.stringify(join(REPO, `tools/release/src/commands/${verb}.ts`))};\n` +
        `const real = globalThis.fetch;\n` +
        `globalThis.fetch = (url, init) => real(String(url).replace("https://splice.torad.ai", ${JSON.stringify(site)}), init);\n` +
        `process.exit(await ${verb}([${JSON.stringify(argument)}], ${JSON.stringify(root)}));`;
      return Bun.spawn([process.execPath, "-e", script], {
        cwd: root,
        env: { ...process.env, ...IDENTITY, PATH: `${bin}:${process.env.PATH}`, ...env },
        stdin: "ignore",
        stdout: "pipe",
        stderr: "pipe",
      });
    },
  };
}

export async function ended(run: ReturnType<ReturnType<typeof checkout>["start"]>) {
  const [stdout, stderr, code] = await Promise.all([run.stdout.text(), run.stderr.text(), run.exited]);
  return { code, output: `${stdout}${stderr}` };
}
