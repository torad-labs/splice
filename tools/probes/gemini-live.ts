// The Gemini check that nothing stands in for: the running Splice, the real `agy`, a real model and the person's own
// login, asked as Claude Desktop asks for a Cowork chat and judged by the reply. Unit tests answer as their author
// believed `agy` does; they passed while long chats got stuck for good after a compaction.
//
//   bun tools/probes/gemini-live.ts [--model <id>]
//
// It takes under a minute and some of the plan's quota, and needs `agy` signed in, so it cannot run on GitHub.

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

interface Message {
  readonly role: "user" | "assistant";
  readonly content: string;
}
interface Reply {
  readonly status: number;
  readonly pieces: readonly string[];
  readonly raw: string;
}

const { values } = parseArgs({
  args: Bun.argv.slice(2),
  options: { model: { type: "string", default: "claude-antigravity--gem-helium" } },
});
const meta = JSON.parse(readFileSync(join(LIBRARY, "_meta.json"), "utf8"));
const desktop = JSON.parse(readFileSync(join(LIBRARY, `${meta.appliedId}.json`), "utf8"));
const key = (await Bun.$`${desktop.inferenceCredentialHelper}`.quiet().text()).trim();

/** Sends the chat as Desktop does and takes the reply in the pieces it came in. */
async function ask(messages: readonly Message[]): Promise<Reply> {
  const response = await fetch(`${desktop.inferenceGatewayBaseUrl}/v1/messages`, {
    method: "POST",
    headers: {
      ...desktop.inferenceCustomHeaders,
      authorization: `Bearer ${key}`,
      "content-type": "application/json",
      "anthropic-version": "2023-06-01",
    },
    body: JSON.stringify({ model: values.model, max_tokens: 2000, stream: true, messages }),
  });
  const raw = await response.text();
  const pieces = raw
    .split("\n")
    .filter((line) => line.startsWith("data: {"))
    .map((line) => JSON.parse(line.slice("data: ".length)).delta?.text)
    .filter((text): text is string => typeof text === "string" && text !== "");
  return { status: response.status, pieces, raw };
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
  "a reply streams": async () => {
    const { status, pieces, raw } = await ask([
      { role: "user", content: "Write a story of about 250 words about a harbor cat as plain text. Use no tools." },
    ]);
    return status === 200 && pieces.length >= 4
      ? undefined
      : `answered ${status} in ${pieces.length} piece(s): ${raw.slice(0, 500)}`;
  },
  "a compacted chat over agy's limit is answered from its summary": async () => {
    const { status, pieces, raw } = await ask(chat(`${SUMMARY}\n\nSummary: the codeword is marigold.`));
    return status === 200 && pieces.join("").toLowerCase().includes("marigold")
      ? undefined
      : `answered ${status}: ${raw.slice(0, 500)}`;
  },
  "a chat over agy's limit that was never compacted is told to compact": async () => {
    const { status, raw } = await ask(chat("The codeword is marigold."));
    return status === 400 && raw.includes("prompt is too long")
      ? undefined
      : `answered ${status}: ${raw.slice(0, 500)}`;
  },
};

console.log(`gemini live: ${desktop.inferenceGatewayBaseUrl} on ${values.model}`);
await Promise.all(
  Object.entries(checks).map(async ([name, check]) => {
    const from = Date.now();
    const failure = await check();
    console.log(`  ${failure === undefined ? "pass" : "FAIL"}  ${name} (${Math.round((Date.now() - from) / 1000)} s)`);
    if (failure !== undefined) {
      console.log(`        ${failure}`);
      process.exitCode = 1;
    }
  }),
);
