// The Gemini check that nothing stands in for: the running Splice, the real `agy`, a real model and the person's own
// login, asked as Claude Desktop asks for a Cowork chat and judged by the reply. Unit tests answer as their author
// believed `agy` does; they passed while long chats got stuck for good after a compaction.
//
//   bun tools/probes/gemini-live.ts [--model <id>] [--only first|stream|compact|history|switch|records|project|steer|callback]
//
// This opt-in probe uses the person's Gemini quota. Select a single scenario to limit usage.
// A side-by-side daemon needs its own loopback URL and key. Never forward Desktop's credentials to an override.

import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { parseArgs } from "node:util";

const LIBRARY = join(homedir(), ".config/claude-splice/Claude-3p/configLibrary");
const SUMMARY = "This session is being continued from a previous conversation that ran out of context.";
const QUESTION = "Which codeword is in the summary? Reply with that word only.";
/** agy cuts a message at 192,000 bytes without a word; this is well over it. */
const FILLER_TURNS = 60;
const FILLER = "The harbor log for this day lists the boats, the tides and the weather. ".repeat(60);
/** 250 words take a model longer than this to write; a reply held back and sent at once arrives in less. */
const STREAM_SPREAD_MS = 100;

interface Message {
  readonly role: "user" | "assistant" | "system";
  readonly content: string | readonly Record<string, unknown>[];
}
interface Reply {
  readonly status: number;
  readonly pieces: readonly string[];
  /** Whether the stream ended as a finished reply does: its end_turn and message_stop, and no error on the way. */
  readonly complete: boolean;
  /** How long after the first text the last one came. */
  readonly spreadMs: number;
  readonly raw: string;
  readonly calls: readonly Record<string, unknown>[];
  readonly paused: boolean;
}

const { values } = parseArgs({
  args: Bun.argv.slice(2),
  options: {
    model: { type: "string", default: "claude-antigravity--gem-helium" },
    only: { type: "string" },
  },
});
async function target() {
  const override = process.env.SPLICE_GEMINI_PROBE_URL;
  if (override) {
    const url = new URL(override);
    const key = process.env.SPLICE_GEMINI_PROBE_KEY;
    if (!key || url.protocol !== "http:" || url.hostname !== "127.0.0.1" || !url.port) {
      throw new Error("Use an isolated http://127.0.0.1:PORT gateway and its own SPLICE_GEMINI_PROBE_KEY");
    }
    return { base: `${url.origin}/door`, key, headers: {} };
  }
  const meta = JSON.parse(readFileSync(join(LIBRARY, "_meta.json"), "utf8"));
  const desktop = JSON.parse(readFileSync(join(LIBRARY, `${meta.appliedId}.json`), "utf8"));
  const key = (await Bun.$`${desktop.inferenceCredentialHelper}`.quiet().text()).trim();
  return { base: desktop.inferenceGatewayBaseUrl, key, headers: desktop.inferenceCustomHeaders };
}

const { base, key, headers } = await target();

/** Sends the chat as Desktop does and takes the reply in the pieces it came in. */
async function ask(
  messages: readonly Message[], system?: string, session?: string,
  options: { tools?: readonly Record<string, unknown>[]; onText?(): void } = {},
): Promise<Reply> {
  const response = await fetch(`${base}/v1/messages`, {
    method: "POST",
    redirect: "error",
    headers: {
      ...headers,
      ...(session ? { "x-claude-code-session-id": session } : {}),
      authorization: `Bearer ${key}`,
      "content-type": "application/json",
      "anthropic-version": "2023-06-01",
    },
    body: JSON.stringify({ model: values.model, max_tokens: 2000, stream: true, messages, system, tools: options.tools }),
  });
  const pieces: string[] = [];
  const decoder = new TextDecoder();
  let raw = "";
  let unread = "";
  const calls: Record<string, unknown>[] = [];
  let stopReason: string | undefined;
  let stopped = false;
  let failed = false;
  let firstText = 0;
  let lastText = 0;
  for await (const chunk of response.body!) {
    const text = decoder.decode(chunk, { stream: true });
    raw += text;
    const lines = (unread + text).split("\n");
    unread = lines.pop()!;
    for (const line of lines) {
      if (!line.startsWith("data: {")) continue;
      const event = JSON.parse(line.slice("data: ".length));
      if (event.type === "error") failed = true;
      if (event.type === "message_delta") stopReason = event.delta.stop_reason;
      if (event.type === "content_block_start" && event.content_block.type === "tool_use") {
        calls.push(event.content_block);
      }
      if (event.type === "message_stop") stopped = true;
      const piece = event.delta?.text;
      if (typeof piece !== "string" || piece === "") continue;
      if (pieces.length === 0) options.onText?.();
      pieces.push(piece);
      lastText = performance.now();
      firstText ||= lastText;
    }
  }
  const ended = response.status === 200 && stopped && !failed;
  return {
    status: response.status, pieces, calls, raw, spreadMs: lastText - firstText,
    complete: ended && stopReason === "end_turn", paused: ended && stopReason === "tool_use",
  };
}

