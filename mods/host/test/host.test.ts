import { afterEach, expect, test } from "bun:test";
import { closeSync, constants, openSync, readFileSync, rmSync } from "node:fs";
import { cp, mkdtemp, mkdir, rename, rm, symlink } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import type { HostSessionRow, ModManifest } from "../../contract/index.ts";

type Frame = Record<string, unknown>;
const host = join(import.meta.dir, "../host.ts");
const projects = new Set<string>();
const children = new Set<RunningMod>();

class RunningMod {
  readonly #child;
  readonly #reader;
  readonly #admitted;
  readonly #decoder = new TextDecoder();
  #buffer = "";

  constructor(root: string, data: string, name = "recorder", packaged?: string) {
    const flags = ["--config=/dev/null", "--no-env-file", "--no-install"];
    const scripts = packaged ? [join(packaged, "guardian.ts"), ...flags, join(packaged, "host.ts")] : [host];
    this.#child = Bun.spawn([process.execPath, ...flags, ...scripts], {
      cwd: packaged ? root : undefined,
      env: { SPLICE_MOD_NAME: name, SPLICE_MOD_ROOT: root, SPLICE_MOD_DATA: data },
      stdin: "pipe",
      stdout: "pipe",
      stderr: "inherit",
    });
    this.#reader = this.#child.stdout.getReader();
    this.#admitted = this.#start(!!packaged);
    children.add(this);
  }

  async #start(guarded: boolean) {
    if (guarded) {
      this.#child.stdin.write(new Uint8Array([0]));
      await this.#child.stdin.flush();
      expect((await this.#next())?.type).toBe("guardian");
    }
    await this.#write(JSON.stringify({ type: "start" }));
  }

  async raw(line: string) {
    await this.#admitted;
    await this.#write(line);
  }

  async #write(line: string) {
    this.#child.stdin.write(line + "\n");
    await this.#child.stdin.flush();
  }

  async send(frame: Frame) { await this.raw(JSON.stringify(frame)); }

  async request(id: number, name: string, payload: object) {
    await this.send({ type: "request", id, name, payload });
  }

  async result(id: number) {
    const result = await this.frame("result");
    expect(result.id).toBe(id);
    return result;
  }

  async event(name: string, payload: object = {}) {
    await this.send({ type: "event", name, session_id: "a-session", payload });
  }

  async frame(type: string | readonly string[], match: (frame: Frame) => boolean = () => true): Promise<Frame> {
    await this.#admitted;
    const types = typeof type === "string" ? [type] : type;
    for (;;) {
      const frame = await this.#next();
      if (!frame) throw new Error(`The mod exited without sending ${type} (exit ${await this.#child.exited}).`);
      if (types.includes(String(frame.type)) && match(frame)) return frame;
    }
  }

  async line(text: string): Promise<Frame> { return this.frame("log", frame => frame.message === text); }

  async stop() {
    await this.send({ type: "stop", reason: "disabled" });
    this.#child.stdin.end();
  }

  async exited(): Promise<number> {
    const code = await this.#child.exited;
    children.delete(this);
    return code;
  }

  async kill() {
    this.#child.kill("SIGKILL");
    await this.exited();
  }

  async #next(): Promise<Frame | null> {
    let newline = this.#buffer.indexOf("\n");
    while (newline === -1) {
      const read = await this.#reader.read();
      if (read.done) return null;
      this.#buffer += this.#decoder.decode(read.value, { stream: true });
      newline = this.#buffer.indexOf("\n");
    }
    const line = this.#buffer.slice(0, newline);
    this.#buffer = this.#buffer.slice(newline + 1);
    return JSON.parse(line) as Frame;
  }
}

async function fixture(name: string, extras: Partial<ModManifest> = {}) {
  // The mod sits one folder down, so a test can put files in its parent, where installed mods have the state folder.
  const parent = await mkdtemp(join(tmpdir(), "splice-mod-test-"));
  projects.add(parent);
  const root = join(parent, "mod");
  await mkdir(join(root, ".splice-mod"), { recursive: true });
  const manifest: ModManifest = {
    name: "recorder", version: "1.0.0", description: "Test mod.", ...extras,
  };
  await Bun.write(join(root, ".splice-mod/mod.json"), JSON.stringify(manifest));
  await Bun.write(join(root, "hooks/hooks.json"), '{"modules":["./register.ts"]}');
  await Bun.write(join(root, "hooks/register.ts"), Bun.file(join(import.meta.dir, "fixtures", `${name}.ts`)));
  return { root, data: join(root, "data") };
}

afterEach(async () => {
  await Promise.all(Array.from(children, child => child.kill()));
  for (const path of projects) await rm(path, { recursive: true, force: true });
  projects.clear();
});

