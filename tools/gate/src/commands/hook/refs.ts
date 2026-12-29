import { spawnSync } from "node:child_process";
import { commitOf } from "../../lib/push-lane.ts";

export const ZERO_SHA = /^0+$/;

export function git(root: string, args: readonly string[]): { status: number; stdout: Buffer; stderr: string } {
  const proc = spawnSync("git", [...args], { cwd: root, maxBuffer: 1 << 30 });
  return { status: proc.status ?? 1, stdout: proc.stdout ?? Buffer.alloc(0), stderr: proc.stderr?.toString() ?? "" };
}

export function gitText(root: string, args: readonly string[]): string {
  const r = git(root, args);
  if (r.status !== 0) throw new Error(`git ${args.join(" ")} failed: ${r.stderr.trim()}`);
  return r.stdout.toString("utf8").trim();
}

export function gitPaths(root: string, args: readonly string[]): string[] {
  const r = git(root, args);
  if (r.status !== 0) throw new Error(`git ${args.join(" ")} failed: ${r.stderr.trim()}`);
  return r.stdout.toString("utf8").split("\0").filter((p) => p.length > 0);
}

/** One ref a push moves: the LOCAL ref git read the tip from (a ref name, `HEAD`, or a raw sha when the refspec named
 *  one), the tip it points at, and the remote sha it moves from (zero for a new branch). */
export interface PushedRef {
  readonly local: string;
  readonly tip: string;
  /** The ref on the remote this one moves, which an explicit-sha refspec has to name. */
  readonly remoteRef: string;
  readonly remote: string;
  /** Git supplied exactly one update and the canonical push destination. No URL is retained. */
  readonly singleCanonical: boolean;
}

const CANONICAL = /^(?:git@github\.com:|ssh:\/\/git@github\.com(?::22)?\/|https:\/\/github\.com(?::443)?\/)torad-labs\/splice(?:\.git)?\/?$/;

/** Count all updates before dropping deletions or malformed rows: neither can make a batch a single push. Throws when rows came
 *  and none has git's four fields: that is a push the hook cannot read, not one of deletions. */
export function pushedRefs(stdin: string, destination?: string): PushedRef[] {
  const rows = stdin.split("\n").filter((line) => line.trim() !== "");
  const singleCanonical = rows.length === 1 && destination !== undefined && CANONICAL.test(destination);
  const updates = rows.map((line) => line.trim().split(/\s+/)).filter((fields) => fields.length === 4);
  if (rows.length > 0 && updates.length === 0) throw new Error(`git's stdin names ${rows.length} ref update(s) and none has its four fields`);
  return updates
    .map((fields) => ({ local: fields[0] ?? "", tip: fields[1] ?? "", remoteRef: fields[2] ?? "", remote: fields[3] ?? "", singleCanonical }))
    .filter((ref) => !ZERO_SHA.test(ref.tip));
}

export function shellQuote(text: string): string {
  return `'${text.replace(/'/g, `'\\''`)}'`;
}

/** The push that cannot carry an unjudged commit: the sha spelled out, so git has no ref left to re-read. One command
 *  per ref the push moves, each with the sha that ref was judged at. A remote's path and a ref name can hold what a shell reads,
 *  so both are quoted. */
export function explicitPush(remoteName: string, refs: readonly PushedRef[]): string {
  return refs.map((ref) => `git push ${shellQuote(printableRemote(remoteName))} ${shellQuote(`${ref.tip}:${ref.remoteRef || ref.local}`)}`).join(" && ");
}

/** The destination as it may be PRINTED: scheme, host and path. With no remote named, git hands the hook the remote's URL,
 *  and a URL can carry a token in its userinfo; a refusal that quoted it would copy the secret into a terminal, a log and
 *  a chat. Userinfo and query never leave this function. A remote's NAME and a local path pass through as they are. */
export function printableRemote(remote: string): string {
  try {
    const url = new URL(remote);
    if (url.host !== "") return `${url.protocol}//${url.host}${url.pathname}`;
  } catch (err) {
    if (!(err instanceof TypeError)) throw err;
  }
  const scp = /^(?:[^@/\s]+@)?([^:/\s]+):(?!\/\/)(.*)$/.exec(remote);
  return scp ? `${scp[1]}:${scp[2]}` : remote;
}