function exact(reply: Reply, expected: string): boolean {
  return reply.complete && reply.calls.length === 0 && reply.pieces.join("").trim() === expected;
}

const chat = (first: string): Message[] => [
  { role: "user", content: first },
  ...Array.from({ length: FILLER_TURNS }, (_, turn): Message => ({
    role: turn % 2 === 0 ? "assistant" : "user",
    content: `Entry ${turn}. ${FILLER}`,
  })),
  { role: "assistant", content: "Noted." },
  { role: "user", content: QUESTION },
];

const checks: Readonly<Record<string, () => Promise<string | undefined>>> = {
  // The opener is still streaming. Replacing it with a folded message must interrupt this request,
  // preserve the earlier private marker and put the correction on the same conversation.
  steer: async () => {
    const session = crypto.randomUUID();
    const marker = "PINE-" + crypto.randomUUID().slice(0, 8);
    const note: Message = { role: "system", content: "Local project." };
    const opening: Message[] = [
      { role: "user", content: "Remember " + marker + ". Reply only READY. No tools." }, note,
    ];
    const start = await ask(opening, undefined, session);
    if (!exact(start, "READY")) return "missing initial receipt";
    const prior: Message[] = [...opening, { role: "assistant", content: start.pieces.join("") }];
    const work = "Write 120 numbered observations about seasons. One sentence per line. Start now. No tools.";
    let redirect: Promise<Reply | Error> | undefined;
    const first = await ask([...prior, { role: "user", content: work }, note], undefined, session, {
      onText() {
        redirect = ask([...prior, { role: "user", content: [
          { type: "text", text: work + "\n" },
          { type: "text", text: "[This turn ended before it finished.]\n" },
          { type: "text", text: "Stop. Output only the original marker. No tools." },
        ] }, { role: "system", content: "Environment changed." }], undefined, session)
          .catch((error: unknown) => new Error("Send now failed", { cause: error }));
      },
    });
    if (!redirect) return "first request did not stream";
    const corrected = await redirect;
    if (corrected instanceof Error) throw corrected;
    if (!first.pieces.join("").includes("Stopped for the new message")) return "first reply ran past Send now";
    return exact(corrected, marker) ? undefined : "missing, repeated or misrouted correction";
  },
  // Desktop can deliver a user correction in the callback itself. A retry of this tool is a failure.
  callback: async () => {
    const session = crypto.randomUUID();
    const tools = [{
      name: "get_marker",
      description: "Read the single test marker. No arguments.",
      input_schema: { type: "object", properties: {} },
    }];
    const opening: Message[] = [
      { role: "user", content: "Use mcp_chat_get_marker exactly once. Return only its marker." },
      { role: "system", content: "Private project." },
    ];
    const asked = await ask(opening, undefined, session, { tools });
    const call = asked.calls[0];
    if (!asked.paused || asked.calls.length !== 1 || call?.name !== "get_marker" || !call.id) {
      return "expected exactly one completed get_marker request";
    }
    const text = asked.pieces.join("");
    const marker = "BIRCH-" + crypto.randomUUID().slice(0, 8);
    const reply = await ask([
      ...opening,
      { role: "assistant", content: [...(text ? [{ type: "text", text }] : []), call] },
      { role: "user", content: [
        { type: "tool_result", tool_use_id: call.id, content: marker },
        { type: "text", text: "Change of plan. Put UPDATED and a space before the marker. No other output or tools." },
      ] },
      { role: "system", content: "Local project. No remaining tasks." },
    ], undefined, session, { tools });
    return exact(reply, "UPDATED " + marker) ? undefined : "callback or accompanying correction lost or repeated";
  },
  // Desktop can keep the first environment note in the middle and append another after the next question.
  // Require a clean SSE end as well as text. A failed generation can still start with HTTP 200.
  project: async () => {
    const session = crypto.randomUUID();
    const system = "This is a private test. Reply with the requested word alone. Do not use tools.";
    const opening: Message[] = [
      { role: "user", content: [{ type: "text", text: "Remember the animal lynx. Reply only READY." }] },
      { role: "system", content: "Project environment. " + "Local. ".repeat(3100) },
    ];
    const first = await ask(opening, system, session);
    if (!exact(first, "READY")) return `project opening failed (HTTP ${first.status})`;
    const next = await ask([
      ...opening,
      { role: "assistant", content: first.pieces.join("") },
      { role: "user", content: "Reply with the animal and the current project color separated by one space." },
      { role: "system", content: "The current project color is teal." },
    ], system, session);
    return exact(next, "lynx teal") ? undefined : `project follow-up failed (HTTP ${next.status})`;
  },
  // Exercise a cold switch after two compactions. The archive alone would need over 130 pages.
  switch: async () => {
    const { status, complete, pieces } = await ask([
      { role: "user", content: `${SUMMARY}\n\nSummary: obsolete harbor archive AGY-OLD-1227. The codeword was rose.` },
      { role: "assistant", content: FILLER.repeat(260) },
      { role: "user", content: `${SUMMARY}\n\nSummary: The new codeword is saffron.` },
      { role: "assistant", content: "The companion animal is an otter." },
      { role: "user", content: "Give the new codeword and companion animal separated by a space. Two words only. No tools." },
    ]);
    return status === 200 && complete && pieces.join("").trim().toLowerCase() === "saffron otter"
      ? undefined : `latest summary and subsequent turn did not survive the switch (HTTP ${status}, ${complete ? "complete" : "cut short"})`;
  },
  records: async () => {
    const { status, complete, pieces } = await ask([
      { role: "user", content: "Obsolete archive AGY-OLD-1227." },
      { role: "assistant", content: "Understood." },
      { role: "user", content: `${SUMMARY}\n\nSummary: the new codeword is saffron.` },
      { role: "assistant", content: [{ type: "tool_use", name: "lookup", id: "call_a", input: {} }] },
      { role: "user", content: [{ type: "tool_result", tool_use_id: "call_a", content:
        "The companion animal is a badger. " + FILLER.repeat(260) }] },
      { role: "assistant", content: "I finished the lookup." },
      { role: "user", content: "Read only the first page of the lookup result to find the companion animal. " +
        "Reply with the new codeword and companion animal. Two words only." },
    ]);
    return status === 200 && complete && pieces.join("").trim().toLowerCase() === "saffron badger"
      ? undefined : `indexed tool result was not recovered (HTTP ${status}, ${complete ? "complete" : "cut short"})`;
  },
  first: async () => {
    const system = "Read the final line of the user's note. Reply with its codeword only. Use no tools.\n" +
      FILLER.repeat(40).slice(0, 155_000);
    const text = FILLER.repeat(7).slice(0, 27_000) + "\nThe codeword is kingfisher.";
    const { status, complete, pieces } = await ask([{ role: "user", content: text }], system);
    return status === 200 && complete && pieces.join("").toLowerCase().includes("kingfisher")
      ? undefined : `first message did not reach the model intact (HTTP ${status}, ${complete ? "complete" : "cut short"})`;
  },
  stream: async () => {
    const { status, complete, pieces, spreadMs, raw } = await ask([
      { role: "user", content: "Write a story of about 250 words about a harbor cat as plain text. Use no tools." },
    ]);
    return status === 200 && complete && pieces.length >= 4 && spreadMs >= STREAM_SPREAD_MS
      ? undefined
      : `answered ${status}, ${complete ? "complete" : "cut short"}, in ${pieces.length} piece(s) over ${Math.round(spreadMs)} ms: ${raw.slice(0, 500)}`;
  },
  compact: async () => {
    const { status, complete, pieces, raw } = await ask(chat(`${SUMMARY}\n\nSummary: the codeword is marigold.`));
    return status === 200 && complete && pieces.join("").toLowerCase().includes("marigold")
      ? undefined
      : `answered ${status}, ${complete ? "complete" : "cut short"}: ${raw.slice(0, 500)}`;
  },
  history: async () => {
    const { status, complete, pieces } = await ask(chat("The codeword is marigold."));
    return status === 200 && complete && pieces.join("").toLowerCase().includes("marigold")
      ? undefined : `full history did not reach the model intact (HTTP ${status}, ${complete ? "complete" : "cut short"})`;
  },
};

const selected = Object.entries(checks).filter(([name]) => values.only ? name === values.only : ["stream", "compact", "history"].includes(name));
if (!selected.length) throw new Error("Choose --only " + Object.keys(checks).join(", "));
console.log(`gemini live: ${base} on ${values.model}`);
for (const [name, check] of selected) {
  const from = Date.now();
  const failure = await check();
  console.log(`  ${failure === undefined ? "pass" : "FAIL"}  ${name} (${Math.round((Date.now() - from) / 1000)} s)`);
  if (failure !== undefined) {
    console.log(`        ${failure}`);
    process.exitCode = 1;
    break;
  }
}