test("only unsupported events are refused; the store and invalidation work at startup", async () => {
  const { root, data } = await fixture("recorder");
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  expect(ready.notice).toContain("Mod recorder: turn handlers observe only");
  expect(ready.notice).toContain("Register<\"full\"> is not served");
  expect(ready.events).toEqual(["mod.start", "mod.stop", "sessions.list", "command.run", "ui.render"]);
  // A request-only handler is never sent observations; only the lifecycle handlers observe.
  expect(ready.observing).toEqual(["mod.start", "mod.stop"]);
  expect(ready.refused).toEqual([
    "Mod recorder: launch.prepare is not served yet; Splice does not run mod code while a session launches.",
    "Mod recorder: http.request is not served yet.",
  ]);
  expect(ready.tools).toEqual([]);
  expect(ready.declared_not_served).toEqual([]);
  await child.line("run 1; keys: run/count");
  await child.line("The mod store accepts JSON values of at most 64 KiB.");
  await child.frame("invalidate");
  await child.stop();
  await child.line("clean stop for recorder");
  expect(await child.exited()).toBe(0);

  const restarted = new RunningMod(root, data);
  await restarted.line("run 2; keys: run/count");
  await restarted.stop();
  expect(await restarted.exited()).toBe(0);
});

test("a mod whose manifest uses every field serves its harness tools and names what is only listed", async () => {
  const root = join(import.meta.dir, "../../contract/examples/support");
  const data = await mkdtemp(join(tmpdir(), "splice-support-test-"));
  projects.add(data);
  const child = new RunningMod(root, data, "support");
  const ready = await child.frame("ready");
  expect((ready.tools as { name: string }[]).map(tool => tool.name)).toEqual(["hours", "handover"]);
  expect(ready.refused).toEqual([]);
  expect(ready.declared_not_served).toEqual([
    "Mod support: tools Splice answers are listed and not run yet: lookup_order, weekly_report.",
    "Mod support: hook settings are listed and not applied yet: request.send, turn.complete.",
    "Mod support: settings are listed and not read yet: orders_url, orders_key, refund_limit, open_weekends.",
  ]);
  const call = { caller: "app", server: "support", arguments: {} };
  await child.request(1, "tool.call", { ...call, tool: "handover" });
  expect((await child.result(1)).value).toEqual({ content: [{ type: "text", text: "A person will answer." }] });
  await child.request(2, "tool.call", { ...call, tool: "lookup_order" });
  expect((await child.result(2)).error).toBe("Undeclared tool support/lookup_order.");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("the request tag mod serves only the private event and writes only to a local FIFO", async () => {
  const root = join(import.meta.dir, "../../requesttags");
  const data = await mkdtemp(join(tmpdir(), "splice-tag-test-"));
  projects.add(data);
  const pipe = join(data, "events.fifo");
  const child = new RunningMod(root, data, "requesttags");
  const ready = await child.frame("ready");
  expect(ready.events).toEqual(["request.tagged"]);
  expect(ready.observing).toEqual(["request.tagged"]);
  const sample = await Bun.file(join(import.meta.dir, "../../contract/examples/request-tagged.json")).json();
  await child.event("request.tagged", sample);
  await child.frame("handled");
  expect(await Bun.file(pipe).exists()).toBe(false);
  await Bun.write(pipe, "not a pipe");
  await child.event("request.tagged", sample);
  await child.frame("handled");
  expect(await Bun.file(pipe).text()).toBe("not a pipe");

  // A live reader of the owner's own pipe gets one line: the event's declared fields and nothing the host adds later.
  rmSync(pipe);
  expect(Bun.spawnSync(["mkfifo", "-m", "600", pipe]).exitCode).toBe(0);
  const reader = openSync(pipe, constants.O_RDONLY | constants.O_NONBLOCK);
  try {
    await child.event("request.tagged", { ...sample, cwd: "/private" });
    await child.frame("handled");
    const line = readFileSync(reader, "utf8");
    expect(line.endsWith("\n")).toBe(true);
    expect(JSON.parse(line)).toEqual({ source: "splice", ...sample });
  } finally {
    closeSync(reader);
  }
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a timed-out event is abandoned so the next event can be observed", async () => {
  const { root, data } = await fixture("hangs");
  const child = new RunningMod(root, data);
  await child.frame("ready");
  await child.event("turn.start");
  await child.line("waiting forever");
  const timeout = await child.frame("timeout");
  expect(timeout.event).toBe("turn.start");
  expect(timeout.message).toBe("handler exceeded 5 s; abandoned the event");
  await child.frame("handled");
  await child.event("turn.complete");
  await child.line("next event arrived");
  await child.frame("handled");
  await child.event("turn.start");
  await child.line("waiting forever");
  await child.stop();
  expect((await child.frame(["timeout", "log"])).message).toBe("stop handler ran");
  expect(await child.exited()).toBe(0);
}, 10_000);

test("handlers receive frozen events, their catch sees the error, and changed events have no effect", async () => {
  const { root, data } = await fixture("throws");
  const child = new RunningMod(root, data);
  await child.frame("ready");
  await child.event("session.start", { cwd: "/original", labels: { role: "worker" } });
  expect((await child.frame("error")).event).toBe("session.start");
  await child.line("caught TypeError; frozen labels: true");
  await child.line(
    "A handler for session.start passed a changed event to next() or returned a value; " +
    "Register<\"full\"> is not served, so in this version of Splice that has no effect on the turn.",
  );
  await child.line("original folder: /original");
  await child.frame("handled");
  await child.event("tool.call", { server: "different", tool: "read" });
  expect((await child.frame(["handled", "log"])).type).toBe("handled");
  await child.event("tool.call", { server: "board", tool: "read" });
  await child.line("matching tool observed");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a bad register fails to load and names the problem", async () => {
  const { root, data } = await fixture("loadfail");
  const child = new RunningMod(root, data);
  expect((await child.frame("load-failed")).why).toBe("fixture cannot register");
  expect(await child.exited()).not.toBe(0);
});

test("oversized and malformed JSON lines are dropped without losing the next event", async () => {
  const { root, data } = await fixture("hangs");
  const child = new RunningMod(root, data);
  await child.frame("ready");
  // Whole and well formed, so only its size can drop it.
  await child.event("turn.complete", { padding: "x".repeat(256 * 1024) });
  await child.raw("{");
  expect((await child.frame("dropped")).count).toBe(1);
  expect((await child.frame("dropped")).count).toBe(1);
  await child.event("turn.complete");
  await child.line("next event arrived");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a mod receives session-only rows through its handle, without blocking input", async () => {
  const { root, data } = await fixture("recorder");
  await Bun.write(join(root, "hooks/register.ts"), `
    export function register(on) {
      on("mod.start", async $ => $.log(JSON.stringify(await $.sessions.list())));
    }
  `);
  const child = new RunningMod(root, data);
  await child.frame("ready");
  const call = await child.frame("call");
  expect(call.method).toBe("sessions.list");
  const rows: readonly HostSessionRow[] = [{ id: "session", title: "One session", kind: "session", status: "waiting" }];
  await child.send({ type: "reply", id: call.id, rows });
  await child.line(JSON.stringify(rows));
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("an event a handler froze itself and passed on reaches the next handler frozen all the way down", async () => {
  const { root, data } = await fixture("recorder", { tools: ["probe"] });
  await Bun.write(join(root, "tools/probe.json"), '{"type":"object"}');
  await Bun.write(join(root, "tools/probe.md"), "Probe.");
  await Bun.write(join(root, "hooks/register.ts"), `
    export function register(on) {
      on("tool.call", { server: "recorder" }, async ($, e, next) =>
        next({ ...e, arguments: Object.freeze({ child: { x: 1 } }) }));
      on("tool.call", { server: "recorder" }, async ($, e) => {
        let wrote = true;
        try { e.arguments.child.x = 2; } catch { wrote = false; }
        return { content: [{ type: "text", text: "wrote " + wrote + ", x " + e.arguments.child.x }] };
      });
    }
  `);
  const child = new RunningMod(root, data);
  await child.frame("ready");
  await child.request(1, "tool.call", { caller: "app", server: "recorder", tool: "probe", arguments: {} });
  expect((await child.result(1)).value).toEqual({ content: [{ type: "text", text: "wrote false, x 1" }] });
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("the example mod keeps a review open until a request for changes says what should change", async () => {
  const data = await mkdtemp(join(tmpdir(), "splice-reviews-test-"));
  projects.add(data);
  const child = new RunningMod(join(import.meta.dir, "../../example"), data, "reviews");
  await child.frame("ready");
  await child.event("session.start", { session: "one", cwd: "/work", labels: { review: "Rename the flag" }, seenBefore: false });
  await child.frame("handled");
  const resolve = (id: number, reason?: string) => child.request(id, "tool.call", {
    caller: "app", server: "reviews", tool: "resolve", arguments: { review: "one", verdict: "changes", reason },
  });
  const listed = async (id: number) => {
    await child.request(id, "command.run", { command: "reviews", args: "" });
    return (await child.result(id)).value;
  };
  await resolve(1);
  expect((await child.result(1)).error).toBe("Say what should change; the review stays open.");
  await resolve(2, "  ");
  expect((await child.result(2)).error).toBe("Say what should change; the review stays open.");
  expect(await listed(3)).toEqual({ text: "1 open review\nRename the flag" });
  await resolve(4, "Keep the old name working");
  expect((await child.result(4)).value).toEqual({
    content: [{ type: "text", text: "Review one closed as changes: Keep the old name working." }],
  });
  expect(await listed(5)).toEqual({ text: "0 open reviews" });
  await child.stop();
  expect(await child.exited()).toBe(0);
});

async function registered(source: string) {
  const mod = await fixture("recorder");
  await Bun.write(join(mod.root, "hooks/register.ts"), source);
  return { ...mod, parent: dirname(mod.root) };
}

async function loadFailure(mod: { root: string; data: string }): Promise<string> {
  const child = new RunningMod(mod.root, mod.data);
  const why = String((await child.frame("load-failed")).why);
  expect(await child.exited()).not.toBe(0);
  return why;
}

async function loads(mod: { root: string; data: string }, line: string) {
  const child = new RunningMod(mod.root, mod.data);
  await child.frame("ready");
  await child.line(line);
  await child.stop();
  expect(await child.exited()).toBe(0);
}

test("a relative or absolute import that leaves the mod's folder fails the load and names the file", async () => {
  const mod = await registered(`
    import { value } from "../../outside.ts";
    export function register(on) { on("mod.start", $ => $.log(String(value))); }
  `);
  await Bun.write(join(mod.parent, "outside.ts"), "export const value = 1;");
  const relative = await loadFailure(mod);
  expect(relative).toContain("Mod recorder: hooks/register.ts imports ../../outside.ts, which is outside the mod's folder.");
  expect(relative).toContain("node_modules");

  await Bun.write(join(mod.root, "hooks/register.ts"), `
    import { value } from ${JSON.stringify(join(mod.parent, "outside.ts"))};
    export function register(on) { on("mod.start", $ => $.log(String(value))); }
  `);
  expect(await loadFailure(mod)).toContain("imports " + join(mod.parent, "outside.ts") + ", which is outside the mod's folder.");
});

test("a deeper module's escape and a dynamic import are refused too", async () => {
  const mod = await registered(`
    import { later } from "./deep.ts";
    export function register(on) { on("mod.start", $ => $.log(String(later))); }
  `);
  await Bun.write(join(mod.parent, "outside.ts"), "export const value = 1;");
  await Bun.write(join(mod.root, "hooks/deep.ts"), 'export const later = (await import("../../outside.ts")).value;');
  expect(await loadFailure(mod)).toContain("hooks/deep.ts imports ../../outside.ts, which is outside the mod's folder.");
});

test("a link inside the mod that points outside is refused where Bun reads the file", async () => {
  const mod = await registered(`
    import { value } from "./link/outside.ts";
    export function register(on) { on("mod.start", $ => $.log(String(value))); }
  `);
  await mkdir(join(mod.parent, "elsewhere"));
  await Bun.write(join(mod.parent, "elsewhere/outside.ts"), "export const value = 1;");
  await symlink(join(mod.parent, "elsewhere"), join(mod.root, "hooks/link"));
  const why = await loadFailure(mod);
  expect(why).toContain("Mod recorder: " + join(mod.parent, "elsewhere/outside.ts") + " is outside the mod's folder, so it was not loaded.");
  expect(why).toContain("through a link");
});

test("a tsconfig alias or a node_modules folder above the mod cannot bring in code from outside", async () => {
  const alias = await registered(`
    import { value } from "@outside/value";
    export function register(on) { on("mod.start", $ => $.log(String(value))); }
  `);
  await mkdir(join(alias.parent, "elsewhere"));
  await Bun.write(join(alias.parent, "elsewhere/value.ts"), "export const value = 1;");
  await Bun.write(join(alias.parent, "tsconfig.json"), JSON.stringify({ compilerOptions: { paths: { "@outside/*": ["./elsewhere/*"] } } }));
  expect(await loadFailure(alias)).toContain(join(alias.parent, "elsewhere/value.ts") + " is outside the mod's folder");

  const packaged = await registered(`
    import { value } from "outsidepkg";
    export function register(on) { on("mod.start", $ => $.log(String(value))); }
  `);
  await Bun.write(join(packaged.parent, "node_modules/outsidepkg/index.js"), "export const value = 1;");
  await Bun.write(join(packaged.parent, "node_modules/outsidepkg/package.json"), '{"name":"outsidepkg","main":"index.js"}');
  expect(await loadFailure(packaged)).toContain(join(packaged.parent, "node_modules/outsidepkg/index.js") + " is outside the mod's folder");
});

test("a mod loads its own files, its own node_modules, JSON, Bun's built-ins and a linked folder", async () => {
  const mod = await registered(`
    import { Database } from "bun:sqlite";
    import { join } from "node:path";
    import { helper } from "./helper.ts";
    import { vendored } from "vendored";
    import config from "../config.json";
    export function register(on) {
      on("mod.start", async $ => {
        const own = await import("../lib/late.ts");
        $.log([typeof Database, join("a", "b"), helper, vendored, config.name, own.late].join(" "));
      });
    }
  `);
  await Bun.write(join(mod.root, "hooks/helper.ts"), 'export const helper = "helper";');
  await Bun.write(join(mod.root, "lib/late.ts"), 'export const late = "late";');
  await Bun.write(join(mod.root, "config.json"), '{"name":"config"}');
  await Bun.write(join(mod.root, "node_modules/vendored/index.js"), 'export const vendored = "vendored";');
  await Bun.write(join(mod.root, "node_modules/vendored/package.json"), '{"name":"vendored","main":"index.js"}');
  await loads(mod, "function a/b helper vendored config late");

  const linked = join(mod.parent, "linked");
  await symlink(mod.root, linked);
  await loads({ root: linked, data: mod.data }, "function a/b helper vendored config late");
});

test("mod.start sees the same served handlers and refusals as the daemon", async () => {
  const { root, data } = await registered(`
    export function register(on) {
      on("sessions.list", async () => []);
      on("http.request", async () => ({}));
      on("mod.start", async ($, e) => $.log(JSON.stringify(e)));
    }
  `);
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  const start = JSON.parse(String((await child.frame("log")).message));
  expect(start.served).toEqual(ready.events);
  expect(start.refused).toEqual(["Mod recorder: http.request is not served yet."]);
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("every file kind the loader reads is refused outside the mod's folder, and so is a native addon by path", async () => {
  const outside: Record<string, string> = {
    "outside.cjs": "module.exports = { value: 1 };",
    "outside.json": '{"value":1}',
    "outside.toml": "value = 1",
    "outside.yaml": "value: 1",
    "outside.txt": "value",
    "outside.node": "not a real addon",
  };
  const imports = [
    'import "../../outside.cjs";',
    'import "../../outside.json";',
    'import "../../outside.toml";',
    'import "../../outside.yaml";',
    'import "../../outside.txt" with { type: "text" };',
    'import "../../outside.txt" with { type: "file" };',
    'import "../../outside.txt" with { type: "bytes" };',
    'require("../../outside.cjs");',
    'require("../../outside.json");',
    'require("../../outside.node");',
    'import { createRequire } from "node:module"; createRequire(import.meta.url)("../../outside.cjs");',
  ];
  for (const line of imports) {
    const mod = await registered(`${line}\nexport function register() {}`);
    for (const [name, text] of Object.entries(outside)) await Bun.write(join(mod.parent, name), text);
    const why = await loadFailure(mod);
    expect(why, line).toMatch(/outside the mod's folder/);
    expect(why, line).toContain(line.includes("node:module") || line.includes("require(") ? "outside" : "outside.");
  }
});

const view = { uri: "ui://recorder/card", name: "Card", file: "views/card.html" } as const;
const screen = { surface: "console", theme: "dark", width: 640 };
const renderCard = { ...screen, slot: { kind: "view", uri: view.uri } };
const callCard = { server: "recorder", tool: "card", caller: "model", session: "one", arguments: {} };

async function card() {
  const mod = await fixture("recorder", { tools: ["card"], views: [view] });
  const schema = { type: "object", oneOf: [{ required: ["choice"] }, { properties: { x: true } }] };
  const meta = { ui: { resourceUri: view.uri, visibility: ["model"] }, "example.com/card": { version: 1 } };
  const html = "<!doctype html><title>Card</title><p>Ready</p>\n";
  await Bun.write(join(mod.root, view.file), html);
  await Bun.write(join(mod.root, "tools/card.json"), JSON.stringify(schema));
  await Bun.write(join(mod.root, "tools/card.md"), "Show the card.\n");
  await Bun.write(join(mod.root, "tools/card.meta.json"), JSON.stringify(meta));
  await Bun.write(join(mod.root, "hooks/register.ts"), `
    export function register(on) {
      on("tool.call", { server: "recorder", tool: "card" }, async ($, e) => {
        $.sessions.invalidate();
        return $.ui.respond({ text: e.session, ui: e.arguments.uri ?? "ui://recorder/card" });
      });
    }
  `);
  return { ...mod, schema, meta, html };
}

test("an MCP tool keeps its schema and metadata and reads a static view without a render hook", async () => {
  const { root, data, schema, meta, html } = await card();
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  expect(ready.tools).toEqual([{ name: "card", description: "Show the card.", inputSchema: schema, _meta: meta }]);
  // Opening a tool block is not an invocation, even if the name matches.
  await child.event("tool.call", { server: "recorder", tool: "card", caller: "model", id: "observed" });
  expect((await child.frame(["handled", "invalidate", "error"])).type).toBe("handled");
  await child.request(1, "tool.call", { ...callCard, arguments: { session: "wrong" } });
  expect((await child.result(1)).value).toEqual({ content: [
    { type: "text", text: "one" },
    { type: "resource_link", uri: view.uri, name: "Card", mimeType: "text/html;profile=mcp-app" },
  ] });
  await child.request(2, "ui.render", renderCard);
  expect((await child.result(2)).value).toEqual({ html, title: view.name });
  for (const [changed, reason] of [
    [{ session: null, arguments: { session: "forged" } }, "session"],
    [{ caller: "app" }, "app"], [{ server: "foreign" }, "foreign"], [{ tool: "unknown" }, "unknown"],
    [{ arguments: { uri: "ui://other/missing" } }, "ui://other/missing"],
  ] as const) {
    await child.request(3, "tool.call", { ...callCard, ...changed });
    expect((await child.result(3)).error).toContain(reason);
  }
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a tool cannot publish invalid metadata or read a schema from outside the mod", async () => {
  const mod = await card();
  const meta = join(mod.root, "tools/card.meta.json");
  await Bun.write(meta, JSON.stringify({ ui: { resourceUri: "ui://other/missing" } }));
  expect(await loadFailure(mod)).toContain("ui://other/missing");
  await Bun.write(meta, JSON.stringify({ ui: { visibility: ["other"] } }));
  expect(await loadFailure(mod)).toContain("visibility");
  await Bun.write(meta, "{}");
  const schema = join(mod.root, "tools/card.json");
  const outside = join(dirname(mod.root), "outside.json");
  await rename(schema, outside);
  await symlink(outside, schema);
  expect(await loadFailure(mod)).toContain("outside the mod's folder");
});

test("static render reads only the declared file inside the root, including for a linked mod", async () => {
  const mod = await card();
  const child = new RunningMod(mod.root, mod.data);
  await child.frame("ready");
  const file = join(mod.root, view.file);
  const outside = join(dirname(mod.root), "outside.html");
  await rename(file, outside);
  await symlink(outside, file);
  await child.request(1, "ui.render", renderCard);
  expect((await child.result(1)).error).toContain("outside the mod's folder");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("page, surface and command filters compose; recovery can continue once while another view awaits rows", async () => {
  const { root, data } = await fixture("recorder", {
    pages: [{ name: "queue", title: "Queue" }, { name: "other", title: "Other" }],
    commands: ["open", "broken", "large"].map(name => ({ name, description: name })),
    views: [{ uri: view.uri, name: "Card" }],
  });
  await Bun.write(join(root, "hooks/register.ts"), `
    export function register(on) {
      on("ui.render", { slot: "page", page: "other" }, async () => { throw Error("wrong page"); });
      on("ui.render", { surface: "desktop" }, async () => { throw Error("wrong surface"); });
      on("ui.render", { slot: "view" }, async ($, e) => ({
        title: e.session, html: (await $.sessions.list())[0].title
      }));
      on("ui.render", { slot: "page" }, async (_, e, next) => {
        const result = await next(e);
        return { ...result, height: e.width / 2 };
      });
      on("ui.render", { slot: "page", page: "queue" }, async (_, e) => ({ title: "Queue", html: e.theme }));
      on("command.run", { command: "broken" }, async () => { throw Error("command failed"); });
      on("command.run", { command: "large" }, async () => ({ text: "x".repeat(262144) }));
      on("command.run", async (_, e, next) => {
        await next(e);
        throw Error("after");
      }).catch(async (_, e, next) => ({ text: e.error.message + " " + (await next(e)).text }));
      on("command.run", { command: "open" }, async ($, e) => {
        const previous = await $.store.get("opened");
        await $.store.set("opened", e.args);
        return { text: previous ? "already open" : e.args };
      });
    }
  `);
  const child = new RunningMod(root, data);
  await child.frame("ready");
  await child.request(1, "ui.render", { ...renderCard, session: "s1" });
  const first = await child.frame("call");
  await child.request(2, "ui.render", { ...renderCard, session: "s2" });
  const second = await child.frame("call");
  await child.send({ type: "reply", id: second.id, rows: [{ title: "Second" }] });
  expect((await child.result(2)).value).toEqual({ title: "s2", html: "Second" });
  await child.request(3, "ui.render", { ...screen, slot: { kind: "page", page: "queue" } });
  expect((await child.result(3)).value).toEqual({ title: "Queue", html: "dark", height: 320 });
  await child.send({ type: "reply", id: first.id, rows: [{ title: "First" }] });
  expect((await child.result(1)).value).toEqual({ title: "s1", html: "First" });
  for (const [slot, reason] of [
    [{ kind: "page", page: "missing" }, "missing"],
    [{ kind: "row", row: "other:1" }, "other:1"],
    [{ kind: "view", uri: "ui://bad" }, "ui://bad"],
  ] as const) {
    await child.request(4, "ui.render", { ...screen, slot });
    expect((await child.result(4)).error).toContain(reason);
  }
  for (const [command, reason] of [["broken", "command failed"], ["large", "256 KiB"], ["unknown", "unknown"]] as const) {
    await child.request(5, "command.run", { command, args: "" });
    expect((await child.result(5)).error).toContain(reason);
  }
  await child.request(6, "command.run", { command: "open", args: "queue" });
  expect((await child.result(6)).value).toEqual({ text: "after queue" });
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("unhandled and malformed requests return correlated errors, never observer acknowledgements", async () => {
  const { root, data } = await fixture("recorder", {
    commands: ["empty", "missing"].map(name => ({ name, description: name })),
  });
  await Bun.write(join(root, "hooks/register.ts"), `
    export function register(on) {
      on("turn.start", async $ => $.log("observed"));
      on("command.run", { command: "empty" }, async () => {});
    }
  `);
  const child = new RunningMod(root, data);
  await child.frame("ready");
  await child.request(1, "turn.start", {});
  expect((await child.result(1)).error).toContain("turn.start");
  await child.request(2, "command.run", { command: "missing", args: "" });
  expect((await child.result(2)).error).toContain("No handler");
  await child.request(3, "command.run", { command: "empty", args: "" });
  expect((await child.result(3)).error).toContain("Invalid answer");
  await child.event("turn.start");
  await child.line("observed");
  await child.frame("handled");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("the packaged host serves the reviews example from a labelled session to a refreshed queue", async () => {
  const parent = await mkdtemp(join(tmpdir(), "splice-mod-test-"));
  projects.add(parent);
  const root = join(parent, "mod");
  await cp(join(import.meta.dir, "../../example"), root, { recursive: true });
  for (const file of ["guardian.ts", "host.ts"]) await cp(join(import.meta.dir, "..", file), join(parent, file));
  const child = new RunningMod(root, join(parent, "data"), "reviews", parent);
  const ready = await child.frame("ready");
  const uri = "ui://reviews/board";
  expect(ready.refused).toEqual([]);
  expect(ready.declared_not_served).toEqual([]);
  expect(ready.tools).toMatchObject([
    { name: "resolve", _meta: { ui: { visibility: ["app"] } } },
    { name: "board", _meta: { ui: { resourceUri: uri } } },
  ]);

  const title = "Review <login>";
  await child.event("session.start", { session: "s1", cwd: "/work/shop", labels: { review: title }, seenBefore: false });
  await child.frame("invalidate");
  await child.frame("handled");
  const hostRow = { id: "s1", kind: "session", title: "One session", status: "working" };
  async function list(id: number) {
    await child.request(id, "sessions.list", { surface: "console", allRows: true });
    const call = await child.frame("call");
    expect(call.method).toBe("sessions.list");
    await child.send({ type: "reply", id: call.id, rows: [hostRow] });
    return (await child.result(id)).value;
  }
  const args = { review: "s1", verdict: "approved" };
  expect(await list(1)).toMatchObject([
    hostRow, { id: "reviews:s1", parent: "s1", title, actions: [{ tool: "resolve", arguments: args }, { tool: "resolve" }] },
  ]);
  const model = { server: "reviews", caller: "model", session: "s1" };
  await child.request(2, "tool.call", { ...model, tool: "board", arguments: {} });
  expect((await child.result(2)).value).toEqual(
    await Bun.file(join(import.meta.dir, "../../contract/examples/tool-result.json")).json(),
  );
  for (const slot of [{ kind: "page", page: "queue" }, { kind: "view", uri }, { kind: "row", row: "reviews:s1" }]) {
    await child.request(3, "ui.render", { ...screen, slot });
    expect((await child.result(3)).value).toMatchObject({ html: expect.stringContaining("Review &#60;login&#62;") });
  }
  await child.request(4, "command.run", { command: "reviews", args: "" });
  expect((await child.result(4)).value).toMatchObject({ text: expect.stringContaining(title) });

  await child.request(5, "tool.call", { ...model, tool: "resolve", arguments: { ...args, caller: "app" } });
  expect((await child.result(5)).error).toContain("resolve");
  await child.request(6, "tool.call", { server: "reviews", caller: "app", tool: "resolve", arguments: args });
  await child.frame("invalidate");
  expect((await child.result(6)).value).toMatchObject({ content: [{ text: expect.stringContaining("approved") }] });
  expect(await list(7)).toEqual([hostRow]);
  await child.stop();
  await child.frame("host-exit");
  expect(await child.exited()).toBe(0);
});

async function tooled(source: string) {
  const mod = await fixture("recorder", { tools: ["card", "note"] });
  for (const name of ["card", "note"]) {
    await Bun.write(join(mod.root, `tools/${name}.json`), JSON.stringify({ type: "object" }));
    await Bun.write(join(mod.root, `tools/${name}.md`), `The ${name} tool.\n`);
  }
  await Bun.write(join(mod.root, "hooks/register.ts"), source);
  return mod;
}

const names = (tools: unknown) => (tools as readonly { name: string }[]).map(tool => tool.name);
const opened = (tool: string, server = "recorder") => ({ caller: "model", id: "t1", server, tool, session: "one" });
const call = (tool: string) => ({ server: "recorder", tool, caller: "model", session: "one", arguments: {} });

test("an unfiltered tool.call, or one for another server's tool, only observes, so no tool is offered", async () => {
  const { root, data } = await tooled(`
    export function register(on) {
      on("tool.call", async ($, e) => $.log("any " + e.server + "/" + e.tool));
      on("tool.call", { server: "other" }, async ($, e) => $.log("other " + e.tool));
      on("tool.call", { server: "other", tool: "card" }, async () => ({ content: [] }));
      on("tool.call", { tool: "elsewhere" }, async ($, e) => $.log("elsewhere"));
    }
  `);
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  expect(ready.events).toEqual(["tool.call"]);
  expect(ready.observing).toEqual(["tool.call"]);
  expect(ready.tools).toEqual([]);
  await child.event("tool.call", opened("card"));
  await child.line("any recorder/card");
  await child.frame("handled");
  await child.event("tool.call", opened("card", "other"));
  await child.line("any other/card");
  await child.line("other card");
  await child.frame("handled");
  await child.request(1, "tool.call", call("card"));
  expect((await child.result(1)).error).toContain("No handler");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a mixed mod sends an observation to its observers and a call to its answerer", async () => {
  const { root, data } = await tooled(`
    export function register(on) {
      on("tool.call", async ($, e) => $.log("observed " + e.tool));
      on("tool.call", { server: "recorder", tool: "card" }, async ($, e) => {
        $.log("answered " + e.tool);
        return { content: [{ type: "text", text: "card" }] };
      });
    }
  `);
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  expect(ready.events).toEqual(["tool.call"]);
  expect(ready.observing).toEqual(["tool.call"]);
  expect(names(ready.tools)).toEqual(["card"]);
  await child.event("tool.call", opened("card"));
  expect((await child.frame("log")).message).toBe("observed card");
  await child.frame("handled");
  await child.request(1, "tool.call", call("card"));
  expect((await child.frame("log")).message).toBe("answered card");
  expect((await child.result(1)).value).toEqual({ content: [{ type: "text", text: "card" }] });
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("a request-only tool handler is not told about the model's tool blocks", async () => {
  const { root, data } = await tooled(`
    export function register(on) {
      on("tool.call", { tool: "note" }, async () => ({ content: [{ type: "text", text: "noted" }] }));
    }
  `);
  const child = new RunningMod(root, data);
  const ready = await child.frame("ready");
  expect(ready.events).toEqual(["tool.call"]);
  expect(ready.observing).toEqual([]);
  expect(names(ready.tools)).toEqual(["note"]);
  await child.request(1, "tool.call", call("note"));
  expect((await child.result(1)).value).toEqual({ content: [{ type: "text", text: "noted" }] });
  // The tool exists in the manifest but nothing answers it, and Splice is not offered it.
  await child.request(2, "tool.call", call("card"));
  expect((await child.result(2)).error).toContain("No handler");
  await child.stop();
  expect(await child.exited()).toBe(0);
});

test("an explicit own server filter answers every declared tool; a foreign one answers none", async () => {
  const own = await tooled(`
    export function register(on) {
      on("tool.call", { server: "recorder" }, async (_, e) => ({ content: [{ type: "text", text: e.tool }] }));
    }
  `);
  const child = new RunningMod(own.root, own.data);
  const ready = await child.frame("ready");
  expect(ready.observing).toEqual([]);
  expect(names(ready.tools)).toEqual(["card", "note"]);
  for (const [id, tool] of [[1, "card"], [2, "note"]] as const) {
    await child.request(id, "tool.call", call(tool));
    expect((await child.result(id)).value).toEqual({ content: [{ type: "text", text: tool }] });
  }
  await child.stop();
  expect(await child.exited()).toBe(0);
});

async function slowCommands(register: string) {
  const mod = await fixture("recorder", { commands: [{ name: "wait", description: "wait" }] });
  await Bun.write(join(mod.root, "hooks/register.ts"), register);
  return mod;
}

const waits = `
  export function register(on) {
    on("command.run", { command: "wait" }, async ($, e) => {
      await new Promise(done => $.clock.after(Number(e.args), done));
      return { text: "done" };
    });
  }
`;

async function results(child: RunningMod, count: number) {
  const byId = new Map<number, Record<string, unknown>>();
  while (byId.size < count) {
    const frame = await child.frame("result");
    byId.set(Number(frame.id), frame);
  }
  return byId;
}

test("a caller that gave up on a request does not free its slot while the handler still runs", async () => {
  const { root, data } = await slowCommands(waits);
  const child = new RunningMod(root, data);
  await child.frame("ready");
  for (let id = 1; id <= 16; id++) await child.request(id, "command.run", { command: "wait", args: "6000" });
  const abandoned = await results(child, 16);
  for (const frame of abandoned.values()) expect(frame.error).toContain("timed out");
  await child.request(17, "command.run", { command: "wait", args: "0" });
  expect((await child.result(17)).error).toContain("Too many requests");
  await Bun.sleep(1500);
  await child.request(18, "command.run", { command: "wait", args: "0" });
  expect((await child.result(18)).value).toEqual({ text: "done" });
  await child.stop();
  expect(await child.exited()).toBe(0);
}, 15_000);
