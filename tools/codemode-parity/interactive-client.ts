/** An actual Claude TUI in an isolated PTY; its session log is the client receipt. */
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { recordHandledError } from "../gate/src/lib/handled-error";

type Obj = Record<string, any>;
/** The only API key the isolated client is ever given. It is not a credential. */
export const SYNTHETIC_CLIENT_KEY = "SYNTHETIC_PROBE_CLIENT_ONLY";
const TERM_GRACE_MS = 250;
const KILL_REAP_MS = 1000;
/** The terminal queries the TUI waits on, and what an xterm answers. */
const REPLIES = new Map([["\x1b[6n", "\x1b[1;1R"], ["\x1b[c", "\x1b[?1;2c"],
  ["\x1b]11;?", "\x1b]11;rgb:0000/0000/0000\x1b\\"], ["\x1b]10;?", "\x1b]10;rgb:ffff/ffff/ffff\x1b\\"]]);
const QUERY = /\x1b(?:\[6n|\[c|\]1[01];\?)/g;

async function exitedWithin(proc: Bun.Subprocess, timeoutMs: number): Promise<boolean> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      proc.exited.then(() => true),
      new Promise<boolean>(resolve => { timer = setTimeout(() => resolve(false), timeoutMs); }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

async function forceReap(proc: Bun.Subprocess): Promise<void> {
  if (proc.exitCode !== null) return;
  proc.kill("SIGKILL");
  if (!await exitedWithin(proc, KILL_REAP_MS)) throw new Error("interactive child did not exit after SIGKILL");
}

export type InteractiveClientResult = {
  exitCode: number | null;
  thinking: string;
  redactedBlocks: number;
  finalInTranscript: boolean;
  finalOnTerminal: boolean;
  thinkingOnTerminal: boolean;
  terminalBytes: number;
  transcriptFound: boolean;
  timedOut: boolean;
  thinkingAt: number | null;
  finalAt: number | null;
};

export async function interactiveClient(options: {
  command: string[];
  cwd: string;
  env: Record<string, string>;
  sessionId: string;
  finalText: string;
  expectedThinking: string;
  timeoutMs: number;
}): Promise<InteractiveClientResult> {
  const root = join(options.env.CLAUDE_CONFIG_DIR!, "projects");
  if (options.env.ANTHROPIC_API_KEY !== SYNTHETIC_CLIENT_KEY) {
    throw new Error("interactive fixture accepts only its isolated synthetic API key");
  }
  let tail = "", unanswered = "", terminalBytes = 0, fixtureKeyAccepted = false;
  let thinkingAt: number | null = null, finalAt: number | null = null;
  let requestedExit = false, confirmedExit = false;
  const proc = Bun.spawn(options.command, {
    cwd: options.cwd, env: { ...options.env, TERM: "xterm-256color" },
    terminal: {
      cols: 160, rows: 60, name: "xterm-256color",
      data(terminal, bytes) {
        terminalBytes += bytes.length;
        const text = Buffer.from(bytes).toString("utf8");
        tail = (tail + text).slice(-1_000_000);
        if (tail.includes(options.expectedThinking)) thinkingAt ??= Date.now();
        if (tail.includes(options.finalText)) finalAt ??= Date.now();
        // A query can arrive in two chunks: the start of one waits here for its rest.
        unanswered += text;
        for (const [query] of unanswered.matchAll(QUERY)) terminal.write(REPLIES.get(query)!);
        const last = unanswered.slice(Math.max(0, unanswered.lastIndexOf("\x1b")));
        unanswered = [...REPLIES.keys()].some(query => query !== last && query.startsWith(last)) ? last : "";
        const plain = tail.replace(/\x1b\[[0-?]*[ -/]*[@-~]/g, "").replace(/\s/g, "");
        if (!fixtureKeyAccepted && plain.includes("DoyouwanttousethisAPIkey?")) {
          fixtureKeyAccepted = true;
          terminal.write("\x1b[A\r");
        }
        // 2.1.310 asked "Press Ctrl-D again to exit"; 2.1.355 asks "ctrl+d again to exit" and redraws only the letters that change.
        if (requestedExit && !confirmedExit && /ctrl[-+]dagain/i.test(plain)) {
          confirmedExit = true;
          terminal.write("\x04");
        }
      },
    },
  });
  let transcript = "", timedOut = false;
  const deadline = Date.now() + options.timeoutMs;
  const readTranscript = async () => {
    if (!existsSync(root)) return;
    const files = await Array.fromAsync(new Bun.Glob(`**/${options.sessionId}.jsonl`).scan({ cwd: root, onlyFiles: true }));
    if (files.length > 1) throw new Error("isolated client wrote multiple session transcripts");
    if (files[0]) transcript = readFileSync(join(root, files[0]), "utf8");
  };
  const blocks = (): Obj[] => {
    const entries = new Map<string, Obj>();
    for (const line of transcript.split("\n")) {
      if (!line.trim()) continue;
      let entry: Obj;
      try { entry = JSON.parse(line); } catch (err) { recordHandledError("parity.interactive-client.parse-transcript-line", err); continue; }
      if (entry.type === "assistant" && entry.uuid) entries.set(entry.uuid, entry);
    }
    return [...entries.values()].flatMap(entry => entry.message?.content ?? []);
  };
  try {
    while (proc.exitCode === null && Date.now() < deadline) {
      writeFileSync(join(options.env.HOME!, "client-terminal.log"), tail, { mode: 0o600 });
      await readTranscript();
      const complete = blocks().some(block => block.type === "text" && block.text?.includes(options.finalText));
      if (complete && tail.includes(options.finalText) && !requestedExit) {
        // Ctrl-D exits the real interactive prompt, after its final answer was persisted and rendered.
        await Bun.sleep(250);
        proc.terminal!.write("\x04");
        requestedExit = true;
      }
      await Bun.sleep(100);
    }
    if (proc.exitCode === null) {
      timedOut = true;
      proc.kill("SIGTERM");
      if (!await exitedWithin(proc, TERM_GRACE_MS)) await forceReap(proc);
    }
    await readTranscript();
  } finally {
    try {
      await forceReap(proc);
    } finally {
      proc.terminal?.close();
    }
  }
  const content = blocks();
  return {
    exitCode: proc.exitCode,
    thinking: content.filter(block => block.type === "thinking").map(block => block.thinking ?? "").join(""),
    redactedBlocks: content.filter(block => block.type === "redacted_thinking").length,
    finalInTranscript: content.some(block => block.type === "text" && block.text?.includes(options.finalText)),
    finalOnTerminal: tail.includes(options.finalText),
    thinkingOnTerminal: tail.includes(options.expectedThinking),
    terminalBytes, transcriptFound: transcript.length > 0, timedOut, thinkingAt, finalAt,
  };
}
