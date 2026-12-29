// A made-up Claude Code for the probes' own tests. It takes turns as stream-json, asks ANTHROPIC_BASE_URL and answers an
// overflow with a summary and one more try, as the real one does. Its first argument is "sound" or what is wrong with it:
//   hangs-on-error   a turn that fails has no result, and the client stays
//   ignores-term     the same, and SIGTERM does not end it
//   leaves           it exits before it reads a turn
//   slow-first-turn  its first result comes late, and a note that arrives before it is lost
//   hangs-on-frame   a frame it has no handler for ends its answers, not its process
//   fails-at-the-end a tool loop that compacted and answered, and still ends as an error
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { dirname, join } from "node:path";
import { createInterface } from "node:readline";

interface Message { role: "user" | "assistant"; content: string }
interface Reply { status: number; text: string; error?: string }

const [behaviour, ...args] = process.argv.slice(2);
const option = (name: string): string | undefined => (args.includes(name) ? args[args.indexOf(name) + 1] : undefined);
const model = option("--model") ?? process.env.ANTHROPIC_MODEL;
const system = option("--system-prompt");
const emit = (event: object): void => console.log(JSON.stringify(event));

const resumed = option("-r");
const session = option("--session-id") ?? resumed;
const transcript = join(process.env.CLAUDE_CONFIG_DIR!, "projects", process.cwd().replaceAll("/", "-"), `${session}.jsonl`);
let history: Message[] = resumed === undefined ? [] : readFileSync(transcript, "utf8").trim().split("\n").map((line) => {
  const { role, content } = JSON.parse(line).message;
  return { role, content: typeof content === "string" ? content : content[0].text };
});

function save(): void {
  mkdirSync(dirname(transcript), { recursive: true });
  writeFileSync(transcript, history.map(({ role, content }) => JSON.stringify({ type: role, message: role === "user"
    ? { role, content } : { role, model, content: [{ type: "text", text: content }] } }) + "\n").join(""));
}

async function post(messages: Message[], stream: boolean): Promise<Response> {
  return fetch(`${process.env.ANTHROPIC_BASE_URL}/v1/messages`, { method: "POST",
    headers: { "content-type": "application/json" }, body: JSON.stringify({ model, system, messages, stream }) });
}

async function ask(messages: Message[]): Promise<Reply> {
  const reply = await post(messages, true);
  const wire = await reply.text();
  const events = reply.ok
    ? wire.split("\n").filter((line) => line.startsWith("data: ")).map((line) => JSON.parse(line.slice("data: ".length)))
    : [JSON.parse(wire)];
  return { status: reply.status, text: events.map((event) => event.delta?.text ?? "").join(""),
    error: events.find((event) => event.type === "error")?.error.message };
}

let hung = false;
let failed = false;
let turns = 0;

function finish(isError: boolean, result: string): void {
  failed = isError;
  emit({ type: "result", is_error: isError, result });
}

async function turn(content: string): Promise<void> {
  if (hung) return;
  const asked: Message = { role: "user", content };
  history.push(asked);
  let reply = await ask(history);
  if (reply.error !== undefined && history.length > 1) {
    if (reply.status === 400 && reply.error.includes("prompt is too long")) {
      const summary = await ask([...history, { role: "user", content: "Your task is to create a detailed summary of this conversation, summarizing the user's requests." }]);
      emit({ type: "system", subtype: "compact_boundary" });
      history = [{ role: "user", content: `Earlier: ${summary.text}` }, asked];
    }
    reply = await ask(history);
  }
  if (reply.error !== undefined && (behaviour === "hangs-on-error" || behaviour === "ignores-term")) {
    hung = true;
    return;
  }
  if (behaviour === "slow-first-turn" && turns === 0) await Bun.sleep(3_500);
  if (reply.error === undefined) {
    history.push({ role: "assistant", content: reply.text });
    if (session !== undefined) save();
  }
  turns++;
  finish(reply.error !== undefined, reply.error ?? reply.text);
}

/** A tool loop that grows to about 250,000 tokens, is compacted and answers. */
async function toolLoop(content: string): Promise<void> {
  const said = (role: Message["role"], text: string): Message => ({ role, content: text });
  await post([said("user", content), said("assistant", "On it."), said("user", "Q".repeat(1_000_000)),
    said("assistant", "Again."), said("user", "Q")], false);
  await post([said("user", "Summarize the work.")], false);
  emit({ type: "system", subtype: "compact_boundary" });
  const reply = await (await post([said("user", "Go on.")], false)).json() as { choices: [{ message: { content: string } }] };
  finish(behaviour === "fails-at-the-end", reply.choices[0].message.content);
}

if (behaviour === "leaves") process.exit(3);
if (behaviour === "ignores-term") process.on("SIGTERM", () => {});
// A hung client stays after its input ends.
setInterval(() => {}, 1_000);

let work = Promise.resolve();
const take = option("--tools") === "Bash" ? toolLoop : turn;
const socket = option("--messaging-socket-path");
if (socket !== undefined) {
  createServer((connection) => {
    let frame = "";
    connection.on("data", (part) => { frame += part.toString(); });
    connection.on("end", () => {
      const { type, message } = JSON.parse(frame);
      if (type !== "user") {
        if (behaviour === "hangs-on-frame") hung = true;
        return;
      }
      if (turns === 0) return;
      work = work.then(() => turn(message.content));
    });
  }).listen(socket);
}
emit({ type: "system", subtype: "init", session_id: session });
createInterface({ input: process.stdin })
  .on("line", (line) => { work = work.then(() => take(JSON.parse(line).message.content)); })
  .on("close", () => { void work.then(() => { if (!hung) process.exit(failed ? 1 : 0); }); });
