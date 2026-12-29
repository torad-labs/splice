// What `gate batch` asks of GitHub, through `gh`. A trial is a temporary draft pull request, so it gets exactly the checks
// every pull request gets, and GitHub holds all of the batch's state: the pull requests in it, its verdict, what has landed.
import { createHash } from "node:crypto";

const REPO = "torad-labs/splice";
const PASSED = new Set(["success", "skipped", "neutral"]);
const ALL = "batch/all-", TRY = "batch/try-";

export interface Member {
  readonly number: number;
  readonly sha: string;
}

/** Pull requests on one commit of main, and the temporary pull request that tests them together. */
export interface Trial {
  readonly number: number;
  readonly sha: string;
  readonly base: string;
  readonly members: readonly Member[];
}

export type Verdict = { readonly kind: "passed" } | { readonly kind: "outdated" } | { readonly kind: "failed"; readonly jobs: readonly string[] };

interface Run { id: number; name: string; status: string; conclusion: string | null; run_attempt: number }
interface Pull { number: number; body: string; head: { sha: string }; mergeable?: boolean | null; merged_at: string | null }

class Refused extends Error {}

async function gh(args: readonly string[], body?: unknown): Promise<string> {
  const proc = Bun.spawn(["gh", "api", ...args, ...(body === undefined ? [] : ["--input", "-"])], {
    stdin: body === undefined ? "ignore" : new Blob([JSON.stringify(body)]), stdout: "pipe", stderr: "pipe",
  });
  const [out, err, status] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text(), proc.exited]);
  if (status !== 0) throw new Refused(`gh api ${args.join(" ").slice(0, 160)}: ${err.trim() || out.trim()}`);
  return out;
}

const call = async <T>(method: string, path: string, body?: unknown): Promise<T> => {
  const out = await gh(["-X", method, `repos/${REPO}/${path}`], body);
  return (out === "" ? undefined : JSON.parse(out)) as T;
};

/** Whether [work] went through; false when GitHub refused it with [status]. */
async function unless(status: number, work: Promise<unknown>): Promise<boolean> {
  try {
    await work;
    return true;
  } catch (error) {
    if (error instanceof Refused && error.message.includes(`HTTP ${status}`)) return false;
    throw error;
  }
}

const OPEN = `query($endCursor: String) { viewer { login } repository(owner: "torad-labs", name: "splice") {
  pullRequests(states: OPEN, baseRefName: "main", first: 100, after: $endCursor) { pageInfo { hasNextPage endCursor } nodes {
    number body isDraft isCrossRepository mergeStateStatus headRefName headRefOid author { login }
    commits(last: 1) { nodes { commit { statusCheckRollup { state } status { context(name: "batch") { state } } } } } } } } }`;

interface OpenPull {
  number: number; body: string; isDraft: boolean; isCrossRepository: boolean; mergeStateStatus: string;
  headRefName: string; headRefOid: string; author: { login: string } | null;
  commits: { nodes: { commit: { statusCheckRollup: { state: string } | null; status: { context: { state: string } | null } | null } }[] };
}

/** The open pull requests that can land now, lowest number first, and the batches that are not finished. A pull request joins
 *  when its session has put a passed `batch` check on the commit, as merge.sh does: green alone is not a yes, and a new push has
 *  no such check. Only this account's own branches count. */
export async function look(): Promise<{ ready: Member[]; unfinished: Trial[] }> {
  const pages = JSON.parse(await gh(["graphql", "--paginate", "--slurp", "-f", `query=${OPEN}`])) as {
    data: { viewer: { login: string }; repository: { pullRequests: { nodes: OpenPull[] } } };
  }[];
  const me = pages[0]!.data.viewer.login;
  const mine = pages.flatMap((page) => page.data.repository.pullRequests.nodes)
    .filter((pull) => !pull.isCrossRepository && pull.author?.login === me);
  const named = mine
    .filter((pull) => !pull.isDraft && !["BLOCKED", "DIRTY"].includes(pull.mergeStateStatus) &&
      pull.commits.nodes[0]?.commit.status?.context?.state === "SUCCESS" && pull.commits.nodes[0].commit.statusCheckRollup?.state === "SUCCESS")
    .map((pull) => ({ number: pull.number, sha: pull.headRefOid }))
    .sort((a, b) => a.number - b.number);
  // Named before its checks started, a commit has nothing but the `batch` check, and that alone counts as all passed.
  const gates = await Promise.all(named.map((member) =>
    call<{ check_runs: { conclusion: string | null }[] }>("GET", `commits/${member.sha}/check-runs?check_name=gate`)));
  const ready = named.filter((_, i) => gates[i]!.check_runs.some((run) => run.conclusion === "success"));
  const unfinished = mine.filter((pull) => pull.headRefName.startsWith(ALL))
    .map((pull) => trialOf(pull.number, pull.headRefOid, pull.body));
  return { ready, unfinished };
}

export const mainSha = async (): Promise<string> =>
  (await call<{ object: { sha: string } }>("GET", "git/ref/heads/main")).object.sha;

const trialOf = (number: number, sha: string, body: string): Trial => {
  const held = JSON.parse(/<!-- batch (.*) -->/.exec(body)![1]!) as Pick<Trial, "base" | "members">;
  return { number, sha, ...held };
};

/** The branch the parts of [batch] are tested against. */
const baseOf = (batch: Trial): string => `batch-base/${batch.number}`;

