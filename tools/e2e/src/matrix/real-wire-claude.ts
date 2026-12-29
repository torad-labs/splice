#!/usr/bin/env bun
// Real-wire Claude Code client stand-in for E2E convention & handover cells.
// Unlike a no-op stub that exits 0, this exercises the full contract `splice-launch` hands to `claude`:
//   1. Answers `--version` / `-v` with the pinned Claude Code version.
//   2. Parses `--settings <overlay>`, `-p <prompt>`, `--model <id>`, and `--session-id` / `--resume` / `-r`.
//   3. Fires `SessionStart` command hooks from the overlay (so TypeScript Mods observe `session.start`).
//   4. Drives a real streaming `POST <ANTHROPIC_BASE_URL>/v1/messages` (`Accept: text/event-stream`)
//      through the live Splice gateway door or head port, assembling every `text_delta` chunk.
//   5. Appends the session transcript under `<CLAUDE_CONFIG_DIR || ~/.claude>/projects/<slug>/<sid>.jsonl`
//      and writes a JSON wire capture when `SPLICE_WIRE_CLAUDE_CAPTURE` is set.

import { randomUUID } from "node:crypto";
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

const argv = process.argv.slice(2);
const version = process.env.SPLICE_TESTED_CLAUDE_CODE?.trim() || "2.1.323";

if (argv.includes("--version") || argv.includes("-v")) {
  console.log(`${version} (Claude Code)`);
  process.exit(0);
}

function takeFlag(flags: readonly string[]): string | undefined {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (flags.includes(arg) && argv[i + 1] !== undefined) {
      return argv[i + 1];
    }
    for (const f of flags) {
      if (arg.startsWith(`${f}=`)) return arg.slice(f.length + 1);
    }
  }
  return undefined;
}

const settingsArg = takeFlag(["--settings"]);
const prompt = takeFlag(["-p", "--print"]) ?? argv.filter((a) => !a.startsWith("-")).at(-1) ?? "hello";
const resumeSid = takeFlag(["--resume", "-r"]);
const explicitSid = takeFlag(["--session-id"]);
const sid = resumeSid ?? explicitSid ?? randomUUID();
const isResume = resumeSid !== undefined;

let overlay: Record<string, unknown> | null = null;
if (settingsArg) {
  const raw = existsSync(settingsArg) ? readFileSync(settingsArg, "utf8") : settingsArg;
  overlay = JSON.parse(raw) as Record<string, unknown>;
}

const overlayEnv =
  overlay && typeof overlay.env === "object" && overlay.env !== null
    ? (overlay.env as Record<string, string>)
    : {};

const baseUrl = (process.env.ANTHROPIC_BASE_URL || overlayEnv.ANTHROPIC_BASE_URL || "").replace(/\/+$/, "");
const authToken =
  process.env.ANTHROPIC_AUTH_TOKEN ||
  overlayEnv.ANTHROPIC_AUTH_TOKEN ||
  process.env.ANTHROPIC_API_KEY ||
  overlayEnv.ANTHROPIC_API_KEY ||
  "";
const model =
  takeFlag(["--model"]) ||
  process.env.ANTHROPIC_MODEL ||
  overlayEnv.ANTHROPIC_MODEL ||
  "claude-mockchat--mock-chat";

// Execute SessionStart command hooks declared in the overlay so Mods receive `session.start`.
let hooksExecuted = 0;
const hooksObj =
  overlay && typeof overlay.hooks === "object" && overlay.hooks !== null
    ? (overlay.hooks as Record<string, unknown>)
    : undefined;
