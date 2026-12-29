// A made-up `java -jar splice.jar daemon` for the probes' own tests: the health answer, launch recipes, saved transcripts
// and heads that the probes ask a daemon for. Its first argument is "sound" or what is wrong with it:
//   loses-originals      it moves a session to another head without keeping the original transcript
//   dies-behind-a-stall  its ports take connections and never answer, and the daemon itself is killed
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";

interface Head { port: number; pinned_model: string; claude: { config_dir: string } }
interface Config {
  daemon: { control_port: number; state_dir?: string };
  providers: Record<string, { base_url: string; models: { id: string; context_window: number }[] }>;
  heads: Record<string, Head>;
}

const behaviour = process.argv[2];
const config = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG!, "utf8")) as unknown as Config;
const state = config.daemon.state_dir ?? process.env.SPLICE_STATE_DIR!;
const provider = Object.values(config.providers)[0]!;
const heads = Object.values(config.heads);
const ports = [config.daemon.control_port, ...heads.map((head) => head.port)];

function write(file: string, text: string): void {
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, text);
}

/** The recipe of a launch on [head]; one that resumes a session brings its transcript over from the first head. */
function launch(head: Head, args: string[], cwd: string): Response {
  const session = args[1];
  if (session !== undefined) {
    const name = join(cwd.replaceAll("/", "-"), `${session}.jsonl`);
    const from = heads[0]!;
    const original = readFileSync(join(from.claude.config_dir, "projects", name), "utf8");
    if (behaviour !== "loses-originals") write(join(state, "transcript-originals", name), original);
    write(join(head.claude.config_dir, "projects", name), original.replaceAll(from.pinned_model, head.pinned_model));
  }
  const window = provider.models.find((model) => model.id === head.pinned_model)!.context_window;
  return Response.json({ unset: [], argv: ["claude", ...args], env: {
    CLAUDE_CONFIG_DIR: head.claude.config_dir, ANTHROPIC_MODEL: head.pinned_model, ANTHROPIC_BASE_URL: provider.base_url,
    ANTHROPIC_AUTH_TOKEN: "stand-in-turn-key", CLAUDE_CODE_MAX_CONTEXT_TOKENS: String(window) } });
}

async function answer(request: Request): Promise<Response> {
  const { pathname } = new URL(request.url);
  if (pathname === "/health") return Response.json({ ok: true, readyHeads: heads.length });
  const body = await request.json() as { args: string[]; cwd: string };
  if (pathname.startsWith("/launch/")) return launch(config.heads[pathname.slice("/launch/".length)]!, body.args, body.cwd);
  const reply = await fetch(`${provider.base_url}/chat/completions`, { method: "POST", body: JSON.stringify(body) });
  return new Response(await reply.text(), { status: reply.status, headers: { "content-type": "application/json" } });
}

if (behaviour === "dies-behind-a-stall") {
  // The ports belong to a process of their own, so they stay taken when the daemon is gone. It ends by itself, later than
  // the 30 s the tool-overflow probe waits for its daemon.
  const holder = Bun.spawn([process.execPath, "-e", `
    const { createServer } = require("node:net");
    const ports = ${JSON.stringify(ports)};
    let open = 0;
    for (const port of ports) createServer(() => {}).listen(port, "127.0.0.1", () => { if (++open === ports.length) console.log("open"); });
    setTimeout(() => process.exit(), 40_000);
  `], { stdio: ["ignore", "pipe", "ignore"] });
  await holder.stdout.getReader().read();
  setTimeout(() => process.kill(process.pid, "SIGKILL"), 1_000);
} else {
  write(join(state, "mgmt-key"), "stand-in-key");
  for (const port of ports) Bun.serve({ hostname: "127.0.0.1", port, fetch: answer });
}
