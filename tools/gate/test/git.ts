// git for the gate's test fixtures.

/** Runs git in [cwd] and returns its trimmed output; a failure throws. The caller's GIT_* variables stay out: a suite run
 *  from a hook would otherwise write its commits, config and staged files to the real repository. */
export function git(cwd: string, ...args: string[]): string {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GIT_")));
  const proc = Bun.spawnSync(["git", "-C", cwd, ...args], {
    env: { ...env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1" },
    stdout: "pipe",
    stderr: "pipe",
  });
  if (proc.exitCode !== 0) throw new Error(`git ${args.join(" ")}: ${proc.stderr.toString()}`);
  return proc.stdout.toString().trim();
}
