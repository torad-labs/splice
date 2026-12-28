// Read existing records. --post uses the peer's authenticated, passive progress journal.
// Explicit Rig/CI wake subscriptions, human input and actionable peer messages stay independent.
import { parseArgs } from "node:util";
import { Database } from "bun:sqlite";
import { watch } from "node:fs";
import { homedir } from "node:os";
import { isAbsolute, join } from "node:path";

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

type RigJob = {
  workId: string; lastSeq: number; state: string; updatedAt: number; exitCode?: number; endedAt?: number;
  progress?: { phase?: string; completed?: number; total?: number };
};

function rigFields(job: RigJob) {
  const { phase, completed, total } = job.progress ?? {};
  return { state: job.state, exitCode: job.exitCode,
    phase: typeof phase === "string" && /^[\w.-]{1,80}$/.test(phase) ? phase : undefined,
    completed: Number.isFinite(completed) ? completed : undefined, total: Number.isFinite(total) ? total : undefined };
}

// Rig's CLI watch can register a seat notification automatically. Observe the local database instead.
// Subscribe before re-reading so a job finishing between the status call and the watch is still seen.
async function followRig(initial: RigJob) {
  const { RIG_DAEMON_DIR: daemon, XDG_STATE_HOME: state } = process.env;
  const dir = daemon && isAbsolute(daemon) ? daemon :
    join(state && isAbsolute(state) ? state : join(homedir(), ".local/state"), "rig");
  const db = new Database(join(dir, "rigd.sqlite"), { readonly: true });
  const id = initial.workId;
  let previous = JSON.stringify(rigFields(initial));
  let revision = initial.lastSeq;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let watcher: ReturnType<typeof watch> | undefined;
  try {
    db.exec("PRAGMA query_only=ON; PRAGMA busy_timeout=500");
    // Rig advances sequence and timestamp columns independently of the serialized job.
    const read = db.query<{ record_json: string; last_seq: number; updated_at: number }, [string]>(
      "SELECT record_json,last_seq,updated_at FROM jobs WHERE work_id=?",
    );
    await new Promise<void>((resolve, reject) => {
      function refresh() {
        timer = undefined;
        try {
          const row = read.get(id);
          if (!row) throw new Error("No local job record. Use splice-status rig " + id + " to read the daemon.");
          const job: RigJob = { ...JSON.parse(row.record_json), lastSeq: row.last_seq, updatedAt: row.updated_at };
          if (job.workId !== id || !job.state) throw new Error("Unrecognized local job record");
          const fields = rigFields(job);
          const current = JSON.stringify(fields);
          if (job.lastSeq > revision && (current !== previous || job.endedAt)) {
            record("rig/" + id, job.lastSeq, { ...fields, updatedAt: job.updatedAt });
            previous = current;
            revision = job.lastSeq;
          }
          if (job.endedAt) resolve();
        } catch (error) {
          reject(error);
        }
      }
      watcher = watch(dir, (_, file) => {
        if (file && file !== "rigd.sqlite" && file !== "rigd.sqlite-wal") return;
        timer ??= setTimeout(refresh, 250);
      });
      watcher.on("error", reject);
      refresh();
    });
  } finally {
    watcher?.close();
    clearTimeout(timer);
    db.close();
  }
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
  const data: RigJob = run(["rig", "work", "status", name, "--json"]);
  if (data.workId !== name || !data.state) throw new Error("Unrecognized Rig status");
  record("rig/" + name, data.lastSeq, { ...rigFields(data), updatedAt: data.updatedAt });
  if (values.follow && !data.endedAt) await followRig(data);
} else if (kind === "ci" && words.length === 3 && /^[\w.-]+\/[\w.-]+$/.test(name) && id && /^\d+$/.test(id)) {
  if (ciSnapshot(name, id) !== "completed" && values.follow) {
    run(["gh", "run", "watch", id, "--repo", name], true);
    ciSnapshot(name, id);
  }
} else {
  throw new Error(help);
}