const sessionStartEntries = Array.isArray(hooksObj?.SessionStart) ? (hooksObj.SessionStart as unknown[]) : [];
const startSource = isResume ? "resume" : "startup";
for (const entry of sessionStartEntries) {
  // Splice emits literal SessionStart sources; a group without a matcher runs on every start.
  const matcher = (entry as { matcher?: string } | null)?.matcher;
  if (matcher && matcher !== startSource) continue;
  const inner =
    entry && typeof entry === "object" && Array.isArray((entry as { hooks?: unknown[] }).hooks)
      ? ((entry as { hooks: unknown[] }).hooks)
      : [];
  for (const h of inner) {
    if (h && typeof h === "object" && (h as { type?: string }).type === "command") {
      const cmd = (h as { command?: string }).command;
      if (cmd) {
        const hookPayload = JSON.stringify({
          session_id: sid,
          cwd: process.cwd(),
          hook_event_name: "SessionStart",
          source: startSource,
        });
        const proc = Bun.spawnSync(["/bin/sh", "-c", cmd], {
          cwd: process.cwd(),
          env: { ...process.env, ...overlayEnv },
          stdin: Buffer.from(hookPayload, "utf8"),
          stdout: "pipe",
          stderr: "pipe",
        });
        if (proc.exitCode === 0) hooksExecuted += 1;
      }
    }
  }
}

if (!/^[A-Za-z0-9_.-]+$/.test(sid)) throw new Error("wire-claude: invalid session id");
const home = process.env.HOME || homedir();
const claudeConfigDir = process.env.CLAUDE_CONFIG_DIR?.trim() || join(home, ".claude");
const cwdSlug = process.cwd().replace(/[^A-Za-z0-9]/g, "-");
const transcriptFile = join(claudeConfigDir, "projects", cwdSlug, `${sid}.jsonl`);

function savedHistory() {
  const history = readFileSync(transcriptFile, "utf8").trimEnd().split("\n").map((line, index) => {
    const row = JSON.parse(line);
    const role = index % 2 === 0 ? "user" : "assistant";
    if (row.sessionId !== sid || row.role !== role || typeof row.content !== "string") {
      throw new Error("wire-claude: invalid session transcript");
    }
    return { role, content: row.content as string };
  });
  if (history.length % 2 !== 0) throw new Error("wire-claude: incomplete session transcript");
  return history;
}

// Decode complete frames, not transport chunks. A clean message_stop is provisional until EOF:
// a second terminal or an error following the same visible prefix must still fail the command.
async function readTurn(res: Response) {
  if (!res.ok) throw new Error("wire-claude: HTTP " + res.status);
  if (!res.body || res.headers.get("content-type")?.split(";")[0]?.trim() !== "text/event-stream") {
    throw new Error("wire-claude: expected an SSE response");
  }
  const holdDir = process.env.SPLICE_E2E_HOLD_DIR;
  const tag = /SCENARIO:stream-hold:([A-Za-z0-9_.-]+)/.exec(prompt)?.[1];
  let replyText = "";
  let visible = false;
  let sseEvents = 0;
  type Phase = "start" | "message" | "text" | "ending" | "stopped";
  let index = 0;
  function show(text: unknown) {
    if (typeof text !== "string") throw new Error("wire-claude: invalid text");
    replyText += text;
    process.stdout.write(text);
    if (!visible && text.trim()) {
      visible = true;
      if (tag && holdDir) {
        mkdirSync(holdDir, { recursive: true });
        writeFileSync(join(holdDir, tag + ".visible"), Date.now() + "\n");
      }
    }
  }
  function accept(phase: Phase, frame: string): Phase {
    let name: string | undefined;
    const data: string[] = [];
    for (const line of frame.split(/\r?\n/)) {
      if (!line || line.startsWith(":")) continue;
      if (line.startsWith("event:") && name === undefined) name = line.slice(6).trim();
      else if (line.startsWith("data:")) data.push(line.slice(5));
      else throw new Error("wire-claude: malformed SSE field");
    }
    if (!data.length && name === undefined) return phase;
    const event = JSON.parse(data.join("\n"));
    if (phase === "stopped" || (name !== undefined && name !== event.type) || event.error) {
      throw new Error("wire-claude: invalid or failed stream");
    }
    sseEvents++;
    if (event.type === "ping") return phase;
    if (phase === "start" && event.type === "message_start" && event.message?.role === "assistant") {
      phase = "message";
    } else if (phase === "message" && event.type === "content_block_start" &&
               event.index === index && event.content_block?.type === "text") {
      phase = "text";
      show(event.content_block.text);
    } else if (phase === "text" && event.type === "content_block_delta" &&
               event.index === index && event.delta?.type === "text_delta") {
      show(event.delta.text);
    } else if (phase === "text" && event.type === "content_block_stop" && event.index === index) {
      index++;
      phase = "message";
    } else if (phase === "message" && event.type === "message_delta" &&
               event.delta?.stop_reason === "end_turn" && visible) {
      phase = "ending";
    } else if (phase === "ending" && event.type === "message_stop") {
      phase = "stopped";
    } else {
      throw new Error("wire-claude: unexpected or incomplete SSE event");
    }
    return phase;
  }

  let phase: Phase = "start";
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let pending = "";
  for await (const bytes of res.body) {
    pending += decoder.decode(bytes, { stream: true });
    const frames = pending.split(/\r?\n\r?\n/);
    pending = frames.pop()!;
    for (const frame of frames) phase = accept(phase, frame);
  }
  pending += decoder.decode();
  if (pending || phase !== "stopped") throw new Error("wire-claude: truncated stream");
  return { replyText, sseEvents };
}

