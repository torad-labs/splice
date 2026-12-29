// NEW: V4-444 — re-runnable local proof that a Claude Code version takes the console's note on its inbox socket.
// Run with: bun tools/probes/claude-code-peer-note.ts /absolute/path/to/claude
// The client runs under bwrap --unshare-net with a fake backend inside the same sandbox: no provider traffic or real key is possible.
// It is started with --messaging-socket-path, the frame in the PeerNoteFrameTest fixture is written to that socket, and the proof is the
// client's NEXT model request: it must carry the note, wrapped as another session's message. A second arm sends the same frame with a
// type the client has no handler for and must see nothing arrive, so a pass cannot come from the client reading the note some other way.
// That arm then asks for one more turn: a client that died or hung on the frame did not show that it ignores it.
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, realpathSync } from "node:fs";
import { createServer } from "node:http";
import { createConnection } from "node:net";
import { dirname } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { recordHandledError } from "../gate/src/lib/handled-error";
import { answer, answerMessage, follow, hostEnv, listen, requestJson, runIsolated } from "./claude-code-fixture";

type Arm = "accepted" | "mutant";
type Result = { arm: Arm; pass: boolean; socketAppeared: boolean; firstTurn: boolean; wrote: boolean; controlTurn: boolean; requests: number;
  noteInSecondRequest: boolean; clientExit: number | null; timedOut: boolean };

const FIXTURE = "features/sessions/src/test/resources/splice/sessions/note/peer-note-frame.jsonl";
const MARKER = "PROBE-NOTE-7f3a";
const arms: Arm[] = ["accepted", "mutant"];
const timeoutMs = 60_000;
const wait = (ms: number): Promise<void> => new Promise((resolve) => setTimeout(resolve, ms));

function frameFor(arm: Arm, repo: string): string {
  const frame = readFileSync(repo + "/" + FIXTURE, "utf8");
  if (!frame.includes('"type":"user"') || !frame.includes(MARKER)) throw new Error("the frame fixture no longer has the shape this probe sends");
  return arm === "accepted" ? frame : frame.replace('"type":"user"', '"type":"note"');
}

async function isolated(client: string, arm: Arm, repo: string): Promise<Result> {
  const bodies: string[] = [];
  const server = createServer(async (request, response) => {
    const body = await requestJson(request, "probe.peer-note.request-json");
    if (request.url?.startsWith("/v1/messages/count_tokens")) return answer(response, 200, JSON.stringify({ input_tokens: 100 }));
    if (!request.url?.startsWith("/v1/messages")) return answer(response, 404, JSON.stringify({ type: "error", error: { type: "not_found_error", message: "local fixture only" } }));
    bodies.push(JSON.stringify(body.messages ?? []));
    answerMessage(response, body, bodies.length, bodies.length === 1 ? "READY" : "DONE");
  });
  const port = await listen(server);
  const dir = "/tmp/cc-socks-peer-note";
  mkdirSync(dir, { mode: 0o700, recursive: true });
  const socket = dir + "/inbox.sock";
  const env: NodeJS.ProcessEnv = {
    ...hostEnv(),
    ANTHROPIC_BASE_URL: "http://127.0.0.1:" + port, ANTHROPIC_API_KEY: "LOCAL_FIXTURE_PLACEHOLDER",
    HOME: "/tmp", CLAUDE_CONFIG_DIR: "/tmp/claude-peer-note-proof",
    DISABLE_TELEMETRY: "1", DISABLE_ERROR_REPORTING: "1", DISABLE_AUTOUPDATER: "1",
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
  };
  const child = spawn(client, [
    "--bare", "--safe-mode", "--strict-mcp-config", "--tools", "", "--permission-mode", "dontAsk",
    "--model", "claude-sonnet-5", "--system-prompt", "Local protocol test. Reply briefly.",
    "--messaging-socket-path", socket, "-p", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json",
  ], { cwd: "/tmp", env, stdio: ["pipe", "pipe", "pipe"] });
  const running = follow(child);
  child.stderr.resume();
  // A client that is gone shows as the turn it did not finish.
  child.stdin.on("error", (err) => recordHandledError("probe.peer-note.stdin", err));
  const results: { isError: boolean; text: string }[] = [];
  createInterface({ input: child.stdout }).on("line", (line) => {
    let event: Record<string, unknown>;
    try {
      event = JSON.parse(line);
    } catch (err) {
      if (!(err instanceof SyntaxError)) throw err;
      recordHandledError("probe.peer-note.stdout-json", err);
      return;
    }
    if (event.type === "result") results.push({ isError: event.is_error === true, text: String(event.result ?? "") });
  });
  const say = (content: string) => child.stdin.write(JSON.stringify({ type: "user", message: { role: "user", content } }) + "\n");
  const until = async (happened: () => boolean, ms: number): Promise<boolean> => {
    for (let waited = 0; waited < ms && !happened() && !running.ended(); waited += 100) await wait(100);
    return happened();
  };
  say("Say READY and stop.");
  const socketAppeared = await until(() => existsSync(socket), 10_000);
  // The first turn has to finish before the inbox is idle enough to take a message between turns.
  const firstTurn = await until(() => results.length > 0, 15_000) && results[0]?.isError === false;
  let wrote = false;
  if (socketAppeared && firstTurn) {
    const frame = frameFor(arm, repo);
    await new Promise<void>((resolve) => {
      const connection = createConnection(socket, () => connection.end(frame, () => { wrote = true; resolve(); }));
      connection.on("error", () => resolve());
    });
  }
  await until(() => bodies.length > 1, arm === "accepted" ? 15_000 : 8_000);
  let controlTurn = false;
  if (arm === "mutant" && wrote) {
    const before = results.length;
    say("Say DONE and stop.");
    await until(() => results.length > before, 15_000);
    const control = results[before];
    controlTurn = control?.isError === false && control.text.includes("DONE");
  }
  await wait(1_000);
  child.stdin.end();
  const { exit: clientExit, timedOut } = await running.end(5_000);
  await new Promise<void>((resolve) => server.close(() => resolve()));
  const second = bodies[1] ?? "";
  const noteInSecondRequest = second.includes(MARKER) && second.includes("cross-session-message");
  const pass = wrote && (arm === "accepted" ? noteInSecondRequest
    : controlTurn && !timedOut && !bodies.slice(1).some((body) => body.includes(MARKER)));
  return { arm, pass, socketAppeared, firstTurn, wrote, controlTurn, requests: bodies.length, noteInSecondRequest, clientExit, timedOut };
}

async function main(): Promise<void> {
  const binary = process.argv[2];
  if (!binary) throw new Error("usage: bun tools/probes/claude-code-peer-note.ts /absolute/path/to/claude");
  const client = realpathSync(binary);
  const script = realpathSync(fileURLToPath(import.meta.url));
  const repo = dirname(dirname(dirname(script)));
  const arm = process.argv[3] as Arm | undefined;
  if (process.argv[4] === "--isolated" && arm && arms.includes(arm)) {
    console.log(JSON.stringify(await isolated(client, arm, repo)));
    return;
  }
  const digest = createHash("sha256").update(readFileSync(client)).digest("hex");
  const checks = arms.map((each) => {
    const run = runIsolated<Result>(script, client, each, timeoutMs);
    return "error" in run ? { arm: each, pass: false, ...run } : run;
  });
  const pass = checks.every((check) => check.pass);
  console.log(JSON.stringify({ client_sha256: digest, verdict: pass ? "PASS" : "FAIL", loopback_only: true, checks }, null, 2));
  if (!pass) process.exitCode = 1;
}

await main();