/** THE MOVED-TIP CHECK. A judgement takes minutes, and the sessions share one checkout: a peer committing meanwhile moves
 *  the very ref this push is about. Measured three times on 2026-10-10: the hook judged
 *  and printed one sha, a peer committed above it in the checkout during the gradle run, and origin took the peer's
 *  commit. The judged sha never existed on the remote, which gave it no push event and no workflow run, and GitHub
 *  reports the pair as ONE push (before from the first, head from the last), which is what hid it.
 *
 *  WHY. Measured: a plain `git push origin <branch>` to a local path and to a file:// URL sends the sha the hook was
 *  handed, so those transports are not the cause. Captured with GIT_TRACE on a real HTTPS push: the hook started at
 *  10:37:44 and `git send-pack --stateless-rpc --helper-status --thin --no-progress <url> --stdin` was spawned by
 *  git-remote-https at 10:45:39, eight minutes later, with the refs fed to it on stdin. So the send starts strictly
 *  after the hook and takes its refspecs as text; a refspec naming a branch is resolved then, and one naming a sha has
 *  nothing left to resolve. (The trace shows when send-pack runs, not the content of its stdin.)
 *
 *  So this guard re-reads EVERY local ref the push names, each against the tip it was judged at, once when a tip's verdict
 *  is ready and again right before the hook returns, and refuses when any moved. Both sides are peeled to their commit,
 *  so a push of an annotated tag by its own object sha compares commit with commit.
 *
 *  WHAT THIS CANNOT CLOSE. A gap of microseconds remains after the last check: git reads the ref again when the push
 *  ends, and a commit landing in that window is sent unjudged. Only the explicit-sha rule closes it, because a sha has
 *  no ref left to re-read: `git push origin $(git rev-parse HEAD):refs/heads/<branch>`, with the sha taken as the push
 *  starts. The refusal prints that command. A sha refspec resolves to itself and passes. */
export function movedRefs(root: string, refs: readonly PushedRef[]): string[] {
  const moved: string[] = [];
  for (const ref of refs) {
    const judged = commitOf(root, ref.tip);
    const now = commitOf(root, ref.local);
    if (judged === undefined || now === undefined) {
      moved.push(`${ref.local} cannot be read, so the tip this push would send cannot be confirmed`);
    } else if (now !== judged) {
      moved.push(`${ref.local} is now ${now.slice(0, 7)}, not the judged ${judged.slice(0, 7)}`);
    }
  }
  return moved;
}

/** The paths the pushed refs change, each ref against the commit it is judged against (judgedBase). Throws when a base or a
 *  diff cannot be read: pre-push refuses rather than judge a scope it cannot name. Renames list both paths, so a moved file's
 *  old module is judged too. */
export function pushedPaths(root: string, refs: readonly { tip: string; remote: string }[]): string[] {
  const paths = new Set<string>();
  for (const ref of refs) {
    const base = judgedBase(root, ref).sha;
    const diff = git(root, ["diff", "--name-only", "--no-renames", "-z", base, ref.tip]);
    if (diff.status !== 0) throw new Error(`git diff ${base} ${ref.tip} failed: ${diff.stderr.trim()}`);
    for (const path of diff.stdout.toString("utf8").split("\0")) if (path !== "") paths.add(path);
  }
  return [...paths].sort();
}

/** The commit a pushed ref is judged against, and why it is that one. */
export interface JudgedBase {
  readonly sha: string;
  readonly why: string;
}

/** The merge base of [a] and [b], or undefined when git cannot say (a sha this checkout does not hold, no origin/main). */
function mergeBase(root: string, a: string, b: string): string | undefined {
  const found = git(root, ["merge-base", a, b]);
  const sha = found.stdout.toString("utf8").trim();
  return found.status === 0 && sha.length > 0 ? sha : undefined;
}

const bases = new Map<string, JudgedBase>();