/** Points [branch] at [sha], wherever it was: an earlier run may have stopped after making it. */
async function branchAt(branch: string, sha: string): Promise<void> {
  if (await unless(422, call("POST", "git/refs", { ref: `refs/heads/${branch}`, sha }))) return;
  await call("PATCH", `git/refs/heads/${branch}`, { sha, force: true });
}

/** The trial of [members] on [base], opened unless it already exists. Its branch is named after what it holds, so a run that
 *  starts again finds the trials, and the verdicts, of the run before it. A batch is tested against main and leaves out what
 *  conflicts. A part of batch [of] is tested against the commit that batch started from, so nothing else changes between the
 *  parts. Undefined: a batch with nothing left in it, or a part that does not merge. */
export async function openTrial(base: string, members: readonly Member[], of?: Trial): Promise<Trial | undefined> {
  const key = createHash("sha256").update([base, ...members.map((m) => m.sha)].join("\n")).digest("hex").slice(0, 16);
  const branch = `${of ? TRY : ALL}${key}`;
  const [known] = await call<Pull[]>("GET", `pulls?state=all&head=torad-labs:${branch}`);
  if (known) return trialOf(known.number, known.head.sha, known.body);

  await branchAt(branch, base);
  const held: Member[] = [];
  for (const member of members) {
    const merged = await unless(409, call("POST", "merges", { base: branch, head: member.sha, commit_message: `chore(batch): add #${member.number}` }));
    if (merged) held.push(member);
    else if (of) return undefined;
    else console.log(`#${member.number} is left out: it conflicts with main or with a pull request before it in this batch.`);
  }
  if (held.length === 0) return undefined;
  const target = of ? baseOf(of) : "main";
  if (of) await branchAt(target, base);
  const pull = await call<Pull>("POST", "pulls", {
    title: `chore(batch): test ${held.length} pull request${held.length === 1 ? "" : "s"} together`, head: branch, base: target, draft: true,
    body: `Temporary. \`gate batch\` opened this to run the checks once on these pull requests together, on main at ${base.slice(0, 10)}. ` +
      `It closes this itself; it is never merged.\n\n${held.map((m) => `- #${m.number}`).join("\n")}\n\n` +
      `<!-- batch ${JSON.stringify({ base, members: held })} -->`,
  });
  return trialOf(pull.number, pull.head.sha, pull.body);
}

/** Closes the temporary pull request and deletes its branch, and the branch its parts were tested against. */
export async function closeTrial(trial: Trial): Promise<void> {
  const { head } = await call<{ head: { ref: string } }>("PATCH", `pulls/${trial.number}`, { state: "closed" });
  for (const branch of [head.ref, baseOf(trial)]) await unless(422, call("DELETE", `git/refs/heads/${branch}`));
}

export const link = (trial: Trial): string => `https://github.com/${REPO}/pull/${trial.number}`;

async function failedJobs(run: Run): Promise<string[]> {
  const { jobs } = await call<{ jobs: { name: string; conclusion: string | null }[] }>("GET", `actions/runs/${run.id}/jobs?per_page=100`);
  return jobs.filter((job) => !PASSED.has(job.conclusion ?? "")).map((job) => job.name);
}

/** Waits for every check of [trial]. A failure is run once more first, so one flaky test does not cost a pull request its place. */
export async function verdictOf(trial: Trial, wait: () => Promise<void>): Promise<Verdict> {
  for (;; await wait()) {
    const { workflow_runs: runs } = await call<{ workflow_runs: Run[] }>("GET", `actions/runs?head_sha=${trial.sha}&per_page=100`);
    if (!runs.some((run) => run.name === "ci")) {
      // GitHub starts no checks for a pull request that conflicts: main moved between the build and the opening.
      if ((await call<Pull>("GET", `pulls/${trial.number}`)).mergeable === false) return { kind: "outdated" };
      continue;
    }
    if (runs.some((run) => run.status !== "completed")) continue;
    const failed = runs.filter((run) => !PASSED.has(run.conclusion ?? ""));
    if (failed.length === 0) return { kind: "passed" };
    const again = failed.filter((run) => run.run_attempt === 1);
    if (again.length === 0) return { kind: "failed", jobs: (await Promise.all(failed.map(failedJobs))).flat() };
    for (const run of again) await call("POST", `actions/runs/${run.id}/rerun-failed-jobs`);
  }
}

/** The jobs that failed in main's newest finished run; none when it passed. */
export async function mainFailures(): Promise<string[]> {
  const { workflow_runs: runs } = await call<{ workflow_runs: Run[] }>("GET", "actions/workflows/ci.yml/runs?branch=main&event=push&status=completed&per_page=30");
  const last = runs.find((run) => run.conclusion === "success" || run.conclusion === "failure");
  return last?.conclusion === "failure" ? failedJobs(last) : [];
}

export const isMerged = async (member: Member): Promise<boolean> =>
  (await call<Pull>("GET", `pulls/${member.number}`)).merged_at !== null;

/** Puts a failed `batch` check on the commit, which keeps the pull request out until a commit of it is named again. */
export const refuse = (member: Member, trial: Trial, description: string): Promise<unknown> =>
  call("POST", `statuses/${member.sha}`, { state: "failure", context: "batch", description, target_url: link(trial) });

export async function wasTold(member: Member, description: string): Promise<boolean> {
  const { statuses } = await call<{ statuses: { context: string; description: string }[] }>("GET", `commits/${member.sha}/status`);
  return statuses.some((status) => status.context === "batch" && status.description === description);
}

export const comment = (member: Member, body: string): Promise<unknown> => call("POST", `issues/${member.number}/comments`, { body });
