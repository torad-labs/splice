// The commit a change starts from, and its files. A count of older faults may not rise above what that commit has, so a fault
// one pull request removed cannot come back, and nobody has to lower a stored number that two pull requests would both edit.
const git = (root: string, args: readonly string[], input?: string) =>
  Bun.spawnSync(["git", ...args], { cwd: root, maxBuffer: 1 << 30, ...(input === undefined ? {} : { stdin: Buffer.from(input) }) });

const answer = (root: string, ...args: string[]): string | undefined => {
  const ran = git(root, args);
  return ran.exitCode === 0 ? ran.stdout.toString().trim() : undefined;
};

/** In CI the first parent: main for a pull request's merge, and the push before for main. Elsewhere where the branch left main.
 *  Undefined where there is none: a copy without git, or a repository without main. */
export function baseCommit(root: string): string | undefined {
  if (process.env.GITHUB_ACTIONS !== "true") return answer(root, "merge-base", "HEAD", "origin/main");
  const parent = answer(root, "rev-parse", "--verify", "--quiet", "HEAD^1");
  if (parent === undefined && answer(root, "rev-parse", "--is-shallow-repository") === "true") {
    throw new Error("The commit this change starts from was not fetched. Check out with fetch-depth: 2.");
  }
  return parent;
}

export function filesAt(root: string, commit: string): string[] {
  const ran = git(root, ["ls-tree", "-r", "--name-only", "-z", commit]);
  if (ran.exitCode !== 0) throw new Error(`git ls-tree ${commit}: ${ran.stderr.toString()}`);
  return ran.stdout.toString().split("\0").filter((file) => file !== "");
}

/** The text of each of [files] that [commit] has. */
export function readAt(root: string, commit: string, files: readonly string[]): Map<string, string> {
  const ran = git(root, ["cat-file", "--batch"], files.map((file) => `${commit}:${file}\n`).join(""));
  if (ran.exitCode !== 0) throw new Error(`git cat-file ${commit}: ${ran.stderr.toString()}`);
  const texts = new Map<string, string>();
  let at = 0;
  for (const file of files) {
    const end = ran.stdout.indexOf(10, at);
    const head = ran.stdout.subarray(at, end).toString();
    at = end + 1;
    if (head.endsWith(" missing")) continue;
    const size = Number(head.slice(head.lastIndexOf(" ") + 1));
    texts.set(file, ran.stdout.subarray(at, at + size).toString());
    at += size + 1;
  }
  return texts;
}

/** [stored] lowered, for each file the change starts from, to what [count] finds in it there. */
export function loweredToBase(root: string, stored: ReadonlyMap<string, number>, count: (file: string, text: string) => number): Map<string, number> {
  const commit = baseCommit(root);
  const before = commit === undefined ? new Map<string, string>() : readAt(root, commit, [...stored.keys()]);
  return new Map([...stored].map(([file, most]) => {
    const text = before.get(file);
    return [file, text === undefined ? most : Math.min(most, count(file, text))];
  }));
}