if (!baseUrl) throw new Error("wire-claude: missing gateway URL");
const headers: Record<string, string> = {
  "content-type": "application/json",
  accept: "text/event-stream",
  "anthropic-version": "2023-06-01",
  "x-claude-code-session-id": sid,
};
if (authToken) {
  headers.authorization = `Bearer ${authToken}`;
  headers["x-api-key"] = authToken;
}

const res = await fetch(`${baseUrl}/v1/messages`, {
  method: "POST",
  headers,
  body: JSON.stringify({
    model,
    max_tokens: 128,
    stream: true,
    messages: [...(isResume ? savedHistory() : []), { role: "user", content: prompt }],
  }),
  signal: AbortSignal.timeout(30_000),
});

const { replyText, sseEvents } = await readTurn(res);
const status = res.status;
const responseHeaders = { "content-type": res.headers.get("content-type") };

mkdirSync(dirname(transcriptFile), { recursive: true });
appendFileSync(
  transcriptFile,
  JSON.stringify({ sessionId: sid, role: "user", content: prompt }) +
    "\n" +
    JSON.stringify({ sessionId: sid, role: "assistant", content: replyText }) +
    "\n",
);

const capturePath = process.env.SPLICE_WIRE_CLAUDE_CAPTURE?.trim();
if (capturePath) {
  mkdirSync(dirname(capturePath), { recursive: true });
  writeFileSync(
    capturePath,
    JSON.stringify(
      {
        argv: argv.map((arg) => settingsArg && arg.includes(settingsArg) ? "<settings>" : arg),
        sid,
        isResume,
        hooksExecuted,
        status,
        sseEvents,
        replyText,
        transcriptFile,
        responseHeaders,
        env: {
          ANTHROPIC_BASE_URL: process.env.ANTHROPIC_BASE_URL ?? null,
          ANTHROPIC_AUTH_TOKEN: process.env.ANTHROPIC_AUTH_TOKEN ? "<present>" : null,
          ANTHROPIC_MODEL: process.env.ANTHROPIC_MODEL ?? null,
          CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY:
            process.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY ?? null,
          CLAUDE_CONFIG_DIR: process.env.CLAUDE_CONFIG_DIR ?? null,
          DISABLE_LOGIN_COMMAND: process.env.DISABLE_LOGIN_COMMAND ?? null,
        },
        overlay: overlay && Object.fromEntries(Object.keys(overlay).map((key) => [key, "<present>"])),
      },
      null,
      2,
    ) + "\n",
  );
}

process.stdout.write("\n");
