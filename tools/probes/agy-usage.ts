// Local report only. Workspace names never enter HTTP responses or Prometheus labels.
import { Database } from "bun:sqlite";
import { homedir } from "node:os";
import { basename, join } from "node:path";
import { fileURLToPath } from "node:url";
import { fingerprint, type Generation } from "./agy-generation";

const hours = Number(process.argv[2] ?? "5");
if (!(hours > 0 && Number.isFinite(hours))) throw new Error("Usage: bun tools/probes/agy-usage.ts [positive hours]");
const home = homedir();
const meta = new Database(join(home, ".gemini/antigravity-cli/conversation_summaries.db"), { readonly: true });
const workspaces = new Map<string, string>();
type Workspace = { conversation_id: string; workspace_uris: string };
for (const item of meta.query<Workspace, []>("SELECT conversation_id,workspace_uris FROM conversation_summaries").all()) {
  const uri = item.workspace_uris && JSON.parse(item.workspace_uris)?.[0];
  if (typeof uri !== "string") continue;
  const path = uri.startsWith("file:") ? fileURLToPath(uri) : uri;
  const screens = path.includes("/torad-screens/") || basename(path).startsWith("torad-review-");
  const workspace = screens ? "torad-screens" : basename(path);
  workspaces.set(fingerprint(item.conversation_id), workspace.startsWith("splice-agy") ? "splice-agy" : workspace);
}
meta.close();
const db = new Database(join(home, ".local/state/splice-agy-observer/measures.sqlite"), { readonly: true });
const totals = new Map<string, ReturnType<typeof group>>();
function group(workspace: string, origin: string) {
  return { workspace, origin, calls: 0, fresh: 0, cached: 0, missingReads: 0, output: 0, missingOutput: 0, zeroDrops: 0, partialDrops: 0 };
}
const since = Date.now() / 1000 - hours * 3600;
const rows = db.query<{ summary: string }, [number]>(
  "SELECT summary FROM observations WHERE json_extract(summary, '$.at') >= ? ORDER BY id",
);
const seen = new Set<string>();
for (const { summary } of rows.all(since)) {
  const row = JSON.parse(summary) as Generation & { chat: string; drop?: string };
  const key = JSON.stringify([row.chat, row.step, row.at, row.model, row.fresh]);
  if (seen.has(key)) continue;
  seen.add(key);
  const workspace = workspaces.get(row.chat) || "unknown";
  const origin = row.origin ?? "unknown";
  const id = JSON.stringify([workspace, origin]);
  const bucket = totals.get(id) ?? group(workspace, origin);
  bucket.calls++;
  bucket.fresh += row.fresh;
  if (row.cached === undefined) bucket.missingReads++;
  else bucket.cached += row.cached;
  if (row.output === undefined) bucket.missingOutput++;
  else bucket.output += row.output;
  if (row.drop === "zero") bucket.zeroDrops++;
  if (row.drop === "partial") bucket.partialDrops++;
  totals.set(id, bucket);
}
db.close();
console.log(JSON.stringify({ hours, retainedCalls: seen.size, groups: [...totals.values()].sort((a, b) => b.fresh - a.fresh) }, null, 2));
