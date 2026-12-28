// Local-only join. Keep names and session references out of the observer database, HTTP and metric labels.
import { Database } from "bun:sqlite";
import { createReadStream, existsSync } from "node:fs";
import { basename, dirname, join } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { fingerprint, type Generation } from "./agy-generation";

export type Observation = Generation & { chat: string; drop?: string };
export type Initiator = { kind: string; name: string; session: string };
type Chat = { id: string; workspace: string; parent?: string };
type Metadata = { conversation_id: string; workspace_uris: string; parent: string };

function workspace(raw: string) {
  try {
    const uri = JSON.parse(raw)?.[0];
    if (typeof uri !== "string") return "unknown";
    const path = uri.startsWith("file:") ? fileURLToPath(uri) : uri;
    if (path.includes("/torad-screens/") || basename(path).startsWith("torad-review-")) return "torad-screens";
    const name = basename(path) === "repo" ? basename(dirname(path)) : basename(path);
    return name.startsWith("splice-agy") ? "splice-agy" : name.replace(/\p{C}/gu, "") || "unknown";
  } catch (error) {
    if (!(error instanceof SyntaxError || error instanceof TypeError)) throw error;
    return "unknown";
  }
}

export function conversations(root: string) {
  const chats = new Map<string, Chat>();
  const path = join(root, "conversation_summaries.db");
  if (!existsSync(path)) return chats;
  const db = new Database(path, { readonly: true });
  try {
    const fields = new Set(db.query<{ name: string }, []>("PRAGMA table_info(conversation_summaries)").all().map(f => f.name));
    const parents = ["parent_conversation_id", "spawner_conversation_id"].filter(k => fields.has(k));
    const parent = parents.map(k => "nullif(" + k + ",'')").join(",");
    const sql = "SELECT conversation_id,workspace_uris," + (parent ? "coalesce(" + parent + ",'')" : "''") +
      " AS parent FROM conversation_summaries";
    for (const row of db.query<Metadata, []>(sql).all()) {
      if (!/^[a-f0-9-]{36}$/i.test(row.conversation_id)) continue;
      chats.set(fingerprint(row.conversation_id), {
        id: row.conversation_id, workspace: workspace(row.workspace_uris),
        parent: row.parent ? fingerprint(row.parent) : undefined,
      });
    }
  } finally {
    db.close();
  }
  return chats;
}

function attribute(tag: string, field: string) {
  const value = new RegExp('(?:^|\\s)' + field + '="([^"]{1,160})"').exec(tag)?.[1];
  return value && /^[\p{L}\p{N}_.:@/ -]+$/u.test(value) ? value : undefined;
}

// These labels describe observed inputs only. They never decide whether a message is delivered.
function identify(content: string, source: string, receiver: string): Initiator {
  const request = content.split("<USER_REQUEST>").at(-1)?.split("</USER_REQUEST>")[0]?.trim().slice(0, 1024) ?? "";
  const peer = /<cross-session-message(?:\s[^>]*)?>/.exec(request)?.[0];
  if (peer) {
    const id = attribute(peer, "from");
    const name = attribute(peer, "from-name");
    return { kind: "peer", name: name || "unnamed", session: id ? fingerprint(id) : "unknown" };
  }
  const rig = /^\[rig\] (?:work (w_[a-z0-9]+)|seat ([\w.-]+))/m.exec(request);
  if (rig) return { kind: "rig", name: rig[1] || rig[2] || "rig", session: receiver };
  const tag = /<(ci-monitor-event|scheduled-task(?:-event)?|workflow(?:-event|-message)?)(?:\s[^>]*)?>/.exec(request);
  if (tag) {
    const kind = tag[1]!.startsWith("ci-") ? "ci" : tag[1]!.startsWith("scheduled-") ? "schedule" : "workflow";
    const id = attribute(tag[0], "run-id") || attribute(tag[0], "task-id") || attribute(tag[0], "id");
    return { kind, name: id || kind, session: id ? fingerprint(kind, id) : receiver };
  }
  const kind = source === "SYSTEM_SDK" ? "sdk" : request ? "explicit" : "unknown";
  return { kind, name: kind, session: receiver };
}

function key(step: number, fresh: number, at: number) {
  return [step, fresh, at].join("/");
}

/** Only assign a sender to an exact planner receipt. Missing files, truncated lines and mismatches stay unattributed. */
export async function initiators(root: string, chats: Map<string, Chat>, rows: Observation[]) {
  const result = new Map<Observation, Initiator>();
  const byChat = new Map<string, Map<string, Observation[]>>();
  for (const row of rows) {
    const receipts = byChat.get(row.chat) ?? new Map<string, Observation[]>();
    const k = key(row.step, row.fresh, row.at);
    receipts.set(k, [...(receipts.get(k) ?? []), row]);
    byChat.set(row.chat, receipts);
  }
  for (const [hash, receipts] of byChat) {
    const chat = chats.get(hash);
    if (!chat) continue;
    if (chat.parent) {
      const name = chats.get(chat.parent)?.workspace || "parent";
      for (const group of receipts.values()) for (const row of group) {
        result.set(row, { kind: "subagent", name, session: chat.parent });
      }
      continue;
    }
    const path = join(root, "brain", chat.id, ".system_generated/logs/transcript.jsonl");
    if (!existsSync(path)) continue;
    let sender: Initiator | undefined;
    try {
      for await (const line of createInterface({ input: createReadStream(path), crlfDelay: Infinity })) {
        if (!line.includes("USER_INPUT") && !line.includes("PLANNER_RESPONSE")) continue;
        let event;
        try {
          event = JSON.parse(line);
        } catch (error) {
          if (!(error instanceof SyntaxError)) throw error;
          sender = undefined;
          continue;
        }
        if (event?.type === "USER_INPUT") sender = identify(String(event.content ?? ""), event.source, hash);
        if (event?.type !== "PLANNER_RESPONSE" || !sender) continue;
        const k = key(event.step_index, event.input_tokens, Math.floor(Date.parse(event.created_at) / 1000));
        for (const row of receipts.get(k) ?? []) result.set(row, sender);
      }
    } catch (error) {
      if (!["ENOENT", "EACCES"].includes((error as NodeJS.ErrnoException).code ?? "")) throw error;
    }
  }
  return result;
}
