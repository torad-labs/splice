// Only this local command joins names to measured receipts. Never add gateway and planner counts.
import { Database } from "bun:sqlite";
import { homedir } from "node:os";
import { join } from "node:path";
import { conversations, initiators, type Observation } from "./agy-initiators";

const args = process.argv.slice(2);
const hours = Number(args.find(arg => !["--table", "--json"].includes(arg)) ?? "5");
if (!(hours > 0 && Number.isFinite(hours))) throw new Error("Usage: agy-usage [positive hours] [--table|--json]");
const home = homedir();
const root = join(home, ".gemini/antigravity-cli");
const chats = conversations(root);
const db = new Database(join(home, ".local/state/splice-agy-observer/measures.sqlite"), { readonly: true });
const now = Date.now() / 1000;
const since = now - hours * 3600;
const records = db.query<{ summary: string }, [number, number]>(
  "SELECT summary FROM observations WHERE json_extract(summary, '$.at') BETWEEN ? AND ? ORDER BY id",
).all(since, now);
db.close();
const unique = new Map<string, Observation>();
for (const { summary } of records) {
  const row = JSON.parse(summary) as Observation;
  unique.set(JSON.stringify([row.chat, row.step, row.at, row.model, row.fresh]), row);
}
const rows = [...unique.values()];
const senders = await initiators(root, chats, rows);

function counters() {
  return { calls: 0, fresh: 0, cached: 0, missingReads: 0, output: 0, missingOutput: 0, zeroDrops: 0, partialDrops: 0 };
}
function add(bucket: ReturnType<typeof counters>, row: Observation) {
  bucket.calls++;
  bucket.fresh += row.fresh;
  if (row.cached === undefined) bucket.missingReads++;
  else bucket.cached += row.cached;
  if (row.output === undefined) bucket.missingOutput++;
  else bucket.output += row.output;
  if (row.drop === "zero") bucket.zeroDrops++;
  if (row.drop === "partial") bucket.partialDrops++;
}
const total = counters();
const groups = new Map<string, ReturnType<typeof counters> & { workspace: string; origin: string }>();
const sources = new Map<string, ReturnType<typeof counters> & { name: string; kind: string; session: string }>();
for (const row of rows) {
  const workspace = chats.get(row.chat)?.workspace || "unknown";
  const origin = row.origin ?? "unknown";
  const groupId = JSON.stringify([workspace, origin]);
  const group = groups.get(groupId) ?? { workspace, origin, ...counters() };
  const sender = senders.get(row) ?? { kind: origin, name: "unattributed", session: "unknown" };
  const sourceId = JSON.stringify([sender.kind, sender.session, sender.session === "unknown" ? sender.name : null,
    sender.kind === "rig" ? sender.name : null]);
  const name = ["explicit", "sdk"].includes(sender.kind) && sender.session !== "unknown" ? workspace : sender.name;
  const source = sources.get(sourceId) ?? { ...sender, name, ...counters() };
  add(total, row);
  add(group, row);
  add(source, row);
  groups.set(groupId, group);
  sources.set(sourceId, source);
}
const byFresh = (a: { fresh: number }, b: { fresh: number }) => b.fresh - a.fresh;
const byInitiator = [...sources.values()].sort(byFresh).map(source => ({
  ...source, session: source.session.slice(0, 12),
  freshPercent: total.fresh ? Math.round(1000 * source.fresh / total.fresh) / 10 : 0,
}));
if (args.includes("--table") && !args.includes("--json")) {
  console.log(`Last ${hours}h · ${total.calls} observed calls · ${total.fresh.toLocaleString("en-US")} fresh tokens`);
  console.log("Shares use observed fresh input across local accounts. Gemini quota charges are unavailable.");
  console.table(byInitiator.map(({ name, kind, session, calls, fresh, freshPercent, cached, output }) =>
    ({ name, kind, session, calls, fresh, "fresh %": freshPercent, cached, output })));
  console.log(`Missing measurements: ${total.missingReads} cache, ${total.missingOutput} output.`);
} else {
  console.log(JSON.stringify({ hours, retainedCalls: rows.length, total, byInitiator,
    groups: [...groups.values()].sort(byFresh) }, null, 2));
}
