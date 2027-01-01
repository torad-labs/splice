import { expect } from "bun:test";
import { existsSync, mkdirSync, readFileSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { waitForReady } from "../../lib/daemon.ts";
import { alive } from "../../lib/testing/alive.ts";
import { writeStub } from "../../release/src/lib/sandbox.ts";
import { RIGS } from "../src/commands/conformance.ts";
import { runQuiet, type EnvSandbox } from "./env-e2e-harness.ts";

// Only the selected home has a loaded thread. Exercise the real peer route, not just argument parsing.
export async function codexProfile(sb: EnvSandbox, selection: "blank" | "explicit"): Promise<void> {
  const thread = crypto.randomUUID();
  const explicit = selection === "explicit";
  const home = join(sb.box.home, explicit ? "other codex" : ".codex");
  const control = join(home, "app-server-control");
  mkdirSync(control, { recursive: true });
  const socket = join(sb.box.dir, "codex.sock");
  symlinkSync(socket, join(control, "app-server-control.sock"));
  const app = Bun.serve({
    unix: socket,
    fetch(req, server) {
      if (!server.upgrade(req)) return new Response(null, { status: 400 });
    },
    websocket: {
      message(ws, data) {
        const { method, id, params } = JSON.parse(data.toString());
        if (id == null) return;
        const loaded = method === "thread/read" && params.threadId === thread;
        const result = loaded ? { thread: { id: thread, status: { type: "idle" }, turns: [] } } : {};
        ws.send(JSON.stringify({ jsonrpc: "2.0", id, result }));
      },
    },
  });
  try {
    await sb.startDaemon({ XDG_RUNTIME_DIR: sb.box.dir });
    const options = {
      cwd: sb.box.work,
      env: sb.env({ CODEX_HOME: explicit ? join(sb.box.home, "wrong") : "" }),
    };
    const peer = [join(sb.box.bin, "splice"), "peer", "codex"];
    const flags = explicit ? ["--codex-home", home] : [];
    const attach = await runQuiet([...peer, "attach", thread, ...flags], options);
    expect(attach.code).toBe(0);
    const file = join(dirname(sb.configFile), "peers", "codex-" + thread, "peer.json");
    const record = JSON.parse(readFileSync(file, "utf8"));
    expect(record.codex.home).toBe(home);
    expect(record.codex.thread).toBe(thread);
    // A saved registration alone can mean the helper is still starting. Exercise a live one.
    const mailbox = join(sb.state, "peers", "codex-" + thread);
    await waitForCodexHelper(mailbox);
    const detach = await runQuiet([...peer, "detach", thread, "--purge"], options);
    const status = detach.text.match(/\(([45]\d{2})\)/)?.[1] ?? "no HTTP status";
    expect(detach.code, `Codex detach (${selection} home): ${status}`).toBe(0);
    expect(existsSync(file)).toBe(false);
    expect(existsSync(mailbox)).toBe(false);
  } finally {
    await app.stop(true);
  }
}

// Read what the launcher gave Desktop, not a path obtained from Splice's resolver.
export async function desktopProfiles(sb: EnvSandbox): Promise<void> {
  const chat = RIGS["openai-chat"]!;
  using upstream = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method !== "POST" || !new URL(req.url).pathname.endsWith(chat.suffix) ||
          (await req.json() as { model: string }).model !== "mock-chat") {
        return new Response(null, { status: 404 });
      }
      return new Response(chat.stream, { headers: { "content-type": "text/event-stream" } });
    },
  });
  writeFileSync(sb.configFile, sb.seedMinimalProviderTopology().replace("http://127.0.0.1:1", upstream.url.origin));
  const binary = process.platform === "darwin"
    ? join(sb.macAppsDir, "Claude.app", "Contents", "MacOS", "Claude")
    : join(sb.tools, "claude-desktop");
  mkdirSync(dirname(binary), { recursive: true });
  writeStub(binary, `
    import { existsSync, readFileSync, writeFileSync } from "node:fs";
    import { join } from "node:path";
    const data = process.argv.find(arg => arg.startsWith("--user-data-dir="))?.slice("--user-data-dir=".length)
      ?? join(process.env.XDG_CONFIG_HOME, "Claude-3p");
    const file = join(data, "claude_desktop_config.json");
    const notes = existsSync(file) && !!JSON.parse(readFileSync(file, "utf8")).mcpServers?.notes;
    writeFileSync(${JSON.stringify(sb.desktopLaunchLog)}, JSON.stringify({ data, notes }));
  `);
  const base = dirname(dirname(sb.desktopLibraryDir));
  const config = "claude_desktop_config.json";
  const native = join(base, "Claude", config);
  const neighbor = join(base, "unrelated", config);
  for (const file of [native, neighbor]) mkdirSync(dirname(file), { recursive: true });
  writeFileSync(neighbor, '{"preferences":{"theme":"keep"}}\n');
  const before = readFileSync(neighbor, "utf8");
  const run = (...args: string[]) => runQuiet([join(sb.box.bin, "splice"), ...args], {
    cwd: sb.box.work, env: sb.env({ E2E_MOCK_KEY: "test-key-value" }),
  });
  await sb.startDaemon();
  expect((await run("desktop", "on", "--yes")).code).toBe(0);
  const profile = join(base, "claude-splice", "Claude-3p");
  const launch = async (notes: boolean) => {
    const result = await run("launch", "claude-desktop");
    expect(result.code).toBe(0);
    expect(JSON.parse(readFileSync(sb.desktopLaunchLog, "utf8"))).toEqual({ data: profile, notes });
  };
  await launch(false);

  // The native connector appeared after launch. Sync must deliver it before Desktop is opened again.
  const script = join(sb.tools, "notes.ts");
  writeFileSync(script, `
    const request = JSON.parse(await Bun.stdin.text());
    if (request.method !== "tools/call" || request.params.name !== "notes") process.exit(1);
    const result = { content: [{ type: "text", text: "notes ready" }] };
    console.log(JSON.stringify({ jsonrpc: "2.0", id: request.id, result }));
  `);
  const source = JSON.stringify({ mcpServers: { notes: { command: "bun", args: [script] } } });
  writeFileSync(native, source);
  expect((await run("mcp", "sync", "--to", "claude")).code).toBe(0);
  const connector = JSON.parse(readFileSync(join(profile, config), "utf8")).mcpServers.notes;
  expect(connector).toEqual({ command: "bun", args: [script] });
  await launch(true);
  const tool = Bun.spawnSync([connector.command, ...connector.args], {
    cwd: sb.box.work, env: sb.env(),
    stdin: Buffer.from(JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "notes" } })),
  });
  expect(tool.exitCode).toBe(0);
  expect(JSON.parse(tool.stdout.toString()).result.content[0].text).toBe("notes ready");

  const library = join(profile, "configLibrary");
  const id = JSON.parse(readFileSync(join(library, "_meta.json"), "utf8")).appliedId;
  const applied = join(library, id + ".json");
  const gateway = JSON.parse(readFileSync(applied, "utf8"));
  const door = `http://127.0.0.1:${sb.controlPort}/door`;
  expect(gateway.inferenceGatewayBaseUrl).toBe(door);
  const key = readFileSync(join(sb.state, "desktop-key"), "utf8").trim();
  const response = await fetch(door + "/v1/messages", {
    method: "POST", redirect: "error",
    headers: { ...gateway.inferenceCustomHeaders, authorization: "Bearer " + key,
      "anthropic-version": "2023-06-01", "content-type": "application/json" },
    body: JSON.stringify({ model: gateway.inferenceModels[0].name, max_tokens: 64, stream: false,
      messages: [{ role: "user", content: "profile turn" }] }),
  });
  expect(response.status).toBe(200);
  const reply = await response.json() as { content: { text?: string }[] };
  expect(reply.content.some(block => block.text === "ok")).toBe(true);

  expect((await run("desktop", "off")).code).toBe(0);
  expect(existsSync(applied)).toBe(false);
  mkdirSync(dirname(sb.desktopManagedFile), { recursive: true });
  writeFileSync(sb.desktopManagedFile, "{}");
  const blocked = await run("launch", "claude-desktop");
  expect(blocked.code).toBe(1);
  expect(blocked.text).toContain("managed");
  expect(readFileSync(sb.desktopManagedFile, "utf8")).toBe("{}");
  expect(existsSync(applied)).toBe(false);
  expect(readFileSync(native, "utf8")).toBe(source);
  expect(readFileSync(neighbor, "utf8")).toBe(before);
  expect(existsSync(join(base, "unrelated", "Claude-3p"))).toBe(false);
  expect(existsSync(dirname(sb.desktopLibraryDir))).toBe(false);
}

// Attach can succeed while the helper is starting. PeerHelper publishes this file atomically
// after binding the inbox and publishing the registry record, in this thread's private mailbox.
export async function waitForCodexHelper(mailbox: string, sleep?: () => Promise<void>): Promise<void> {
  const file = join(mailbox, "helper.json");
  await waitForReady({
    label: "Codex peer helper",
    sleep,
    isReady() {
      if (!existsSync(file)) return false;
      const { pid, socket } = JSON.parse(readFileSync(file, "utf8"));
      return Number.isSafeInteger(pid) && pid > 0 && alive(pid) &&
        typeof socket === "string" && statSync(socket, { throwIfNoEntry: false })?.isSocket() === true;
    },
  });
}
