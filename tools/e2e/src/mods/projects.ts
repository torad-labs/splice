// bun tools/e2e/src/mods/projects.ts app/build/libs/app-all.jar
// A trusted project's .splice/ has the powers of ~/.splice/ for that project's sessions: tools at the CLI and
// Desktop doors, ui:// views, rows, turn hooks, archive routes and its own MCP server records. An untrusted folder
// gets nothing. Runs a packaged daemon on loopback, the kernel socket witness included. No real client login.
import assert from "node:assert/strict";
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, readlinkSync, realpathSync, renameSync, symlinkSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import type { ModManifest } from "../../../../mods/contract/index.ts";
import { freePort } from "../../../lib/testing/ports.ts";
import { writeText } from "../../../console-own/home.ts";
import { FolderMcp, makeJar, prepareMcp } from "./folder-fixtures.ts";
import { ModRun, SECRET_HEADERS, until } from "./run.ts";

const desktop = "scratch-desktop-key-for-projects";
const session = (name: string) => "folder-" + name;
const offered = (name: string, tool = "probe") => "mcp__project_" + name + "__" + tool;

/** Stands in for Claude Code: registers itself as Claude Code does, then sends one door turn or holds its seat. */
async function client(): Promise<void> {
  const [home, url, name, asked, caller, model, claim, hold] = Bun.argv.slice(3) as string[];
  const id = hold ? "held-" + name : session(name!);
  const file = join(home!, ".claude/sessions", process.pid + ".json");
  // The registration Claude Code writes: on macOS its domain is darwin and its start time is ps lstart in UTC.
  const linux = process.platform === "linux";
  const pidDomain = linux
    ? "linux:" + readFileSync("/etc/machine-id", "utf8").trim() + ":" + readlinkSync("/proc/self/ns/pid")
    : "darwin";
  const stat = linux ? readFileSync("/proc/self/stat", "utf8") : "";
  const procStart = linux
    ? stat.slice(stat.lastIndexOf(")") + 1).trim().split(" ")[19]
    : Bun.spawnSync(["/bin/ps", "-o", "lstart=", "-p", String(process.pid)], { env: { ...process.env, LC_ALL: "C", TZ: "UTC" } })
      .stdout.toString().trim();
  const cwd = process.cwd();
  writeFileSync(file, JSON.stringify({ pid: process.pid, sessionId: id, procStart, pidDomain, cwd, updatedAt: Date.now() }), { mode: 0o600 });
  if (hold) {
    console.log("HELD");
    await new Promise(() => {});
  }
  const authorization = caller === "desktop" ? "Bearer " + desktop : SECRET_HEADERS.authorization;
  const res = await fetch(url + "/door/v1/messages", {
    method: "POST", headers: {
      authorization, "content-type": "application/json", "x-claude-code-session-id": claim || id,
      "anthropic-version": "2023-06-01",
    },
    body: JSON.stringify({
      model, max_tokens: 2048, stream: true, metadata: { user_id: JSON.stringify({ session_id: id }) },
      messages: [{ role: "user", content: "SCENARIO:project PROBE:" + asked }],
      tools: [{ name: "client_tool", description: "Scratch tool", input_schema: { type: "object" } }],
    }),
  });
  const text = await res.text();
  assert.equal(res.status, 200, text);
  const frames = text.split("\n").filter(s => s.startsWith("data: ")).map(s => JSON.parse(s.slice(6)));
  assert.equal(frames.at(-1)?.type, "message_stop", text);
  console.log(frames.map(f => f.delta?.text ?? "").join(""));
  renameSync(file, join(home!, "ended-" + process.pid));
}

/** A project mod using every power a global mod has: a model tool, turn hooks, its store, rows and a view, and the
 *  project's own files. `heard` answers which sessions' turns it observed and what it read in its project. */