/**
 * THE COMMIT A PUSH IS JUDGED AGAINST. The scope is the pushed diff, and the diff needs a base. A plain push of new commits is
 * judged against the branch's tip on the remote, as git's stdin names it: the new commits are the change. But a push that rebases
 * or merges the branch onto main moves the remote's tip past commits main already holds, and a diff from the remote's tip would
 * count main's own changes as this push's: on Nov 2 2026 three rebased PR branches each ran the full suite for a catalog line
 * main had merged hours before. Main's commits were judged on main; what is new in the pushed commit is the branch's own content
 * on top of them, which is its diff from its merge base with origin/main. So the base is the merge base with origin/main whenever
 * that commit is not behind the remote's tip, and the remote's tip otherwise. The remote's tip is the tip itself, never its merge
 * base with the pushed sha: a push that is not a fast-forward (an amend, a force-push after dropping a commit) moves from a tip that
 * is not behind the sha, and the diff from that tip names what the dropped commit changed, whose modules were never built without
 * it; the merge base of the two would be the pushed sha, an empty diff, and the push would check nothing. A new branch has only the
 * merge base with origin/main, and so does a remote tip this checkout does not hold. Throws when neither can be read: pre-push
 * refuses rather than judge a scope it cannot name. The answer is kept per push, since the text-before reads ask for it once per
 * changed path.
 */
export function judgedBase(root: string, ref: { readonly tip: string; readonly remote: string }): JudgedBase {
  const key = `${root}\0${ref.tip}\0${ref.remote}`;
  const kept = bases.get(key);
  if (kept !== undefined) return kept;
  const newBranch = ZERO_SHA.test(ref.remote);
  const held = !newBranch && git(root, ["cat-file", "-e", `${ref.remote}^{commit}`]).status === 0;
  const remote = held ? ref.remote : undefined;
  const main = mergeBase(root, "origin/main", ref.tip);
  const short = (sha: string): string => sha.slice(0, 9);
  let base: JudgedBase;
  if (remote === undefined && main === undefined) {
    throw new Error(
      newBranch
        ? `a new branch is judged against its merge base with origin/main, and origin/main cannot be read`
        : `the remote's tip ${short(ref.remote)} is not in this checkout and origin/main cannot be read, so there is nothing to judge ${short(ref.tip)} against`,
    );
  } else if (main === undefined) {
    base = { sha: remote as string, why: `${short(remote as string)}, the branch's tip on the remote (origin/main cannot be read)` };
  } else if (remote === undefined) {
    base = {
      sha: main,
      why: newBranch
        ? `${short(main)}, the merge base with origin/main: the branch is new to the remote`
        : `${short(main)}, the merge base with origin/main: the remote's tip ${short(ref.remote)} is not in this checkout`,
    };
  } else if (remote === main || git(root, ["merge-base", "--is-ancestor", main, remote]).status === 0) {
    base = { sha: remote, why: `${short(remote)}, the branch's tip on the remote` };
  } else {
    base = { sha: main, why: `${short(main)}, the merge base with origin/main: the push puts the branch on commits main already holds, which were judged there` };
  }
  bases.set(key, base);
  return base;
}

/** Bind content comparisons to the same two trees that supplied the paths, never the working tree.
 *  Only ordinary modified files have comparable blobs. A rename remains two separate paths. */
export function changesSince(root: string, base: string) {
  const mergeBase = gitText(root, ["merge-base", base, "HEAD"]);
  const raw = gitPaths(root, ["diff", "--raw", "--no-abbrev", "--no-renames", "-z", mergeBase, "HEAD"]);
  const changes: { path: string; before?: string; after?: string }[] = [];
  for (let i = 0; i < raw.length; i += 2) {
    const path = raw[i + 1];
    if (!path) throw new Error("Incomplete git diff record");
    const blobs = /^:100644 100644 ([0-9a-f]+) ([0-9a-f]+) M$/.exec(raw[i]!);
    changes.push(blobs ? { path, before: blobs[1], after: blobs[2] } : { path });
  }
  return changes.sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
}

/** The paths a branch changes against its merge base with [base]. Throws when git cannot say. */
export function pathsSince(root: string, base: string): string[] {
  return changesSince(root, base).map(({ path }) => path);
}
