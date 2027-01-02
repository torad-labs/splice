import { Database } from "bun:sqlite";
import { chmodSync, closeSync, constants, fstatSync, lstatSync, mkdirSync, openSync, readFileSync, realpathSync, writeSync } from "node:fs";
import { dirname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { pathToFileURL } from "node:url";
import type {
  EventName, Filter, Handle, HooksFile, HostSessionRow, Json, ModError, ModLifecycle, ModManifest, ModStart, ModStop,
  On, Register, ToolDefinition, ToolInputSchema, ToolMeta, ToolResult, UiRenderAnswer, UiUri, ViewDeclaration,
} from "../contract/index.ts";

const LINE_BYTES = 256 * 1024;
const VALUE_BYTES = 64 * 1024;
const STORE_BYTES = 16 * 1024 * 1024;
const EVENT_MS = 5000;
const STOP_MS = 2000;
const SESSION_CALLS = 16;
const REQUEST_CALLS = 16;
const protocol = process.argv[2] === undefined ? null : Number(process.argv[2]);
const requests = ["sessions.list", "ui.render", "command.run", "tool.call"] as const satisfies readonly EventName[];
type RequestName = typeof requests[number];
const servedEvents = [
  "mod.start", "mod.stop", "session.start", "session.end", "turn.start", "request.send",
  "stream.event", "response.receive", "turn.complete", "request.tagged", ...requests,
] as const satisfies readonly EventName[];
const served = new Set<string>(servedEvents);
// Every event the contract declares is either served or named here with its refusal, so a new contract
// event cannot silently fall through as an unlabelled "not served yet".
const unserved = {
  "http.request": "http.request is not served yet.",
  "launch.prepare": "launch.prepare is not served yet; Splice does not run mod code while a session launches.",
} satisfies Record<Exclude<EventName, typeof servedEvents[number]>, string>;

type Payload = Readonly<Record<string, unknown>>;
type Next = (event: unknown) => Promise<unknown>;
type Handler = ($: Handle, event: Payload, next: Next) => unknown;
type Binding = { apply: Handler; filter?: Filter<RequestName>; recover?: Handler; request: boolean };

function object(value: unknown): value is Payload {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function diagnostic(error: unknown): ModError {
  return error instanceof Error
    ? { message: error.message.slice(0, 2048), name: error.name, stack: error.stack?.slice(0, 4096) }
    : { message: String(error).slice(0, 2048) };
}

// A handler can hand on an object it froze itself, whose children are still open, so a frozen parent is walked too.
function frozen<T>(value: T, seen = new Set<unknown>()): T {
  if (value && typeof value === "object" && !seen.has(value)) {
    seen.add(value);
    Object.freeze(value);
    for (const child of Object.values(value)) frozen(child, seen);
  }
  return value;
}

/**
 * A mod runs only code from its own folder. Splice hashes the installed copy, and nothing beside it is hashed, so an
 * import that resolves elsewhere (an absolute path, a link, a tsconfig alias, a node_modules folder above the mod)
 * would change what runs without changing what was checked. Bun's built-in modules (bun:, node:) are not files and
 * stay available. The contract is imported as types, which Bun erases before resolving anything.
 *
 * Bun asks `onResolve` only about relative and absolute specifiers, so that hook names the importer and the line
 * that reached outside. `onLoad` is told about every file Bun is about to read, after links and aliases are
 * followed, so it is the check that holds; it fires only for a path outside the root.
 */
function confineImports(name: string, root: string) {
  const prefix = root + sep;
  const escaped = prefix.replace(/[.*+?^${}()|[\]\\]/g, match => "\\" + match);
  const advice = "A mod may import only files inside its own folder and Bun's built-in modules (bun: and node:); " +
    "put a dependency inside the mod, for example in its node_modules.";
  Bun.plugin({
    name: "splice-mod-root",
    setup(build) {
      build.onResolve({ filter: /^(?:\.\.?\/|\/)/ }, args => {
        const importer = args.importer.startsWith(prefix) ? args.importer : join(root, "hooks");
        const target = resolve(dirname(importer), args.path);
        if (target === root || target.startsWith(prefix)) return undefined;
        throw new Error(`Mod ${name}: ${relative(root, importer)} imports ${args.path}, which is outside the mod's folder. ${advice}`);
      });
      const outside = new RegExp("^(?!" + escaped + ")");
      build.onLoad({ filter: outside, namespace: "file" }, args => {
        throw new Error(`Mod ${name}: ${args.path} is outside the mod's folder, so it was not loaded. ` +
          `An import reached it through a link, a tsconfig alias, a node_modules folder above the mod or a file: URL. ${advice}`);
      });
    },
  });
}

class Pipe {
  readonly #calls = new Map<number, ReturnType<typeof Promise.withResolvers<readonly HostSessionRow[]>>>();
  #sequence = 0;
  #closed = false;

  send(message: Payload): boolean {
    const bytes = Buffer.from(JSON.stringify(message) + "\n");
    if (bytes.length > LINE_BYTES + 1) return false;
    try {
      let sent = 0;
      while (sent < bytes.length) sent += writeSync(1, bytes, sent, bytes.length - sent);
      return true;
    } catch {
      return false; // The daemon closing its other end ends this pipe, not the mod's stop hook.
    }
  }

  sessions(): Promise<readonly HostSessionRow[]> {
    if (this.#closed) return Promise.reject(new Error("The Splice mod pipe is closed."));
    if (this.#calls.size >= SESSION_CALLS) return Promise.reject(new Error("Too many pending session requests."));
    const id = ++this.#sequence;
    const call = Promise.withResolvers<readonly HostSessionRow[]>();
    this.#calls.set(id, call);
    if (!this.send({ type: "call", method: "sessions.list", id })) {
      this.#calls.delete(id);
      call.reject(new Error("Could not reach Splice's session registry."));
    }
    return call.promise;
  }

  reply(message: Payload) {
    if (typeof message.id !== "number") return;
    const call = this.#calls.get(message.id);
    if (!call) return;
    this.#calls.delete(message.id);
    if (Array.isArray(message.rows)) call.resolve(frozen(message.rows) as readonly HostSessionRow[]);
    else call.reject(new Error(typeof message.error === "string" ? message.error : "Splice did not return sessions."));
  }

  close() {
    this.#closed = true;
    for (const call of this.#calls.values()) call.reject(new Error("The Splice mod pipe is closed."));
    this.#calls.clear();
  }

  async read(receive: (message: Payload) => void) {
    const buffer = new Uint8Array(LINE_BYTES);
    let used = 0;
    const input = (protocol === null ? Bun.stdin : Bun.file(protocol)).stream();
    for await (const chunk of input) {
      let offset = 0;
      while (offset < chunk.length) {
        const newline = chunk.indexOf(10, offset);
        const end = newline === -1 ? chunk.length : newline;
        const length = end - offset;
        if (used + length <= buffer.length) buffer.set(chunk.subarray(offset, end), used);
        used = Math.min(buffer.length + 1, used + length);
        if (newline !== -1) {
          this.#readLine(buffer, used, receive);
          used = 0;
        }
        offset = end + 1;
      }
    }
    if (used) this.#readLine(buffer, used, receive);
  }

  #readLine(buffer: Uint8Array, used: number, receive: (message: Payload) => void) {
    const message = used <= buffer.length ? this.#decode(buffer.subarray(0, used)) : null;
    if (message) receive(message);
    else this.send({ type: "dropped", count: 1 });
  }

  #decode(bytes: Uint8Array): Payload | null {
    try {
      const value: unknown = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
      return object(value) ? value : null;
    } catch {
      return null;
    }
  }
}

type StoreHandle = Handle["store"];

class Store implements StoreHandle {
  readonly #db: Database;

  constructor(directory: string) {
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    const file = join(directory, "store.sqlite");
    closeSync(openSync(file, "a", 0o600));
    chmodSync(file, 0o600);
    this.#db = new Database(file);
    const page = this.#db.query<{ page_size: number }, []>("PRAGMA page_size").get();
    if (!page) throw new Error("Could not read the mod store page size.");
    this.#db.exec(`PRAGMA max_page_count = ${Math.floor(STORE_BYTES / page.page_size)};
      CREATE TABLE IF NOT EXISTS values_by_key (key TEXT PRIMARY KEY, value TEXT NOT NULL);`);
  }

  async get(key: string): Promise<Json | undefined> {
    const row = this.#db.query<{ value: string }, [string]>("SELECT value FROM values_by_key WHERE key = ?").get(key);
    return row ? JSON.parse(row.value) as Json : undefined;
  }

  async set(key: string, value: Json): Promise<void> {
    const encoded = JSON.stringify(value);
    if (encoded === undefined || Buffer.byteLength(encoded) > VALUE_BYTES) {
      throw new Error("The mod store accepts JSON values of at most 64 KiB.");
    }
    try {
      this.#db.query("INSERT OR REPLACE INTO values_by_key VALUES (?, ?)").run(key, encoded);
    } catch (error) {
      if (object(error) && error.code === "SQLITE_FULL") throw new Error("The mod store is full (16 MiB).");
      throw error;
    }
  }

  async delete(key: string): Promise<void> {
    this.#db.query("DELETE FROM values_by_key WHERE key = ?").run(key);
  }

  async list(prefix = ""): Promise<readonly string[]> {
    const keys = this.#db.query<{ key: string }, []>("SELECT key FROM values_by_key ORDER BY key").all();
    return keys.map(row => row.key).filter(key => key.startsWith(prefix));
  }

  close() { this.#db.close(); }
}

// Paths in declarations are relative to the installed copy. Linked mods can change after
// installation; check the real target on each read, not just when the mod first starts.
class ModFiles {
  constructor(readonly root: string) {}

  text(file: string): string {
    const path = resolve(this.root, file);
    const outside = () => new Error(`${file} is outside the mod's folder.`);
    if (isAbsolute(file) || !path.startsWith(this.root + sep)) throw outside();
    const real = realpathSync(path);
    if (!real.startsWith(this.root + sep)) throw outside();
    const fd = openSync(real, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const stat = fstatSync(fd);
      if (!stat.isFile()) throw new Error(`${file} is not a regular file.`);
      if (stat.size > 1024 * 1024) throw new Error(`${file} exceeds 1 MiB.`);
      return new TextDecoder("utf-8", { fatal: true }).decode(readFileSync(fd));
    } finally {
      closeSync(fd);
    }
  }

  json(file: string): unknown {
    const source = this.text(file);
    try { return JSON.parse(source); }
    catch { throw new Error(`${file} is not valid JSON.`); }
  }

  optional(file: string): unknown {
    return lstatSync(join(this.root, file), { throwIfNoEntry: false }) ? this.json(file) : undefined;
  }
}

function present(value: unknown): value is string {
  return typeof value === "string" && value.trim().length > 0;
}

function pixels(value: unknown): boolean {
  return typeof value === "number" && Number.isFinite(value) && value > 0;
}

function matches(filter: Binding["filter"], e: Payload): boolean {
  if (!filter) return true;
  const slot = object(e.slot) ? e.slot : undefined;
  return (filter.server === undefined || filter.server === e.server) &&
    (filter.tool === undefined || filter.tool === e.tool) &&
    (filter.command === undefined || filter.command === e.command) &&
    (filter.surface === undefined || filter.surface === e.surface) &&
    (filter.slot === undefined || filter.slot === slot?.kind) &&
    (filter.page === undefined || filter.page === slot?.page);
}

class Surfaces {
  readonly tools: ToolDefinition[];

  constructor(readonly manifest: ModManifest, private readonly files: ModFiles) {
    this.tools = (manifest.tools ?? []).filter(tool => typeof tool === "string" || tool.answered_by !== "splice")
      .map(tool => this.#tool(typeof tool === "string" ? tool : tool.name));
  }

  /** What the manifest asks for that this version checks and lists, and does not act on. */
  get unserved(): string[] {
    const { name, tools = [], hooks = {}, config = {} } = this.manifest;
    const splice = tools.flatMap(tool => typeof tool !== "string" && tool.answered_by === "splice" ? [tool.name] : []);
    const said = (names: string[], what: string) => names.length ? [`Mod ${name}: ${what}: ${names.join(", ")}.`] : [];
    return [
      ...said(splice, "tools Splice answers are listed and not run yet"),
      ...said(Object.keys(hooks), "hook settings are listed and not applied yet"),
      ...said(Object.keys(config), "settings are listed and not read yet"),
    ];
  }

  #tool(name: string): ToolDefinition {
    if (!/^[a-z][a-z0-9_]*$/.test(name) || name.includes("__")) throw new Error(`Invalid tool name: ${name}.`);
    const base = `tools/${name}`;
    const schema = this.files.json(base + ".json");
    if (!object(schema) || schema.type !== "object") throw new Error(`${base}.json must have type object.`);
    const description = this.files.text(base + ".md").trim();
    if (!description) throw new Error(`${base}.md is empty.`);
    const tool = { name, description, inputSchema: schema as ToolInputSchema };
    const meta = this.files.optional(base + ".meta.json");
    if (meta === undefined) return tool;
    if (!object(meta) || (meta.ui !== undefined && !object(meta.ui))) throw new Error(`Invalid ${base}.meta.json.`);
    const visibility = meta.ui?.visibility;
    if (visibility !== undefined && (!Array.isArray(visibility) || !visibility.length ||
      visibility.some(value => value !== "model" && value !== "app"))) {
      throw new Error(`${base}.meta.json: ui.visibility must name model, app or both.`);
    }
    if (meta.ui?.resourceUri !== undefined) this.#view(meta.ui.resourceUri);
    return { ...tool, _meta: meta as ToolMeta };
  }

  #view(uri: unknown): ViewDeclaration {
    const view = this.manifest.views?.find(view => view.uri === uri);
    if (!view || !view.uri.startsWith("ui://")) throw new Error(`Undeclared view ${uri}.`);
    return view;
  }

  respond({ text, ui }: { text: string; ui: UiUri }): ToolResult {
    const { uri, name, mimeType = "text/html;profile=mcp-app" } = this.#view(ui);
    return { content: [{ type: "text", text }, { type: "resource_link", uri, name, mimeType }] };
  }

  // Decided once, when the handler registers. A model opening a tool block must never trigger a tool's side effects, so
  // a tool.call handler answers only when it names this mod's server or one tool and that selects a declared tool.
  // Unfiltered, or filtered to another server's tool, it is an observer.
  serves(event: EventName, filter: Binding["filter"]) {
    if (event === "tool.call") {
      return (filter?.server !== undefined || filter?.tool !== undefined) && this.#declares(filter);
    }
    return requests.some(name => name === event);
  }

  #declares(filter: Binding["filter"]): boolean {
    return this.tools.some(({ name }) => matches(filter, { server: this.manifest.name, tool: name }));
  }

  // The definitions a request handler selects: the ones Splice offers. A declared tool nothing answers is not offered.
  offered(bindings: readonly Binding[]): ToolDefinition[] {
    return this.tools.filter(({ name }) =>
      bindings.some(b => b.request && matches(b.filter, { server: this.manifest.name, tool: name })));
  }

  authorize(name: RequestName, e: Payload): UiRenderAnswer | undefined {
    if (e.session !== undefined && !present(e.session)) throw new Error("Invalid session.");
    switch (name) {
      case "tool.call": {
        const tool = this.tools.find(t => t.name === e.tool);
        if (!tool || e.server !== this.manifest.name) throw new Error(`Undeclared tool ${e.server}/${e.tool}.`);
        if ((e.caller !== "model" && e.caller !== "app") || (e.caller === "model" && !present(e.session)) ||
          !object(e.arguments)) throw new Error(`Invalid caller, session or arguments for ${tool.name}.`);
        const visibility = tool._meta?.ui?.visibility;
        if (visibility && !visibility.includes(e.caller)) throw new Error(`${e.caller} may not call ${tool.name}.`);
        break;
      }
      case "command.run":
        if (!this.manifest.commands?.some(c => c.name === e.command)) throw new Error(`Undeclared command ${e.command}.`);
        if (typeof e.args !== "string") throw new Error("Expected command args as text.");
        break;
      case "sessions.list":
        if (typeof e.allRows !== "boolean") throw new Error("Expected allRows as a boolean.");
        if (e.surface !== undefined) this.#surface(e.surface);
        break;
      case "ui.render":
        return this.#render(e);
    }
  }

  #surface(surface: unknown) {
    if (!present(surface) || (this.manifest.surfaces && !this.manifest.surfaces.includes(surface))) {
      throw new Error(`Unsupported surface ${surface}.`);
    }
  }

  #render(e: Payload): UiRenderAnswer | undefined {
    const slot = e.slot;
    if (!object(slot) || (e.theme !== "light" && e.theme !== "dark") || !pixels(e.width)) {
      throw new Error("Expected a slot, theme and positive width.");
    }
    this.#surface(e.surface);
    switch (slot.kind) {
      case "view": {
        const view = this.#view(slot.uri);
        if (view.file !== undefined) return { html: this.files.text(view.file), title: view.name };
        break;
      }
      case "page":
        if (!this.manifest.pages?.some(p => p.name === slot.page)) throw new Error(`Undeclared page ${slot.page}.`);
        break;
      case "row": {
        const prefix = this.manifest.name + ":";
        if (!present(slot.row) || !slot.row.startsWith(prefix) || !slot.row.slice(prefix.length).trim()) {
          throw new Error(`Not a row of this mod: ${slot.row}.`);
        }
        break;
      }
      default: throw new Error(`Unknown render slot ${slot.kind}.`);
    }
  }

  answer(name: RequestName, value: unknown) {
    if (name === "sessions.list" && Array.isArray(value)) return value; // Splice checks row ownership against its registry.
    if (object(value)) {
      if (name === "command.run" && typeof value.text === "string") return value;
      if (name === "ui.render" && present(value.html) && present(value.title) &&
        (value.height === undefined || pixels(value.height))) return value;
      if (name === "tool.call" && Array.isArray(value.content) && value.content.every(item => this.#content(item)) &&
        (value.isError === undefined || typeof value.isError === "boolean") &&
        (value.structuredContent === undefined || object(value.structuredContent)) &&
        (value._meta === undefined || object(value._meta))) return value;
    }
    throw new Error(`Invalid answer to ${name}.`);
  }

  #content(item: unknown): boolean {
    if (!object(item)) return false;
    if (item.type === "text") return typeof item.text === "string";
    if (item.type !== "resource_link" || !present(item.uri) || !present(item.name)) return false;
    if (item.uri.startsWith("ui://")) this.#view(item.uri);
    return item.mimeType === undefined || present(item.mimeType);
  }
}