function makeProjectMod(run: ModRun, name: string, generation: number): string {
  const root = mkdtempSync(join(run.home.root, "project-"));
  writeText(join(root, ".splice-mod/mod.json"), JSON.stringify({
    name, version: `${generation}.0.0`, description: "Scratch project mod.", surfaces: ["console", "desktop"],
    capabilities: ["answer-tools", "watch-turns", "add-rows", "draw-ui"], tools: ["probe", "heard"],
    views: [{ uri: `ui://${name}/view`, name: "View", file: "view.html" }],
  } satisfies ModManifest));
  for (const tool of ["probe", "heard"]) {
    writeText(join(root, `tools/${tool}.md`), `Scratch ${tool} tool.`);
    writeText(join(root, `tools/${tool}.json`), JSON.stringify({ type: "object", properties: {}, additionalProperties: false }));
  }
  writeText(join(root, "view.html"), `<!doctype html><title>${name}</title><p>${name} view</p>`);
  writeText(join(root, "hooks/hooks.json"), JSON.stringify({ modules: ["./register.ts"] }));
  writeText(join(root, "hooks/register.ts"), `
const NAME = ${JSON.stringify(name)};
export function register(on) {
  on("turn.start", async ($, e) => {
    const heard = (await $.store.get("heard")) ?? [];
    if (!heard.includes(e.session)) await $.store.set("heard", [...heard, e.session]);
  });
  on("tool.call", { server: NAME, tool: "probe" }, async (_, e) =>
    ({ content: [{ type: "text", text: ${generation} + ":" + e.session }] }));
  on("tool.call", { server: NAME, tool: "heard" }, async ($) => {
    const heard = ((await $.store.get("heard")) ?? []).slice().sort().join("|");
    const marker = (await Bun.file(process.env.SPLICE_PROJECT_ROOT + "/marker.txt").text()).trim();
    return { content: [{ type: "text", text: heard + ":" + marker }] };
  });
  on("sessions.list", async ($, e, next) => {
    const rows = await next(e);
    return [...rows, ...rows.map(row => ({
      id: NAME + ":" + row.id, kind: "probe", mod: NAME, parent: row.id, title: "probe row", status: "working",
    }))];
  });
}
`);
  return root;
}

