import { type Layout } from "../../lib/repo.ts";
import { preparePrePushTree, type PrePushTree, takePrePushTreeNow } from "../../lib/prepush-tree.ts";
import { type Lane, type LaneOutcome, openLane } from "../../lib/push-lane.ts";
import { title } from "../title.ts";
import { judgeIn } from "./pre-push.ts";
import { git, gitText, type PushedRef, pushedRefs, explicitPush, printableRemote, movedRefs } from "./refs.ts";
import { type HookDeps } from "./gradle.ts";
import { errorText } from "./legs.ts";

/** The pre-push judgement of the pushed tip against the worktree. [stdin] is git's ref list:
 *  `<local ref> <local sha> <remote ref> <remote sha>`. */
export async function prePush(lay: Layout, stdin: string, deps: HookDeps = {}, remoteName: string = "origin", destination?: string): Promise<number> {
  const started = performance.now();
  const refs = pushedRefs(stdin, destination);
  // When pushing to a URL directly, Git supplies it twice. Never carry that destination into messages or lane records.
  if (remoteName === destination) remoteName = "<remote>";
  if (refs.length === 0) {
    console.error("pre-push: only deletions; nothing to judge");
    return 0;
  }
  // One update of a branch the remote has queues in the push lane (push-lane.ts), which judges only the newest queued push.
  const only = refs.length === 1 ? refs[0] : undefined;
  const take = (sha: string): PrePushTree | undefined => (deps.tree === undefined ? takePrePushTreeNow(lay.repoRoot, sha) : deps.tree(lay.repoRoot, sha));
  const lane =
    only === undefined ? undefined : openLane(lay.repoRoot, { remoteName, remoteRef: only.remoteRef, tip: only.tip, remote: only.remote }, take, deps.lane);
  let verdict = 1;
  try {
    verdict = await judgeTips(lay, refs, deps, started, remoteName, lane);
    return verdict;
  } finally {
    if (verdict === 0) lane?.passed();
    else lane?.leave();
  }
}

async function judgeTips(lay: Layout, refs: readonly PushedRef[], deps: HookDeps, started: number, remoteName: string, lane: Lane | undefined): Promise<number> {
  // Each distinct tip is judged on its own, as a clean checkout of that commit.
  for (const tip of [...new Set(refs.map((ref) => ref.tip))]) {
    const code = await judgeTip(lay, tip, refs.filter((ref) => ref.tip === tip), refs, deps, started, remoteName, lane);
    if (code !== 0) return code;
  }
  // The last look, right before the hook hands git its verdict: every ref git named, not only the tip just judged. A tip
  // judged first can be passed by a peer's commit while a later tip is still being judged.
  const moved = movedRefs(lay.repoRoot, refs);
  if (moved.length > 0) {
    console.log("PRE-PUSH: FAIL — the branch moved after the gate judged");
    console.error(`pre-push: ✗ the branch moved while the gate judged: ${moved.join("; ")}`);
    console.error(`pre-push: name the sha and git sends exactly what the gate judged: ${explicitPush(remoteName, refs)}`);
    return 1;
  }
  return 0;
}

/** Judges one pushed commit in the pre-push build tree. The shared checkout is never read: its uncommitted edits belong to
 *  other sessions, and a session's half-finished work must not redden another session's push. */
async function judgeTip(
  lay: Layout,
  tip: string,
  refs: readonly PushedRef[],
  pushed: readonly PushedRef[],
  deps: HookDeps,
  started: number,
  remoteName: string,
  lane?: Lane,
): Promise<number> {
  const subject = gitText(lay.repoRoot, ["log", "-1", "--format=%s", tip]);
  console.error(`── pr title (${subject}) ──`);
  if ((await title([subject])) !== 0) {
    console.error("pre-push: ✗ pr title");
    return 1;
  }

  let tree: PrePushTree;
  const waitStarted = performance.now();
  try {
    if (lane === undefined) tree = (deps.tree ?? preparePrePushTree)(lay.repoRoot, tip);
    else {
      const turn = await lane.queue();
      if (turn.kind !== "judge") return laneEnd(lay.repoRoot, turn, tip, refs[0], remoteName);
      tree = turn.tree;
    }
  } catch (error) {
    console.error(`pre-push: ✗ cannot check the pushed commit out: ${errorText(error)}`);
    return 1;
  }
  console.error(`pre-push timing: build tree ${(tree.setupMs / 1000).toFixed(1)} s to move to the sha, ${((performance.now() - waitStarted - tree.setupMs) / 1000).toFixed(1)} s waiting for it`);
  try {
    const code = await judgeIn(lay, tree.path, tip, refs, pushed, deps, started, remoteName);
    // A push in the lane is marked passed before its tree frees, so a push queued beside it waits for git to send this one,
    // rather than take the tree and judge a push the remote would then refuse.
    if (code === 0) lane?.passed();
    return code;
  } finally {
    tree.release();
  }
}

/** The verdict of a push the lane ends before any judgement. Either its commit is on the remote branch already, carried there by a
 *  newer push, or the branch moved past the old value git will send, so the remote would refuse it. Git has nothing it can send
 *  either way, so both exit 1. */
function laneEnd(repoRoot: string, turn: Exclude<LaneOutcome, { kind: "judge" }>, tip: string, ref: PushedRef | undefined, remoteName: string): number {
  const branch = `${printableRemote(remoteName)}/${(ref?.remoteRef ?? "").replace(/^refs\/heads\//, "")}`;
  if (turn.kind === "carried") {
    console.log(`PRE-PUSH: CARRIED — ${tip.slice(0, 9)} is on ${branch} already, inside ${turn.by.slice(0, 9)}, which another queued push sent; nothing is left to send`);
    return 1;
  }
  console.log(`PRE-PUSH: FAIL — ${branch} moved to ${turn.now.slice(0, 9)} while this push waited, so the remote would refuse its old value ${(ref?.remote ?? "").slice(0, 9)}`);
  const onTop = git(repoRoot, ["merge-base", "--is-ancestor", turn.now, tip]).status === 0;
  console.error(
    onTop
      ? `pre-push: push again: ${tip.slice(0, 9)} already holds ${turn.now.slice(0, 9)}, and a new push starts from it`
      : `pre-push: fetch, put ${tip.slice(0, 9)} on top of ${turn.now.slice(0, 9)}, and push again`,
  );
  return 1;
}
