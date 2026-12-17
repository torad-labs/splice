// bun tools/e2e/src/mods/folders.ts app/build/libs/app-all.jar [--baseline] [--archive <trusted-jar> --name <mode>]
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { chmodSync, mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { isDeepStrictEqual, parseArgs } from "node:util";
import { freePort } from "../../../console-own/splice.ts";
import { FolderMcp, makeJar, makeTs, prepareMcp } from "./folder-fixtures.ts";
import { BASIC, ModRun, step, until } from "./run.ts";

type Mode = {
  name: string; kind: string; external?: boolean; server: string; server_taken?: boolean;
  tools: { name: string }[];
};

async function modes(run: ModRun): Promise<Mode[]> {
  const response = await run.daemon.api("/api/modes");
  assert.equal(response.status, 200);
  return (await response.json() as { modes: Mode[] }).modes;
}

function pinned(path: string): string {
  const hash = createHash("sha256").update(readFileSync(path)).digest("hex");
  return `
[[mods.jar]]
name = "scratch-release"
path = ${JSON.stringify(path)}
sha256 = "${hash}"
`;
}

function globalMods(run: ModRun): string {
  const root = join(run.home.root, ".splice/mods");
  mkdirSync(root, { recursive: true });
  for (const dir of [dirname(root), root]) chmodSync(dir, 0o700);
  return root;
}

async function registered(run: ModRun, name: string): Promise<Mode> {
  return until(`external mode ${name} registered`, async () =>
    (await modes(run)).find(row => row.name === name && row.external));
}

async function running(run: ModRun, name: string): Promise<void> {
  await until(`${name} listed and running`, async () => {
    const row = (await run.mods()).find(mod => mod.name === name);
    if (row?.state === "failed") throw new Error(`${name} failed: ${row.why}`);
    if (row?.state === "running") return true;
  });
}

async function existing(run: ModRun): Promise<FolderMcp[]> {
  await prepareMcp(run);
  assert.equal((await registered(run, "pinnedjar")).server_taken, false);
  await running(run, "statets");
  const clients = await Promise.all(["pinnedjar", "statets"].map(name => FolderMcp.open(run, name)));
  for (const client of clients) await client.probe(1);
  return clients;
}

// The old handler acknowledges entry and blocks on the response. Do not release it until the same
// initialized client has received the new answer. A delay alone would not establish that ordering.
async function replace(run: ModRun, kind: "jar" | "ts", name: string, destination: string): Promise<FolderMcp> {
  const entered = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  const gate = Bun.serve({
    hostname: "127.0.0.1", port: 0, idleTimeout: 30,
    async fetch(request) {
      if (new URL(request.url).pathname !== "/" + kind) return new Response(null, { status: 404 });
      entered.resolve();
      await release.promise;
      return new Response("release");
    },
  });
  try {
    const make = kind === "jar" ? makeJar : makeTs;
    console.log("Publishing", name);
    const first = make(run, name, 1, gate.port);
    const next = make(run, name, 2);
    renameSync(first, destination);
    if (kind === "jar") assert.equal((await registered(run, name)).server_taken, false);
    else await running(run, name);
    if (kind === "jar") assert.equal((await run.daemon.api(`/api/folder-fixture/${name}`)).status, 201);
    const client = await FolderMcp.open(run, name);
    await client.probe(1);
    let released = false;
    const old = client.probe(1, true).then(() => assert.ok(released, "old call ended before the switch"));
    try {
      await Promise.race([entered.promise, old]);
      console.log(name, "old call is running");
      // Replace only the TS implementation. No half-written package, new version number or missing folder.
      const implementation = (path: string) => kind === "jar" ? path : join(path, "hooks/register.ts");
      renameSync(implementation(next), implementation(destination));
      await until(`${name} v2 while v1 is in flight`, async () => {
        const value = await client.generation();
        assert.ok(value === 1 || value === 2, `unexpected generation ${value}`);
        if (value === 2) {
          console.log(name, "new generation answered");
          return true;
        }
      });
    } finally {
      released = true;
      release.resolve();
      await old;
    }
    await client.probe(2);
    if (kind === "jar") assert.equal((await run.daemon.api(`/api/folder-fixture/${name}`)).status, 202);
    console.log(`  ${name}: v2 served before the blocked v1 call finished, same MCP session.`);
    return client;
  } finally {
    release.resolve();
    await gate.stop(true);
  }
}

async function live(run: ModRun, pid: number, existingClients: FolderMcp[]): Promise<void> {
  const root = globalMods(run);
  const jar = join(root, "globaljar.jar");
  const ts = join(root, "globalts");
  const session = crypto.randomUUID();
  const client = run.client(session, ["SCENARIO:gate RUN:73"], {
    interactive: true, env: { SPLICE_LABEL_CAMPAIGN: "folders" },
  });
  const continuity = async () => {
    assert.equal((await run.health()).pid, pid, "daemon restarted");
    const rows = (await run.sessions()).filter(row => row.session_id === session);
    assert.equal(rows.length, 1, "expected one uninterrupted session");
    assert.notEqual(rows[0]!.availability, "gone");
    assert.equal(rows[0]!.labels.campaign, "folders");
    for (const current of existingClients) await current.probe(1);
  };
  try {
    await run.recordThrough(session, events => events.some(e => e.name === "stream.event"));
    await continuity();
    step(3, "Publish and replace a direct JAR and a TS package during a streamed turn");
    const java = await replace(run, "jar", "globaljar", jar);
    const bun = await replace(run, "ts", "globalts", ts);
    await continuity();

    step(4, "Reject bad replacements and keep both previous implementations available");
    const broken = join(run.home.root, "broken");
    writeFileSync(broken, "not a JAR", { mode: 0o600 });
    renameSync(broken, jar);
    writeFileSync(broken, 'export function register() { throw new Error("broken folder fixture"); }');
    renameSync(broken, join(ts, "hooks/register.ts"));
    // An immediate v2 answer might just predate detection. Require evidence that both saves were seen.
    await until("both bad replacements rejected", async () => {
      await java.probe(2);
      await bun.probe(2);
      const log = await Bun.file(join(run.logs, "daemon.log")).text();
      if (log.includes("rejected globaljar.jar") && run.log("globalts").includes("broken folder fixture")) return true;
    });
    await java.probe(2);
    await bun.probe(2);
    await continuity();

    step(5, "Withdraw both entries, then finish the original turn on the same daemon");
    renameSync(jar, join(run.home.root, "removed.jar"));
    renameSync(ts, join(run.home.root, "removed-ts"));
    await until("global servers absent from both catalogs", async () => {
      if (!(await modes(run)).some(row => row.name === "globaljar") &&
          !(await run.mods()).some(row => row.name === "globalts")) return true;
    });
    assert.equal((await run.daemon.api("/api/folder-fixture/globaljar")).status, 404);
    await java.removed();
    await bun.removed();
    await continuity();
    writeFileSync(run.gate, "73");
    assert.equal((await client.report).answers[0]?.text, BASIC);
    const events = await run.recordThrough(session, rows => rows.some(e => e.name === "turn.complete"));
    assert.equal(events.filter(e => e.name === "turn.start").length, 1);
    assert.deepEqual(events.filter(e => e.name === "turn.complete").map(e => e.payload.stopReason), ["end_turn"]);
    assert.ok(!events.some(e => e.name === "session.end"));
    await continuity();
  } finally {
    writeFileSync(run.gate, "73");
    await client.close();
  }
}

async function exercise(run: ModRun, baseline: boolean): Promise<void> {
  step(1, "Boot a configured SHA-256 pin and install a TS package through the CLI");
  const config = readFileSync(run.home.config, "utf8") + pinned(makeJar(run, "pinnedjar", 1));
  writeFileSync(run.home.config, config);
  await run.start();
  const source = makeTs(run, "statets", 1);
  await run.command("mod", "install", source);
  await existing(run);
  await run.install("recorder");
  await run.stop();
  // If the daemon accidentally relied on the install source instead of its state copy this boot must fail.
  renameSync(source, join(run.home.root, "moved-source"));
  step(2, "Cold boot with the original pin and the existing state install, without its source");
  const { pid } = await run.start();
  const clients = await existing(run);
  await running(run, "recorder");
  if (!baseline) await live(run, pid, clients);
  assert.equal(readFileSync(run.home.config, "utf8"), config, "folder changes rewrote splice.toml");
  await run.stop();
}

// A separate home and daemon: no synthetic tool calls or turns with the supplied JAR present.
// Only the explicit input is read. Move a private scratch copy, never the installed file or its config.
async function rehearse(run: ModRun, artifact: string, name: string, baseline: boolean): Promise<void> {
  const config = readFileSync(run.home.config, "utf8");
  const local = join(run.home.root, "archive.jar");
  writeFileSync(local, readFileSync(artifact), { flag: "wx", mode: 0o600 });
  const original = config + pinned(local);
  const inspect = async (phase: string, toml: string) => {
    writeFileSync(run.home.config, toml);
    await run.start();
    const found = await registered(run, name);
    if (found.kind === "mcp") assert.equal(found.server_taken, false, `${phase}: server name collision`);
    console.log(`  Archive ${phase}: ${found.kind} mode, ${found.tools.length} tools.`);
    await run.stop();
    return found;
  };
  const before = await inspect("pinned", original);
  if (baseline) return;
  const global = join(globalMods(run), "archive.jar");
  renameSync(local, global);
  const discovered = await inspect("global", config);
  renameSync(global, local);
  const restored = await inspect("rolled back", original);
  assert.ok(isDeepStrictEqual(discovered, before), "global metadata differs from the pin");
  assert.ok(isDeepStrictEqual(restored, before), "rollback did not restore the pinned metadata");
}

async function scratch(artifact: string, action: (run: ModRun) => Promise<void>): Promise<void> {
  const run = new ModRun(await freePort());
  const interrupt = () => {
    void run.cleanup().then(() => process.exit(130), error => { console.error(error); process.exit(1); });
  };
  const signals = ["SIGHUP", "SIGTERM", "SIGINT"] as const;
  for (const signal of signals) process.once(signal, interrupt);
  try {
    await run.prepare(artifact);
    await action(run);
  } finally {
    await run.cleanup();
    for (const signal of signals) process.off(signal, interrupt);
  }
}

if (import.meta.main) {
  process.umask(0o077); // Build private packages even on a shared-development umask.
  const { values, positionals } = parseArgs({
    args: Bun.argv.slice(2), allowPositionals: true,
    options: { baseline: { type: "boolean", default: false }, archiveOnly: { type: "boolean" }, archive: { type: "string" }, name: { type: "string" } },
  });
  const { archive, name } = values;
  assert.ok(positionals.length === 1 && positionals[0] &&
    ((archive === undefined && name === undefined) || (archive && name)),
    "Usage: bun tools/e2e/src/mods/folders.ts <app-all.jar> [--baseline] [--archive <trusted-jar> --name <mode>]");
  const artifact = resolve(positionals[0]);
  const baseline = values.baseline === true;
  if (values.archiveOnly) assert.ok(values.archive && values.name, "archiveOnly needs an archive and mode name");
  else await scratch(artifact, run => exercise(run, baseline));
  if (archive && name) await scratch(artifact, run => rehearse(run, resolve(archive), name, baseline));
  console.log(values.archiveOnly ? "PASS: scratch archive verification." :
    baseline ? "PASS: pinned and state baseline (no folder discovery)." : "PASS: packaged mod folders.");
}