async function exercise(artifact: string): Promise<void> {
  const run = new ModRun(await freePort());
  const home = run.home.root;
  const project = (name: string) => join(home, name);
  const folder = (name: string) => join(project(name), ".splice/mods");
  const trust = (...names: string[]) => writeFileSync(join(home, ".claude.json"), JSON.stringify({
    projects: Object.fromEntries(names.map(name => [project(name), { hasTrustDialogAccepted: true }])),
  }), { mode: 0o600 });
  const held: { kill(): void }[] = [];
  try {
    await run.prepare(artifact);
    mkdirSync(join(home, ".claude/sessions"), { recursive: true, mode: 0o700 });
    for (const dir of [home, join(home, ".claude"), join(home, ".claude/sessions")]) chmodSync(dir, 0o700);
    writeFileSync(join(run.home.state, "desktop.json"), '{"on":true}', { mode: 0o600 });
    writeFileSync(join(run.home.state, "desktop-key"), desktop, { mode: 0o600 });
    for (const name of ["alpha", "beta", "untrusted"]) {
      mkdirSync(folder(name), { recursive: true });
      writeText(join(project(name), "marker.txt"), "marker-" + name);
      renameSync(makeProjectMod(run, name, 1), join(folder(name), name));
      renameSync(makeJar(run, name + "jar", 1), join(folder(name), "probe.jar"));
      writeText(join(project(name), `.splice/mcp-services/${name}srv.json`),
        JSON.stringify({ server: { command: "scratch-mcp-server", args: ["server.js"] } }));
    }
    trust("alpha", "beta");
    const fixture = join(home, ".local/share/claude/versions/2.1.0");
    mkdirSync(join(fixture, ".."), { recursive: true });
    copyFileSync(process.execPath, fixture);
    chmodSync(fixture, 0o700);
    symlinkSync(fixture, join(run.home.state, "claude-unwrapped"));
    const { pid } = await run.start();
    await prepareMcp(run);
    const list = await fetch(run.daemon.url + "/door/v1/models", { headers: { authorization: SECRET_HEADERS.authorization } });
    const rows = await list.json() as { data: { id: string }[] };
    const model = rows.data.find(m => m.id.includes("mock-chat"))!.id;
    const spawn = (name: string, args: string[], binary = fixture) => Bun.spawn([binary, import.meta.path, "client", home,
      run.daemon.url, name, ...args], { env: run.env, cwd: project(name), stdout: "pipe", stderr: "inherit" });
    async function turn(name: string, tool = "", claim = "", binary = fixture) {
      const child = spawn(name, [tool, name === "beta" ? "desktop" : "cli", model, claim], binary);
      const output = (await new Response(child.stdout).text()).trim();
      assert.equal(await child.exited, 0);
      console.log(name, tool || "list", output);
      return output;
    }
    async function hold(name: string) {
      const child = spawn(name, ["", "cli", model, "", "hold"]);
      held.push(child);
      const reader = child.stdout.getReader();
      assert.equal(new TextDecoder().decode((await reader.read()).value).trim(), "HELD");
    }

    console.log("1. Tools at the CLI (alpha) and Desktop (beta) doors, from the project's mod and archive.");
    for (const name of ["alpha", "beta"]) {
      const all = [offered(name), offered(name, "heard"), offered(name + "jar")].sort().join(",");
      assert.equal(await turn(name), "OFFERED: " + all);
      for (const tool of [offered(name), offered(name + "jar")]) {
        assert.equal(await turn(name, tool), "PEERS: 1:" + session(name));
      }
    }

    console.log("2. Turn hooks and the mod's own project: each mod heard only its project's session.");
    for (const name of ["alpha", "beta"]) {
      assert.equal(await turn(name, offered(name, "heard")), `PEERS: ${session(name)}:marker-${name}`);
    }

    console.log("3. An untrusted folder, a non-client process and a borrowed session get nothing.");
    assert.equal(await turn("untrusted"), "OFFERED:");
    assert.equal(await turn("alpha", "", "", process.execPath), "OFFERED:");
    assert.equal(await turn("alpha", "", session("beta")), "OFFERED:");
    const mods = (await run.mods()).map(mod => mod.name);
    assert.ok(mods.includes("alpha") && mods.includes("beta"), "project mods listed: " + mods.join(","));
    assert.ok(!mods.includes("untrusted"), "an untrusted project's mod must not run");

    console.log("4. Archive routes: a trusted project's route answers; an untrusted one's does not exist.");
    assert.equal((await run.daemon.api("/api/folder-fixture/alphajar")).status, 201);
    assert.equal((await run.daemon.api("/api/folder-fixture/untrustedjar")).status, 404);

    console.log("5. ui:// views on the project mod's own MCP server.");
    const views = await FolderMcp.open(run, "alpha", {}, ["probe", "heard"]);
    assert.match(await views.view("ui://alpha/view"), /alpha view/);
    const archive = await FolderMcp.open(run, "alphajar");
    await archive.probe(1);

    console.log("6. Rows: each project mod lists rows only under its own project's live sessions.");
    for (const name of ["alpha", "beta", "untrusted"]) await hold(name);
    const expected = ["alpha", "beta"].map(name => `${name}:held-${name}`);
    const listed = await until("project mod rows", async () => {
      const response = await run.daemon.api("/api/sessions?kind=all");
      const body = await response.json() as { rows: { id: string; mod?: string; parent?: string }[] };
      const ours = body.rows.filter(row => row.mod === "alpha" || row.mod === "beta");
      return expected.every(id => ours.some(row => row.id === id)) ? ours : undefined;
    });
    assert.deepEqual(listed.map(row => row.id).sort(), expected, "one row for each trusted project");
    for (const row of listed) assert.equal(row.parent, "held-" + row.mod, JSON.stringify(row));

    console.log("7. The project's own MCP server record joins its folder's plan, one shared copy per folder.");
    const census = await (await run.daemon.api("/api/mcp")).text();
    console.log(census.slice(0, 4000));
    const plans = (JSON.parse(census) as { plans?: { folder: string; servers: { name: string; class?: string }[] }[] }).plans ?? [];
    const foldersOf = (server: string) =>
      plans.flatMap(plan => plan.servers.filter(s => s.name === server).map(() => plan.folder));
    for (const name of ["alpha", "beta"]) {
      assert.deepEqual(foldersOf(name + "srv"), [realpathSync(project(name))], `${name}'s server is planned once, in its own folder`);
    }
    assert.deepEqual(foldersOf("untrustedsrv"), [], "an untrusted folder's record must not be planned");

    console.log("8. A replacement takes over; a broken one keeps the last good generation.");
    const ts = join(folder("alpha"), "alpha/hooks/register.ts");
    renameSync(join(makeProjectMod(run, "alpha", 2), "hooks/register.ts"), ts);
    await until("generation 2", async () => (await turn("alpha", offered("alpha"))) === "PEERS: 2:folder-alpha" || undefined);
    writeFileSync(ts, 'export function register() { throw new Error("broken project fixture"); }');
    // An immediate generation 2 might just predate detection. Require evidence that the save was seen and refused.
    await until("the broken replacement refused", () => run.log("alpha").includes("broken project fixture") || undefined);
    assert.equal(await turn("alpha", offered("alpha")), "PEERS: 2:folder-alpha");

    console.log("9. Withdrawing trust withdraws the project's extensions.");
    trust("beta");
    assert.equal(await turn("alpha"), "OFFERED:");
    await until("alpha's mod withdrawn", async () =>
      (await run.mods()).some(mod => mod.name === "alpha") ? undefined : true);
    assert.equal((await run.daemon.api("/api/folder-fixture/alphajar")).status, 404);
    assert.equal((await run.health()).pid, pid);
    for (const child of held) child.kill();
    await run.stop();
    console.log("PASS: a trusted project's .splice/ has the powers of ~/.splice/, and an untrusted one has none.");
  } catch (error) {
    console.error(run.bootLog().split("\n").filter(line => /project|mods|folder/.test(line)).slice(-30));
    throw error;
  } finally {
    for (const child of held) child.kill();
    await run.cleanup();
  }
}

if (Bun.argv[2] === "client") await client();
else await exercise(resolve(Bun.argv[2]!));
