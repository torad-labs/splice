import type { JourneyCase } from "./journeys.ts";
import type { Plan, Worker } from "./plan.ts";

// Run 51884872834: 759 s of private user managers. Each scenario starts a fresh
// manager, but keep the two halves of each sign-in and the entire host matrix together.
function supervisor(id: string): string {
  if (id === "H4a.stale" || id === "H4a.queued") return "replacement";
  if (id.startsWith("H4a")) return "handover";
  if (id.startsWith("H4b.reject")) return "services";
  if (id.startsWith("H4b.manual")) return "manual";
  if (id.startsWith("H4b")) return id.endsWith(".nonsocket") ? "self-bound" : "sockets";
  if (id.startsWith("H6a")) return "continuity";
  return "services";
}

function lane(row: JourneyCase, accounts: string[]): [string, string] {
  if (row.isolation === "linux-systemd") return [supervisor(row.id), "e2eFullMatrix"];
  if (row.isolation === "browser") {
    if (row.id === "M1") return ["services", "modClientJourney"];
    return ["signin-" + accounts.indexOf(row.seed) % 2, "accountJourneys"];
  }
  if (row.id === "H1a") return ["install", "envE2eMatrix"];
  if (row.id === "H1a.recut" || row.id.startsWith("H5a")) return ["fresh", "envE2eMatrix"];
  if (row.platform === "linux" && (row.id === "H2a" || row.id === "H3a")) return ["transitions", "e2eFullMatrix"];
  if (row.platform === "darwin" && (row.id === "H2a" || row.id.startsWith("macos."))) {
    return ["host", "e2eFullMatrix"];
  }
  return ["matrix", "e2eFullMatrix"];
}

// Pull requests and main. A release keeps the single worker per OS that runs on its accepted package.
export function splitJourneys(plan: Plan): void {
  for (const id of ["packaged", "macos"]) {
    const original = plan.workers.find(w => w.id === id)!;
    const groups = new Map<string, Worker>();
    const accounts = [...new Set(original.cases!.filter(c => c.isolation === "browser").map(c => c.seed))];
    for (const row of original.cases!) {
      const [name, leg] = lane(row, accounts);
      const worker = groups.get(name) ?? { id: id + "-" + name, tasks: [], direct: [], cases: [] } as Worker;
      const key = id === "macos" ? "direct" : "tasks";
      const task = id === "macos" ? leg : ":" + leg;
      if (!original[key].includes(task)) throw new Error("Unowned journey " + row.id);
      if (!worker[key].includes(task)) worker[key].push(task);
      worker.cases!.push(row);
      groups.set(name, worker);
    }
    const shards = [...groups.values()];
    original.tasks = original.tasks.filter(task => !shards.some(w => w.tasks.includes(task)));
    original.direct = original.direct.filter(task => !shards.some(w => w.direct.includes(task)));
    original.cases = [];
    plan.workers.push(...shards);
  }
}

// Assign the remaining fixture tests (and any new files) to one shard too.
export function shardCommand(worker: Worker, leg: string, command: readonly string[]): string[] {
  const mac = worker.id.startsWith("macos");
  const args = mac ? command.filter(arg => !arg.endsWith("/systemd-supervisor-e2e.test.ts")) : [...command];
  if (worker.id === "macos" || worker.id === "packaged") return args;
  const belongs = (arg: string) => {
    if (leg === "envE2eMatrix") return arg.endsWith("/fresh-user-e2e.test.ts") ? "fresh" : "install";
    if (arg.endsWith("/systemd-supervisor-e2e.test.ts")) return "systemd";
    if (mac && arg.endsWith("/macos-host-conventions.test.ts")) return "host";
    return "matrix";
  };
  const shard = worker.cases!.some(c => c.isolation === "linux-systemd") ? "systemd" : worker.id.split("-")[1];
  const selected = args.filter(arg => !arg.endsWith(".test.ts") || belongs(arg) === shard ||
    (shard === "transitions" && arg.endsWith("/convention-matrix.test.ts")) ||
    (shard === "fresh" && arg.endsWith("/env-e2e.test.ts")));
  if (!selected.some(arg => arg.endsWith(".test.ts"))) throw new Error("Empty shard " + worker.id);
  return selected;
}

export function macMatrix(lanes: string[], workers: Worker[]) {
  const ids = workers.map(w => w.id).filter(id => id.startsWith("macos-"));
  const include = lanes.map(lane => ({
    lane, worker: lane !== "portable" && ids.includes("macos-host") ? "macos-host" : "macos",
    // Keep the source-jar proof on a release and when no split worker covers it.
    convention: !ids.includes("macos-matrix") && (lane !== "portable" || !lanes.includes("packaged")),
  }));
  for (const worker of ids) {
    if (!include.some(entry => entry.worker === worker)) include.push({ lane: worker, worker, convention: false });
  }
  return { include };
}
