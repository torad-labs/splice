import assert from "node:assert/strict";
import { chmodSync, mkdtempSync } from "node:fs";
import { join } from "node:path";
import type { ModManifest, ToolDefinition, ToolResult } from "../../../../mods/contract/index.ts";
import { writeText } from "../../../console-own/home.ts";
import type { ModRun } from "./run.ts";

// Both packages expose exactly the same probe. A held probe can reach only the harness's loopback gate,
// never an address from tool input. Build outside both watched trees, then let the caller publish by rename.
function tool(root: string): void {
  writeText(join(root, "tools/probe.md"), "Report the package generation and MCP session.");
  writeText(join(root, "tools/probe.json"), JSON.stringify({
    type: "object", properties: { hold: { type: "boolean" } }, additionalProperties: false,
  }));
}

export function makeTs(run: ModRun, name: string, generation: number, gatePort?: number): string {
  const root = mkdtempSync(join(run.home.root, "ts-"));
  writeText(join(root, ".splice-mod/mod.json"), JSON.stringify({
    name, version: `${generation}.0.0`, description: "Scratch MCP probe.", surfaces: ["console", "desktop"],
    capabilities: ["answer-tools"], tools: ["probe"],
  } satisfies ModManifest));
  tool(root);
  writeText(join(root, "hooks/hooks.json"), JSON.stringify({ modules: ["./register.ts"] }));
  writeText(join(root, "hooks/register.ts"), `
export function register(on) {
  on("tool.call", { server: ${JSON.stringify(name)}, tool: "probe" }, async (_, event) => {
    if (event.arguments.hold) {
      const response = await fetch("http://127.0.0.1:${gatePort ?? 0}/ts");
      if (await response.text() !== "release") throw new Error("gate failed");
    }
    const generation: number = ${generation};
    return { content: [{ type: "text", text: generation + ":" + event.session }] };
  });
}
`);
  return root;
}

export function makeJar(run: ModRun, name: string, generation: number, gatePort?: number): string {
  const root = mkdtempSync(join(run.home.root, "java-"));
  const classes = join(root, "classes");
  const mode = join(classes, "splice-modes", name);
  const jar = join(root, "probe.jar");
  writeText(join(classes, "META-INF/services/splice.modes.api.Mode"), "fixture.Probe\n");
  writeText(join(classes, "splice-modes/index"), name + "\n");
  writeText(join(mode, "mode.toml"), `name = "${name}"
summary = "Scratch MCP probe ${generation}"
server = "${name}"
handler = "fixture.Probe"
kind = "mcp"
on = true
tools = ["probe"]
`);
  tool(mode);
  writeText(join(root, "Probe.java"), `package fixture;
import java.io.IOException;
import java.net.URI;
import splice.modes.api.*;

public final class Probe implements Mode {
    @Override public java.util.List<ModeRoute> getRoutes() {
        return java.util.List.of(new ModeRoute("GET", "/api/folder-fixture/${name}",
            request -> new ModeResponse(200 + ${generation}, kotlinx.serialization.json.JsonNull.INSTANCE)));
    }
    @Override public ModeAnswer answer(ModeCall call) {
        if ("true".equals(String.valueOf(call.getInput().get("hold")))) {
            try (var in = URI.create("http://127.0.0.1:${gatePort ?? 0}/jar").toURL().openStream()) {
                if (!"release".equals(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)))
                    return new ModeAnswer.Error("gate failed");
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        }
        return new ModeAnswer.Text("${generation}:" + call.getSession().getId());
    }
}
`);
  // Compile against the actual package, not a source-tree API or a separately built SDK.
  for (const [command, ...args] of [
    ["javac", "-proc:none", "--release", "21", "-classpath", run.home.jar, "-d", classes, "Probe.java"],
    ["jar", "--create", "--file", jar, "-C", classes, "."],
  ] as const) {
    const exe = Bun.which(command);
    assert.ok(exe, `requires JDK 21 (${command})`);
    const child = Bun.spawnSync([exe, ...args], { cwd: root, env: run.env });
    assert.equal(child.exitCode, 0, child.stderr.toString());
  }
  chmodSync(jar, 0o600);
  return jar;
}

