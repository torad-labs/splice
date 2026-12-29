// NEW: V4-446 — re-runnable local proof of Claude Code's prompt-too-long compaction reaction.
// Run with: bun tools/probes/claude-code-compaction.ts /absolute/path/to/claude
// Every case is launched under bwrap --unshare-net. No provider traffic or real key is possible.
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync, realpathSync } from "node:fs";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { recordHandledError } from "../gate/src/lib/handled-error";
import { answer, answerMessage, follow, hostEnv, listen, requestJson, runIsolated } from "./claude-code-fixture";

type Mode = "prompt_too_long" | "unrelated_400" | "first_exchange" | "in_band_overflow";
type Seen = { reply: number; summary: boolean };
type Result = { mode: Mode; pass: boolean; replies: number[]; summaryRequests: boolean[]; compactBoundary: boolean; clientExit: number | null; timedOut: boolean };
const modes: Mode[] = ["prompt_too_long", "unrelated_400", "first_exchange", "in_band_overflow"];
const timeoutMs = 70_000;

async function isolated(client: string, mode: Mode, budgetMs: number): Promise<Result> {
  const seen: Seen[] = [];
  const server = createServer(async (request, response) => {
    const body = await requestJson(request, "probe.compaction.request-json");
    if (request.url?.startsWith("/v1/messages/count_tokens")) {
      answer(response, 200, JSON.stringify({ input_tokens: 100 }));
      return;
    }
    if (!request.url?.startsWith("/v1/messages")) {
      answer(response, 404, JSON.stringify({ type: "error", error: { type: "not_found_error", message: "local fixture only" } }));
      return;
    }
    const attempt = seen.length + 1;
    const prompt = JSON.stringify([body.system, body.messages]).toLowerCase();
    const summary = prompt.includes("summari");
    if ((mode === "first_exchange" && attempt === 1) ||
        ((mode === "prompt_too_long" || mode === "unrelated_400") && attempt === 2)) {
      seen.push({ reply: 400, summary });
      const message = mode === "unrelated_400"
        ? "unrelated invalid request: fixture parameter"
        : "prompt is too long: 210000 tokens > 200000 maximum";
      answer(response, 400, JSON.stringify({ type: "error", error: { type: "invalid_request_error", message } }));
      return;
    }
    if (mode === "in_band_overflow" && attempt === 2) {
      seen.push({ reply: 200, summary });
      const error = { type: "error", error: { type: "invalid_request_error",
        message: "prompt is too long: 210000 tokens > 200000 maximum" } };
      answer(response, 200, "event: error\ndata: " + JSON.stringify(error) + "\n\n", "text/event-stream");
      return;
    }
    seen.push({ reply: 200, summary });
    // A summary reply carries the <summary> block the client asked for: 2.1.312, 316, 318, 319, 321 and 322 ask once more
    // for a reply without one (2.1.296, 309 and 310 do not; 2.1.311 was not installed to try), which this arm would
    // count as a second compaction instead of the one reaction it proves.
    const content = mode === "prompt_too_long" && attempt === 3
      ? "<analysis>Local fixture.</analysis>\n<summary>\n1. Primary Request and Intent: the user greeted and asked for READY.\n</summary>"
      : attempt === 1 ? "READY" : "DONE";
    answerMessage(response, body, attempt, content);
  });
  const port = await listen(server);
  const env: NodeJS.ProcessEnv = {
    ...hostEnv(),
    ANTHROPIC_BASE_URL: "http://127.0.0.1:" + port,
    ANTHROPIC_API_KEY: "LOCAL_FIXTURE_PLACEHOLDER",
    HOME: "/tmp", CLAUDE_CONFIG_DIR: "/tmp/claude-compaction-proof",
    DISABLE_TELEMETRY: "1", DISABLE_ERROR_REPORTING: "1", DISABLE_AUTOUPDATER: "1",
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
  };
  const child = spawn(client, [
    "--bare", "--safe-mode", "--strict-mcp-config", "--tools", "", "--permission-mode", "dontAsk",
    "--model", "claude-sonnet-5", "--system-prompt", "Local protocol test. Reply briefly.",
    "-p", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json",
  ], { cwd: "/tmp", env, stdio: ["pipe", "pipe", "pipe"] });
  const running = follow(child);
  child.stderr.resume();
  let compactBoundary = false;
  let buffer = "";
  const results: { isError: boolean; text: string }[] = [];
  let secondSent = false;
  function send(content: string): void {
    child.stdin.write(JSON.stringify({ type: "user", message: { role: "user", content } }) + "\n");
  }
  send("Say READY and stop.");
  child.stdout.on("data", (chunk: Buffer) => {
    buffer += chunk.toString("utf8");
    while (buffer.includes("\n")) {
      const at = buffer.indexOf("\n");
      const line = buffer.slice(0, at);
      buffer = buffer.slice(at + 1);
      let event: Record<string, unknown>;
      try {
        event = JSON.parse(line);
      } catch (err) {
        if (!(err instanceof SyntaxError)) throw err;
        recordHandledError("probe.compaction.stdout-json", err);
        continue;
      }
      if (event.subtype === "compact_boundary") compactBoundary = true;
      if (event.type !== "result") continue;
      results.push({ isError: event.is_error === true, text: String(event.result ?? "") });
      if (mode === "first_exchange" || results.length > 1 || event.is_error === true) {
        child.stdin.end();
      } else if (!secondSent) {
        send("Say DONE and stop.");
        secondSent = true;
      }
    }
  });
  const { exit, timedOut } = await running.end(budgetMs);
  await new Promise<void>((resolve) => server.close(() => resolve()));
  const replies = seen.map((item) => item.reply);
  const summaryRequests = seen.map((item) => item.summary);
  const equals = (expected: number[]) => JSON.stringify(replies) === JSON.stringify(expected);
  const final = results[1];
  const done = results.length === 2 && final !== undefined && !final.isError && final.text.includes("DONE");
  let pass: boolean;
  if (mode === "prompt_too_long") {
    pass = equals([200, 400, 200, 200]) && summaryRequests[2] === true && compactBoundary && done;
  } else if (mode === "in_band_overflow") {
    pass = equals([200, 200, 200]) && done && !compactBoundary && !summaryRequests.some(Boolean);
  } else if (mode === "first_exchange") {
    // There is nothing to summarize yet: the turn ends as an error.
    pass = equals([400]) && results.length === 1 && results[0]?.isError === true
      && !compactBoundary && !summaryRequests.some(Boolean);
  } else {
    // The client sends an unrelated 400's turn once more (2.1.296 without thinking.display, 2.1.322 as it was), and that
    // is an ordinary turn: the proof is that no summary is asked for and no compact boundary is written.
    pass = equals([200, 400, 200]) && done && !compactBoundary && !summaryRequests.some(Boolean);
  }
  return { mode, pass: pass && !timedOut, replies, summaryRequests, compactBoundary, clientExit: exit, timedOut };
}

async function main(): Promise<void> {
  const binary = process.argv[2];
  if (!binary) throw new Error("usage: bun tools/probes/claude-code-compaction.ts /absolute/path/to/claude");
  const client = realpathSync(binary);
  const script = realpathSync(fileURLToPath(import.meta.url));
  const scenario = process.argv[3] as Mode | undefined;
  if (process.argv[4] === "--isolated" && scenario && modes.includes(scenario)) {
    console.log(JSON.stringify(await isolated(client, scenario, Number(process.argv[5]))));
    return;
  }
  const digest = createHash("sha256").update(readFileSync(client)).digest("hex");
  const checks = modes.map((mode) => {
    const run = runIsolated<Result>(script, client, mode, timeoutMs);
    return "error" in run ? { mode, pass: false, ...run } : run;
  });
  const pass = checks.every((check) => check.pass);
  console.log(JSON.stringify({ client_sha256: digest, verdict: pass ? "PASS" : "FAIL",
    loopback_only: true, checks }, null, 2));
  if (!pass) process.exitCode = 1;
}

await main();
