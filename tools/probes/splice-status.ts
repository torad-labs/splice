// Read existing records. --post uses the peer's authenticated, passive progress journal.
// Explicit Rig/CI wake subscriptions, human input and actionable peer messages stay independent.
import { parseArgs } from "node:util";
import { createInterface } from "node:readline";
import { spawn } from "node:child_process";
import { once } from "node:events";

const { positionals: words, values } = parseArgs({
  args: process.argv.slice(2), allowPositionals: true,
  options: { post: { type: "string" }, follow: { type: "boolean" }, help: { type: "boolean" } },
});
const help = `splice-status seat NAME | rig WORK_ID | ci OWNER/REPO RUN_ID
  Read status without starting a turn. For Rig and CI add --post PEER to record a quiet update,
  --follow to track it until completion, or both. Use splice peer send for an immediate request.
  Preserve explicit wake subscriptions for jobs whose completion requires action.`;
if (values.help) {
  console.log(help);
  process.exit(0);
}

function run(command: string[], discard = false) {
  const result = Bun.spawnSync(command, { stdin: "ignore", stdout: discard ? "ignore" : "pipe", stderr: "inherit" });
  if (result.exitCode !== 0) throw new Error(`${command[0]} ${command[1]} exited with ${result.exitCode}`);
  if (discard) return;
  if (!result.stdout) throw new Error("Missing status response");
  return JSON.parse(result.stdout.toString());
}

function record(task: string, revision: number, status: Record<string, unknown>) {
  if (!Number.isSafeInteger(revision) || revision < 0) throw new Error("Missing update sequence");
  console.log(JSON.stringify({ task, revision, ...status }));
  if (values.post) {
    const reply = run(["splice", "peer", "update", "--json", values.post, task, String(revision), JSON.stringify(status)]);
    if (reply?.woke !== false || !["recorded", "duplicate", "superseded"].includes(reply.status)) {
      throw new Error("No passive update receipt. Use splice peer send for an immediate request.");
    }
    console.error(`${task} ${reply.status} at revision ${reply.revision}. No turn started.`);
  }
}

function rigSnapshot(id: string) {
  const data = run(["rig", "work", "status", id, "--json"]);
  if (data.workId !== id || !data.state) throw new Error("Unrecognized Rig status");
  record("rig/" + id, data.lastSeq, { state: data.state, exitCode: data.exitCode, updatedAt: data.updatedAt });
  return data;
}

async function followRig(id: string, after: number) {
  const child = spawn("rig", ["work", "watch", id, "--after", String(after), "--types", "progress,done", "--ndjson"],
    { stdio: ["ignore", "pipe", "inherit"] });
  const exit = once(child, "close");
  let done = false;
  try {
    for await (const line of createInterface({ input: child.stdout, crlfDelay: Infinity })) {
      const event = JSON.parse(line);
      if (event.workId !== id) continue;
      if (event.type === "done") {
        done = true;
        break;
      }
      if (event.type === "progress") {
        const phase = event.data?.phase;
        record("rig/" + id, event.seq, { state: "running", updatedAt: event.at,
          phase: typeof phase === "string" && /^[\w.-]{1,80}$/.test(phase) ? phase : undefined });
      }
    }
  } finally {
    if (child.exitCode === null) child.kill();
    await exit;
  }
  const latest = rigSnapshot(id);
  if (!done && !latest.endedAt) throw new Error("Rig watch disconnected. Resume with --follow.");
}

function ciSnapshot(repo: string, id: string) {
  const data = run(["gh", "run", "view", id, "--repo", repo, "--json", "databaseId,status,conclusion,attempt,updatedAt"]);
  if (String(data.databaseId) !== id || !data.status) throw new Error("Unrecognized CI run");
  // GitHub timestamps have second resolution. Order a completion after in-progress in the same second.
  const order = data.status === "completed" ? 2 : data.status === "in_progress" ? 1 : 0;
  record("ci/" + repo + "/" + id, Date.parse(data.updatedAt) + order, {
    state: data.status, conclusion: data.conclusion, attempt: data.attempt, updatedAt: data.updatedAt,
  });
  return data.status;
}

const [kind, name, id] = words;
if (!name || name.startsWith("-") || values.post === "") throw new Error(help);
if (kind === "seat" && words.length === 2 && !values.follow && !values.post) {
  const result = run(["seatd", "status", name, "--json"]);
  if (!result?.ok || result.result?.seat !== name) throw new Error("Unrecognized seat status");
  const { activity, process: owner } = result.result;
  console.log(JSON.stringify({ seat: name, state: activity?.state, lastOutputAt: activity?.lastOutputAt,
    observedAt: activity?.observedAt, exited: owner?.hasExited, exitCode: owner?.exitCode }));
} else if (kind === "rig" && words.length === 2 && /^w_[a-z0-9]+$/.test(name)) {
  const data = rigSnapshot(name);
  if (values.follow && !data.endedAt) await followRig(name, data.lastSeq);
} else if (kind === "ci" && words.length === 3 && /^[\w.-]+\/[\w.-]+$/.test(name) && id && /^\d+$/.test(id)) {
  if (ciSnapshot(name, id) !== "completed" && values.follow) {
    run(["gh", "run", "watch", id, "--repo", name], true);
    ciSnapshot(name, id);
  }
} else {
  throw new Error(help);
}
