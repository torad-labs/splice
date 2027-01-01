// A sleeping Project thread, started while Desktop is closed. seatd holds one seat per thread, named after the chat, so
// two programs never write one conversation. The program is Claude Code on Splice's own launcher, resuming the chat's
// session in the chat's own folders for one turn. The message goes in on its standard input under an id of its own, and
// the thread's transcript says when it is in. Desktop's own tools are not there: see README.md, "Desktop closed".
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { closeSync, existsSync, openSync, readFileSync, readSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";

const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const LAUNCHER = "claude-splice";
// The modes a thread may keep from its record. Any other, or none, asks before each call, which here refuses it.
const MODES = new Set(["default", "acceptEdits", "plan", "auto"]);
// Desktop gives a Project chat no shell or network of this computer's: its commands run in Desktop's own workspace.
const NOT_HERE = "Bash,PowerShell,NotebookEdit,REPL,JavaScript,WebFetch";
const NOTE = "Claude Desktop is closed, so this turn runs without its tools: no workspace shell, no file cards, " +
  "no other threads and no connectors. Nobody is there to approve a tool call. Where the work needs one of these, " +
  "say so plainly and say that it can go on once Claude Desktop is open.";

/** Where a thread keeps its conversation, and the seat that is its alone. */
export type Place = { seat: string; cli: string; dir: string; transcript: string };
/** What starts its program: the folder it runs in, its own Claude folder, and the launcher's words. */
export type Thread = Place & { home: string; cwd: string; words: string[] };
export type Programs = { seatd: string; launcher: string };

export function threadPlace(file: string): Place {
  const row = JSON.parse(readFileSync(file, "utf8"));
  const id = String(row.sessionId);
  const dir = join(file, "..", id.slice(6, 14));
  const cli = String(row.cliSessionId);
  return { seat: "project-" + id.slice(6), cli, dir, transcript: join(dir, ".claude", "projects", "session", cli + ".jsonl") };
}

/** The project's own words for its threads, as they are now: Desktop writes them to every chat of it the same way. */
function projectWords(file: string, space: unknown): string | undefined {
  const { spaces } = JSON.parse(readFileSync(join(file, "..", "spaces.json"), "utf8"));
  const project = (Array.isArray(spaces) ? spaces : []).find(row => row?.id === space);
  if (!project || project.archivedAt != null) return;
  const said = (value: unknown) => typeof value === "string" ? value.trim() : "";
  const about = ["This conversation is a thread of the project " + JSON.stringify(said(project.name)) + ".", said(project.description)].filter(Boolean).join(" ");
  const rules = said(project.instructions) && "The person's instructions for this project:\n\n" + said(project.instructions);
  return "<project_instructions>\n" + [about, rules].filter(Boolean).join("\n\n") + "\n</project_instructions>";
}

/**
 * The thread a Project chat's record names: its session, model, reasoning level, permission mode and connected folders
 * as Desktop last ran it, and its project's instructions as they are now. A sentence instead, where it can't start here.
 */
export function sleepingThread(file: string): Thread | string {
  const row = JSON.parse(readFileSync(file, "utf8"));
  const place = threadPlace(file);
  const home = join(place.dir, ".claude");
  if (!row.spaceId || row.hostLoopMode !== true || !uuid.test(place.cli)) return "this chat is no Project thread";
  if (typeof row.model !== "string" || !row.model) return "this thread's record names no model";
  if (row.model.startsWith("claude-antigravity--")) return "this thread runs on Gemini, which Claude Desktop alone starts";
  if (!existsSync(place.transcript)) return "this thread has no conversation on this computer";
  const registry = join(home, "sessions");
  // Claude Code's own registration of a live process, by its start time: a reused process number is another program.
  const held = existsSync(registry) && readdirSync(registry).some(name => {
    const pid = Number(name.replace(/\.json$/, ""));
    if (!Number.isSafeInteger(pid) || !existsSync("/proc/" + pid + "/stat")) return false;
    const { sessionId, procStart } = JSON.parse(readFileSync(join(registry, name), "utf8"));
    const started = readFileSync("/proc/" + pid + "/stat", "utf8").split(") ").at(-1)!.split(" ")[19];
    return sessionId === place.cli && String(procStart) === started;
  });
  if (held) return "a program of this thread runs outside a seat";
  const project = projectWords(file, row.spaceId);
  if (!project) return "this thread's project is archived or gone";
  const texts = (value: unknown): string[] => Array.isArray(value) ? value.filter(item => typeof item === "string") : [];
  return {
    ...place, home, cwd: join(place.dir, "host-cwd"),
    words: [
      "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--resume", place.cli,
      "--model", row.model, ...(typeof row.effortOverride === "string" ? ["--effort", row.effortOverride] : []),
      // The person's own settings, never a folder's. A call that needs an approval is refused and the model is told.
      "--setting-sources", "user", "--permission-mode", MODES.has(row.permissionMode) ? row.permissionMode : "default",
      "--disallowedTools", NOT_HERE,
      ...texts(row.userSelectedFolders).filter(folder => existsSync(folder)).flatMap(folder => ["--add-dir", folder]),
      // As Desktop starts it: a resumed session otherwise keeps sending the system prompt it recorded, and these words
      // would first reach the model after its next compaction.
      "--system-prompt-snapshot", "off", "--append-system-prompt", project + "\n\n" + NOTE,
    ],
  };
}

/** What has to be on the PATH to start one, or the sentence that names what is missing. */
export function seatPrograms(): Programs | string {
  const [seatd, launcher] = ["seatd", LAUNCHER].map(name => Bun.which(name));
  if (!seatd) return "seatd is not on this computer's PATH";
  if (!launcher) return LAUNCHER + " is not on this computer's PATH";
  return { seatd, launcher };
}

function seatd(program: string, args: string[], input?: string) {
  const ran = spawnSync(program, [...args, "--json"], { input, encoding: "utf8" });
  if (ran.error) throw ran.error;
  const reply = JSON.parse(ran.stdout.trim().split("\n").at(-1) || "{}");
  if (!reply.ok) throw Error("seatd " + args[0] + ": " + (reply.reason ?? reply.error ?? ran.stderr.trim()));
  return reply.result;
}

/** Whether the thread's seat runs a program now. */
export const seatRuns = (program: string, seat: string): boolean =>
  seatd(program, ["list", "--by", "none"]).seats.some((row: { seat: string; exited?: unknown }) => row.seat === seat && !row.exited);

/** The id his message has in the thread's transcript: the same one for the same chat and request, whoever asks again. */
export function messageUuid(chat: string, id: string): string {
  const hex = createHash("sha256").update(chat + ":" + id).digest("hex");
  return [hex.slice(0, 8), hex.slice(8, 12), "4" + hex.slice(13, 16), "8" + hex.slice(17, 20), hex.slice(20, 32)].join("-");
}

/** The line Claude Code reads as one message of his, under [id], with his words as they are. */
export const messageLine = (id: string, text: string): string =>
  JSON.stringify({ type: "user", uuid: id, message: { role: "user", content: text }, parent_tool_use_id: null, session_id: "" }) + "\n";

/** Starts the thread's program on the message in the file [input]. What it says of a failure goes to [log]. */
export function startThread(programs: Programs, thread: Thread, input: string, log: string): void {
  // seatd hands a seat little of its caller's environment: where Splice and the person's folders are has to be said.
  const kept = Object.entries(process.env).filter(([name, value]) => value && (name.endsWith("_HOME") || /^SPLICE_(STATE_DIR|CONTROL_PORT|CONFIG)$/.test(name)));
  seatd(programs.seatd, ["spawn", "--kind", "worker", "--ephemeral"], JSON.stringify({
    seat: thread.seat, provider: "/bin/sh", workDir: thread.cwd, outputLog: log, outputLogMaxBytes: 65536,
    // His words leave the disk once the program holds them. Its replies stay in the transcript alone: only what it
    // says of a failure reaches the log.
    extraArgs: ["-c", 'exec <"$SPLICE_PROJECT_INPUT" >/dev/null; rm -f "$SPLICE_PROJECT_INPUT"; exec "$0" "$@"', programs.launcher, ...thread.words],
    env: {
      ...Object.fromEntries(kept), HOME: process.env.HOME, PATH: process.env.PATH, DISPLAY: "", WAYLAND_DISPLAY: "",
      CLAUDE_CONFIG_DIR: thread.home, CLAUDE_CODE_PROJECT_DIR_NAME: "session", CLAUDE_CODE_ADDITIONAL_DIRECTORIES_CLAUDE_MD: "1",
      SPLICE_PROJECT_INPUT: input, SPLICE_NONINTERACTIVE: "1",
    },
  }));
}

/** Whether the thread's own transcript holds his message [id], among the whole lines written since [from]. */
export function entered(transcript: string, from: number, id: string): boolean {
  const buffer = Buffer.alloc(Math.max(0, statSync(transcript).size - from));
  const file = openSync(transcript, "r");
  try {
    const lines = buffer.toString("utf8", 0, readSync(file, buffer, 0, buffer.length, from)).split("\n").slice(0, -1);
    return lines.some(line => line.includes(id) && (({ type, uuid }) => type === "user" && uuid === id)(JSON.parse(line)));
  } finally { closeSync(file); }
}

/** The last thing the program said, for a start that took no message. */
export function lastSaid(log: string): string {
  if (!existsSync(log)) return "";
  // A terminal's colours and cursor moves are no words.
  const lines = readFileSync(log, "utf8").replace(/\x1b\[[0-9;?]*[A-Za-z]/g, "").split(/\r?\n/).map(line => line.trim());
  return (lines.filter(Boolean).at(-1) ?? "").slice(0, 300);
}
