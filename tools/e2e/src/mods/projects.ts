// Exercise actual packaged local doors, including the kernel socket witness. No real client login.
import assert from "node:assert/strict";
import { chmodSync, copyFileSync, mkdirSync, readFileSync, readlinkSync, renameSync, symlinkSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { freePort } from "../../../console-own/splice.ts";
import { makeJar, makeTs } from "./folder-fixtures.ts";
import { ModRun, SECRET_HEADERS } from "./run.ts";

const desktop = "scratch-desktop-key-for-projects";
const session = (name: string) => "folder-" + name;
const probe = (name: string) => "mcp__project_" + name + "__probe";

async function client(): Promise<void> {
  const [home, url, name, asked, caller, model, claim] = Bun.argv.slice(3) as string[];
  const id = session(name!);
  const file = join(home!, ".claude/sessions", process.pid + ".json");
  const pidDomain = "linux:" + readFileSync("/etc/machine-id", "utf8").trim() + ":" + readlinkSync("/proc/self/ns/pid");
  const stat = readFileSync("/proc/self/stat", "utf8");
  const procStart = stat.slice(stat.lastIndexOf(")") + 1).trim().split(" ")[19];
  const cwd = process.cwd();
  writeFileSync(file, JSON.stringify({ pid: process.pid, sessionId: id, procStart, pidDomain, cwd, updatedAt: Date.now() }), { mode: 0o600 });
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

async function exercise(artifact: string): Promise<void> {
  const run = new ModRun(await freePort());
  const home = run.home.root;
  const folder = (name: string) => join(home, name, ".splice/mods");
  const trust = (...names: string[]) => writeFileSync(join(home, ".claude.json"), JSON.stringify({
    projects: Object.fromEntries(names.map(name => [join(home, name), { hasTrustDialogAccepted: true }])),
  }), { mode: 0o600 });
  try {
    await run.prepare(artifact);
    mkdirSync(join(home, ".claude/sessions"), { recursive: true, mode: 0o700 });
    for (const dir of [home, join(home, ".claude"), join(home, ".claude/sessions")]) chmodSync(dir, 0o700);
    writeFileSync(join(run.home.state, "desktop.json"), '{"on":true}', { mode: 0o600 });
    writeFileSync(join(run.home.state, "desktop-key"), desktop, { mode: 0o600 });
    for (const name of ["alpha", "beta", "untrusted"]) {
      mkdirSync(folder(name), { recursive: true });
      const source = makeTs(run, name, 1);
      const hook = join(source, "hooks/register.ts");
      const marker = join(home, "private-marker");
      writeFileSync(marker, "must not reach a project worker");
      writeFileSync(hook, `
if (process.env.CONSOLE_OWN_STANDIN_KEY || await Bun.file(${JSON.stringify(marker)}).exists()) {
  throw new Error("host data visible");
}
const reachable = await fetch(${JSON.stringify(run.daemon.url + "/health")}).then(() => true, () => false);
if (reachable) throw new Error("host loopback visible");
` + readFileSync(hook, "utf8"));
      renameSync(source, join(folder(name), name));
      renameSync(makeJar(run, name + "jar", 1), join(folder(name), "probe.jar"));
    }
    trust("alpha", "beta");
    const fixture = join(home, ".local/share/claude/versions/2.1.0");
    mkdirSync(join(fixture, ".."), { recursive: true });
    copyFileSync(process.execPath, fixture);
    chmodSync(fixture, 0o700);
    symlinkSync(fixture, join(run.home.state, "claude-unwrapped"));
    const { pid } = await run.start();
    const list = await fetch(run.daemon.url + "/door/v1/models", { headers: { authorization: SECRET_HEADERS.authorization } });
    const rows = await list.json() as { data: {id: string}[] };
    const model = rows.data.find(m => m.id.includes("mock-chat"))!.id;
    async function turn(name: string, tool = "", claim = "", binary = fixture) {
      const child = Bun.spawn([binary, import.meta.path, "client", home, run.daemon.url, name,
        tool ? probe(tool) : "", name === "beta" ? "desktop" : "cli", model, claim], {
        env: run.env, cwd: join(home, name), stdout: "pipe", stderr: "inherit",
      });
      const output = (await new Response(child.stdout).text()).trim();
      assert.equal(await child.exited, 0);
      console.log(name, tool || "list", output);
      return output;
    }
    for (const name of ["alpha", "beta"]) {
      assert.equal(await turn(name), "OFFERED: " + [probe(name), probe(name + "jar")].sort().join(","));
      for (const tool of [name, name + "jar"]) assert.equal(await turn(name, tool), "PEERS: 1:" + session(name));
    }
    assert.equal((await run.daemon.api("/api/folder-fixture/alphajar")).status, 404);
    assert.equal(await turn("untrusted"), "OFFERED:");
    assert.equal(await turn("alpha", "", "", process.execPath), "OFFERED:");
    assert.equal(await turn("alpha", "", session("beta")), "OFFERED:");
    const ts = join(folder("alpha"), "alpha/hooks/register.ts");
    const jar = join(folder("alpha"), "probe.jar");
    renameSync(join(makeTs(run, "alpha", 2), "hooks/register.ts"), ts);
    renameSync(makeJar(run, "alphajar", 2), jar);
    for (const path of [null, ts, jar]) {
      if (path) writeFileSync(path, "broken");
      for (const tool of ["alpha", "alphajar"]) assert.equal(await turn("alpha", tool), "PEERS: 2:folder-alpha");
    }
    writeFileSync(ts, 'export function register(on) { on("mod.start", () => { throw Error("bad start"); }); }');
    assert.equal(await turn("alpha", "alpha"), "PEERS: 2:folder-alpha");
    // A valid switch to app-only is withdrawal, not a failed replacement.
    renameSync(join(makeTs(run, "alpha", 3), "hooks/register.ts"), ts);
    writeFileSync(join(folder("alpha"), "alpha/tools/probe.meta.json"), '{"ui":{"visibility":["app"]}}');
    assert.equal(await turn("alpha"), "OFFERED: " + probe("alphajar"));
    trust("beta");
    assert.equal(await turn("alpha"), "OFFERED:");
    assert.equal((await run.health()).pid, pid);
    await run.stop();
    console.log("PASS: isolated project tools through CLI and Desktop doors.");
  } catch (error) {
    console.error(run.bootLog().split("\n").filter(line => /project|worker|folder/.test(line)).slice(-20));
    throw error;
  } finally {
    await run.cleanup();
  }
}

if (Bun.argv[2] === "client") await client();
else await exercise(resolve(Bun.argv[2]!));