class Hooks {
  readonly #byEvent = new Map<EventName, Binding[]>();
  readonly #warned = new Set<string>();
  readonly refused = new Set<string>();
  readonly on: On = ((event: EventName, filterOrHandler: unknown, handler?: Handler) => {
    const apply = (typeof filterOrHandler === "function" ? filterOrHandler : handler) as Handler;
    const filter = object(filterOrHandler) ? filterOrHandler as Filter<RequestName> : undefined;
    const binding: Binding = { apply, filter, request: this.surfaces.serves(event, filter) };
    if (served.has(event)) {
      const bindings = this.#byEvent.get(event) ?? [];
      bindings.push(binding);
      this.#byEvent.set(event, bindings);
    } else {
      const reason = Object.hasOwn(unserved, event) ? unserved[event as keyof typeof unserved] : `${event} is not served yet.`;
      this.refused.add(`Mod ${this.name}: ${reason}`);
    }
    return { catch(recover: Handler) { binding.recover = recover; return this; } };
  }) as On;

  constructor(readonly surfaces: Surfaces, private readonly pipe: Pipe, private readonly handle: Handle) {}

  get name() { return this.surfaces.manifest.name; }

  get events(): EventName[] { return Array.from(this.#byEvent.keys()); }

  /** The served events that have an observer. A request-only event is never observed, so Splice sends it no metadata. */
  get observing(): EventName[] {
    return Array.from(this.#byEvent).filter(([, bindings]) => bindings.some(b => !b.request)).map(([event]) => event);
  }

  get tools(): ToolDefinition[] { return this.surfaces.offered(this.#byEvent.get("tool.call") ?? []); }

  async dispatch(name: string, payload: Payload, maxMs: number, abort?: AbortSignal) {
    const handlers = (this.#byEvent.get(name as EventName) ?? []).filter(b => !b.request && matches(b.filter, payload));
    if (abort?.aborted) return false;
    if (handlers.length === 0) return true;
    const event = frozen(payload);
    const finished = Promise.withResolvers<boolean>();
    let active = true;
    const abandon = () => { active = false; finished.resolve(false); };
    const timer = setTimeout(() => {
      this.pipe.send({ type: "timeout", event: name, message: `handler exceeded ${maxMs / 1000} s; abandoned the event` });
      active = false;
      finished.resolve(true);
    }, maxMs);
    abort?.addEventListener("abort", abandon, { once: true });
    const visit = async (index: number): Promise<void> => {
      const binding = handlers[index];
      if (!active || !binding) return;
      let rest: Promise<void> | undefined;
      const follow = () => rest ??= Promise.resolve().then(() => visit(index + 1));
      const invoke = async (handler: Handler, argument: Payload) => {
        const value = await handler(this.handle, argument, async changed => {
          if (!active) return;
          if (changed !== argument) this.#unchanged(name);
          await follow();
        });
        if (active && value !== undefined) this.#unchanged(name);
      };
      try {
        await invoke(binding.apply, event);
      } catch (error) {
        if (active) {
          const info = this.#error(name, error);
          if (binding.recover) {
            try { await invoke(binding.recover, frozen({ ...event, error: info })); }
            catch (caught) { if (active) this.#error(name, caught); }
          }
        }
      }
      if (active) await follow();
    };
    try {
      return await Promise.race([visit(0).then(() => true), finished.promise]);
    } finally {
      active = false;
      clearTimeout(timer);
      abort?.removeEventListener("abort", abandon);
    }
  }

  // Unlike an observation, a request stops at the first answer. Its continuation and
  // deadline belong to this request, even while another one is waiting for host rows.
  // `release` runs once, when no handler of this request is still running. A deadline or an abandoned caller ends the
  // wait for the answer, not the handler, so the host counts a request until its handlers have really returned.
  async request(name: RequestName, payload: Payload, abort: AbortSignal, release: () => void) {
    try { abort.throwIfAborted(); }
    catch (error) { release(); throw error; }
    const handlers = this.#byEvent.get(name) ?? [];
    let active = true;
    let running = 0;
    let visited = false;
    const settle = () => { if (visited && running === 0) release(); };
    const run = async (handler: Handler, event: Payload, next: Next) => {
      running++;
      try { return await handler(this.handle, event, next); }
      finally { running--; settle(); }
    };
    const visit = async (index: number, event: Payload): Promise<unknown> => {
      if (!active) throw new Error(`${name} ended.`);
      const view = this.surfaces.authorize(name, event);
      if (view) return view;
      let binding = handlers[index];
      while (binding && (!binding.request || !matches(binding.filter, event))) binding = handlers[++index];
      if (!binding) {
        if (name === "sessions.list") return this.handle.sessions.list();
        throw new Error(`No handler answered ${name}.`);
      }
      let rest: Promise<unknown> | undefined;
      const follow = async (changed: unknown) => {
        if (changed === event) return visit(index + 1, event);
        if (!object(changed)) throw new Error("next() requires the event.");
        if (changed.session !== payload.session || changed.caller !== payload.caller || changed.turn !== payload.turn) {
          throw new Error("next() cannot change the caller, session or turn.");
        }
        const { error: _error, ...forward } = changed;
        return visit(index + 1, frozen(forward));
      };
      const next: Next = changed => rest ??= follow(changed);
      try {
        return await run(binding.apply, event, next);
      } catch (error) {
        if (!active || !binding.recover) throw error;
        return run(binding.recover, frozen({ ...event, error: diagnostic(error) }), next);
      }
    };
    const end = Promise.withResolvers<never>();
    const stop = () => end.reject(new Error("Mod stopped."));
    abort.addEventListener("abort", stop, { once: true });
    const timer = setTimeout(() => end.reject(new Error(`Handler timed out after ${EVENT_MS / 1000} s.`)), EVENT_MS);
    const work = visit(0, frozen(payload));
    work.then(() => { visited = true; settle(); }, () => { visited = true; settle(); });
    try {
      return this.surfaces.answer(name, await Promise.race([work, end.promise]));
    } finally {
      active = false;
      clearTimeout(timer);
      abort.removeEventListener("abort", stop);
    }
  }

  #unchanged(event: string) {
    if (this.#warned.has(event)) return;
    this.#warned.add(event);
    this.handle.log(`A handler for ${event} passed a changed event to next() or returned a value; ` +
      "Register<\"full\"> is not served, so in this version of Splice that has no effect on the turn.");
  }

  #error(event: string, error: unknown): ModError {
    const info = diagnostic(error);
    this.pipe.send({ type: "error", event, message: info.message });
    return info;
  }
}

class Host {
  readonly #pipe = new Pipe();
  readonly #stop = Promise.withResolvers<string>();
  readonly #admission = Promise.withResolvers<boolean>();
  readonly #started = Promise.withResolvers<Hooks>();
  readonly #abort = new AbortController();
  #eventPending = false;
  #requests = 0;

  constructor(private readonly name: string, private readonly root: string, private readonly data: string) {}

  async run(): Promise<number> {
    // Protocol stdout is reserved; an author's console output belongs in the mod's stderr log.
    console.log = console.info = console.debug = console.error.bind(console);
    void this.#pipe.read(message => this.#receive(message)).catch(error => {
      this.#pipe.send({ type: "error", event: "mod pipe", message: diagnostic(error).message });
    }).finally(() => {
      this.#pipe.close();
      this.#shutdown("daemon stop");
    });
    // The owner writes our pid and birth before releasing us to run installed code.
    if (!(await this.#admission.promise)) return 0;
    let store: Store | undefined;
    try {
      const root = realpathSync(this.root); // Bun reports real paths, and a linked mod's folder may be a link.
      confineImports(this.name, root);
      const files = new ModFiles(root);
      const manifest = files.json(".splice-mod/mod.json") as ModManifest;
      if (manifest.name !== this.name) throw new Error(`Mod ${this.name}: the installed manifest has a different name.`);
      const surfaces = new Surfaces(manifest, files);
      store = new Store(this.data);
      const hooks = new Hooks(surfaces, this.#pipe, this.#handle(store, surfaces));
      await this.#load(hooks.on, files);
      if (this.#abort.signal.aborted) return 0;
      const notice = `Mod ${this.name}: turn handlers observe only; Register<"full"> is not served.`;
      const refused = [...hooks.refused];
      if (!this.#pipe.send({
        type: "ready", events: hooks.events, observing: hooks.observing, notice, refused, declared_not_served: surfaces.unserved,
        version: Bun.version, tools: hooks.tools,
      })) throw new Error(`Mod ${this.name}: could not send declarations (256 KiB maximum).`);
      const lifecycle = { mod: this.name, version: manifest.version } satisfies ModLifecycle;
      const start = { ...lifecycle, served: hooks.events, refused } satisfies ModStart;
      await hooks.dispatch("mod.start", start, EVENT_MS, this.#abort.signal);
      this.#started.resolve(hooks);
      const reason = await this.#stop.promise;
      await hooks.dispatch("mod.stop", { ...lifecycle, reason } satisfies ModStop, STOP_MS);
      return 0;
    } catch (error) {
      this.#pipe.send({ type: "load-failed", why: diagnostic(error).message });
      return 1;
    } finally {
      store?.close();
    }
  }

  async #load(on: On, files: ModFiles) {
    const directory = resolve(files.root, "hooks");
    const hooks = files.optional("hooks/hooks.json") as HooksFile | undefined;
    if (hooks === undefined) return;
    for (const specifier of hooks.modules) {
      const module = resolve(directory, specifier);
      if (!module.startsWith(directory + sep)) throw new Error(`${specifier} is outside hooks/.`);
      const { register } = await import(pathToFileURL(module).href) as { register: Register };
      if (typeof register !== "function") throw new Error(`${specifier} does not export register(on).`);
      await register(on);
    }
  }

  #receive(message: Payload) {
    if (message.type === "start") this.#admission.resolve(true);
    else if (message.type === "reply") this.#pipe.reply(message);
    else if (message.type === "request" && typeof message.id === "number" && Number.isSafeInteger(message.id)) {
      void this.#request(message.id, message.name, message.payload);
    } else if (message.type === "stop") this.#shutdown(typeof message.reason === "string" ? message.reason : "daemon stop");
    else if (message.type === "event" && typeof message.name === "string" && object(message.payload) && !this.#eventPending) {
      this.#eventPending = true;
      void this.#event(message.name, message.payload);
    } else {
      this.#pipe.send({ type: "dropped", count: 1 });
    }
  }

  // At most REQUEST_CALLS requests exist at once, counted from arrival until their handlers have returned, so a caller
  // that gave up on a call, or a handler that never ends, cannot grow the work this process holds.
  async #request(id: number, event: unknown, payload: unknown) {
    if (this.#requests >= REQUEST_CALLS) {
      this.#pipe.send({ type: "result", id, error: `Too many requests in progress (${REQUEST_CALLS} at most).` });
      return;
    }
    this.#requests++;
    let released = false;
    const release = () => { if (!released) { released = true; this.#requests--; } };
    let handed = false;
    try {
      const name = requests.find(key => key === event);
      if (!name || !object(payload)) throw new Error(`Invalid request: ${event}.`);
      const hooks = await this.#started.promise;
      handed = true;
      const value = await hooks.request(name, payload, this.#abort.signal, release);
      if (!this.#pipe.send({ type: "result", id, value })) throw new Error("Could not send answer (256 KiB maximum).");
    } catch (error) {
      if (!handed) release();
      // The daemon adds the mod and event names when it delivers this refusal.
      this.#pipe.send({ type: "result", id, error: diagnostic(error).message });
    }
  }

  async #event(name: string, payload: Payload) {
    let handled = false;
    try {
      const hooks = await this.#started.promise;
      handled = name === "mod.start" || name === "mod.stop" ||
        await hooks.dispatch(name, payload, EVENT_MS, this.#abort.signal);
    } catch (error) {
      this.#pipe.send({ type: "error", event: name, message: diagnostic(error).message });
    } finally {
      this.#eventPending = false;
      this.#pipe.send({ type: handled ? "handled" : "aborted" });
    }
  }

  #shutdown(reason: string) {
    this.#admission.resolve(false);
    this.#stop.resolve(reason);
    this.#abort.abort();
  }

  #handle(store: Store, surfaces: Surfaces): Handle {
    const handle: Handle = {
      store,
      clock: {
        now: Date.now,
        after: (ms, fn) => {
          const timer = setTimeout(() => {
            void Promise.resolve().then(fn).catch(error => {
              this.#pipe.send({ type: "error", event: "$.clock.after", message: diagnostic(error).message });
            });
          }, ms);
          return () => clearTimeout(timer);
        },
      },
      log: message => {
        if (!this.#pipe.send({ type: "log", message })) this.#pipe.send({ type: "log-dropped", count: 1 });
      },
      sessions: {
        list: () => this.#pipe.sessions(),
        invalidate: () => { this.#pipe.send({ type: "invalidate" }); },
      },
      ui: { respond: answer => surfaces.respond(answer) },
    };
    return frozen(handle);
  }
}

async function main() {
  try {
    const { SPLICE_MOD_NAME: name, SPLICE_MOD_ROOT: root, SPLICE_MOD_DATA: data } = process.env;
    if (!name || !root || !data) throw new Error("The mod host must be started by Splice.");
    if (protocol !== null) void Bun.stdin.arrayBuffer().then(stopOwnGroup, stopOwnGroup);
    return await new Host(name, root, data).run();
  } catch (error) {
    new Pipe().send({ type: "load-failed", why: diagnostic(error).message });
    return 1;
  }
}

let cleanup: Promise<void> | undefined;
function stopOwnGroup(): Promise<void> {
  // In a guarded run this live host leads its own group. Keep that ID pinned
  // until the last signal, even if the guardian was killed and cannot reap us.
  return cleanup ??= (async () => {
    process.on("SIGTERM", () => {});
    process.kill(-process.pid, "SIGTERM");
    await Bun.sleep(250);
    process.kill(-process.pid, "SIGKILL");
  })();
}

const code = await main();
// Finish group cleanup even if the lifeline callback has not run yet.
if (protocol !== null) await stopOwnGroup();
process.exit(code);