export async function prepareMcp(run: ModRun): Promise<void> {
  // The packaged JVM need not start a native hub, so boot alone may not mint the scratch access key.
  const response = await run.daemon.api("/api/mcp/access-key/rotate", { method: "POST", body: "{}" });
  await response.body?.cancel();
  assert.equal(response.status, 200, "rotate scratch MCP key");
}

export class FolderMcp {
  private id = 0;
  private session?: string;

  private constructor(private readonly url: string, private readonly headers: Headers) {}

  static async open(
    run: ModRun, name: string, extraHeaders: Record<string, string> = {}, tools = ["probe"],
  ): Promise<FolderMcp> {
    const key = (await Bun.file(join(run.home.state, "mcp-hub/access-key")).text()).trim();
    const headers = new Headers({
      ...extraHeaders, authorization: `Bearer ${key}`,
      accept: "application/json", "content-type": "application/json",
    });
    const client = new FolderMcp(run.daemon.url + "/mcp/" + name, headers);
    const init = await client.rpc<{ protocolVersion: string; serverInfo: { name: string } }>("initialize", {
      protocolVersion: "2025-11-25", capabilities: {}, clientInfo: { name: "folders", version: "1" },
    });
    assert.equal(init.serverInfo.name, name);
    headers.set("mcp-protocol-version", init.protocolVersion);
    const ack = await client.post({ method: "notifications/initialized" });
    await ack.body?.cancel();
    assert.equal(ack.status, 202);
    const list = await client.rpc<{ tools: ToolDefinition[] }>("tools/list", {});
    assert.deepEqual(list.tools.map(t => t.name).sort(), [...tools].sort());
    return client;
  }

  private post(message: object): Promise<Response> {
    return fetch(this.url, {
      method: "POST", headers: this.headers, body: JSON.stringify({ jsonrpc: "2.0", ...message }),
      redirect: "error", signal: AbortSignal.timeout(30_000),
    });
  }

  private async rpc<T>(method: string, params: object): Promise<T> {
    const id = ++this.id;
    const response = await this.post({ id, method, params });
    assert.equal(response.status, 200, `${this.url} ${method}: HTTP ${response.status}`);
    if (method === "initialize") {
      const token = response.headers.get("mcp-session-id");
      assert.ok(token, "MCP session missing");
      this.headers.set("mcp-session-id", token);
    }
    const message = await response.json() as { id: number; result: T; error?: { message: string } };
    assert.equal(message.id, id);
    assert.equal(message.error, undefined, message.error?.message ?? method);
    return message.result;
  }

  async generation(hold = false): Promise<number> {
    const result = await this.rpc<ToolResult>("tools/call", { name: "probe", arguments: { hold } });
    const first = result.content[0];
    assert.ok(first?.type === "text");
    assert.ok(!result.isError, first.text);
    const answer = /^(\d+):(.+)$/.exec(first.text);
    assert.ok(answer && answer[2] !== "undefined", "probe did not receive an MCP session");
    // Java sees the transport ID; the TS host receives a stable identity derived from it, not the proof.
    this.session ??= answer[2];
    assert.ok(answer[2] === this.session, "MCP identity changed without a new initialize");
    return Number(answer[1]);
  }

  /** The text of one declared `ui://` view, read the way an MCP Apps host reads it. */
  async view(uri: string): Promise<string> {
    const listed = await this.rpc<{ resources: { uri: string }[] }>("resources/list", {});
    assert.ok(listed.resources.some(row => row.uri === uri), `${this.url} lists no ${uri}`);
    const read = await this.rpc<{ contents: { uri: string; text: string }[] }>("resources/read", { uri });
    assert.equal(read.contents[0]?.uri, uri, `${this.url} answered another resource`);
    return read.contents[0]!.text;
  }

  async probe(expected: number, hold = false): Promise<void> {
    assert.equal(await this.generation(hold), expected, `wrong generation at ${this.url}`);
  }

  async removed(): Promise<void> {
    const response = await this.post({ id: ++this.id, method: "tools/call", params: { name: "probe", arguments: {} } });
    await response.body?.cancel();
    // A withdrawn in-process server falls through to the hosted transport (no matching session/admission).
    assert.ok([404, 503].includes(response.status), `${this.url} after removal: HTTP ${response.status}`);
  }
}
