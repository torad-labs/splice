/**
 * The Splice Mods v2 contract: every shape a mod and Splice exchange, as TypeScript declarations.
 * It declares more than this version of Splice runs; mods/README.md, "What runs today", says which part runs.
 *
 * A mod is a small folder a person installs into Splice. It watches or changes what passes through
 * Splice (a session starting, a turn, a tool call), adds rows and views to any app that shows
 * Splice's sessions, and gives the model tools that draw UI in a conversation. Splice's core holds
 * no code for any one mod.
 *
 * Each mod runs in its own Bun process. Lifecycle, session, turn and authorized request.tagged
 * events are observations: next() only visits other observers, never changes a turn. sessions.list,
 * ui.render, command.run and calls to the mod's own declared tools are requests with answers.
 * Among events only http.request and launch.prepare remain unserved; the wider Register<"full">
 * surface is not served either.
 *
 * Use Register (the default, "observe") for tool-block observations, Register<"serve"> for a mod's
 * own tools. A tool.call registration answers only when its filter names this mod's own server or
 * one of its declared tools; an unfiltered one, or one for another server's tool, observes the
 * model opening a tool block and never answers. A mixed mod can hold both.
 * Both served surfaces see metadata only on turns. Register<"full"> describes a wider contract with
 * mutable requests and streams, and is NOT served: its turn shapes are kept for reference only,
 * and handlers cannot change, answer or drop a turn. `launch.prepare` and `http.request` are
 * declared by the contract but refused at load.
 *
 * The author's page is mods/README.md. A mod imports these declarations as types only:
 *
 *   import type { Register } from "<splice>/mods/contract/index.ts";
 *   export const register: Register = on => { on("session.start", async ($, e, next) => { ... }) };
 */

// ---------------------------------------------------------------------------------------------
// Values

/** A JSON value: what crosses between a mod and Splice is always plain JSON. */
export type Json = null | boolean | number | string | readonly Json[] | { readonly [key: string]: Json };
export type JsonObject = { readonly [key: string]: Json };

/** A view's address. A tool's answer names one; `ui.render` answers one; `mod.json` declares each. */
export type UiUri = `ui://${string}`;

/** A moment as an ISO 8601 string with its offset, e.g. "2026-11-25T18:00:00-06:00". */
export type Instant = string;

/**
 * Labels set where a session is launched, one environment variable each:
 * `SPLICE_LABEL_<KEY>=<value>` arrives here as `{ "<key>": "<value>" }`.
 *
 * Rules, checked at launch (a variable that breaks one is left out and said to the person by name):
 * - KEY is 1–32 characters of A–Z, 0–9 and `_`, starting with a letter. It arrives lowercased, so
 *   `SPLICE_LABEL_TICKET=…` is `labels.ticket`. Environment names are upper case by custom and case
 *   is not portable across shells, so the label key is one case on the wire and cannot collide.
 * - value is 0–256 bytes of UTF-8 with no control characters (no newline, no tab, no NUL).
 * - at most 16 labels per session.
 * Why bounded: labels ride on session events and on the normalized row in `GET /api/sessions?kind=all`,
 * read by apps polling the list, so a session's labels must stay a few kilobytes at
 * most however a launcher sets them; and they are for keys a reader filters on (a ticket, a
 * project, a lane), not a place to carry documents.
 */
export type Labels = { readonly [key: string]: string };

// ---------------------------------------------------------------------------------------------
// The package: .splice-mod/mod.json

/**
 * `.splice-mod/mod.json`. Every path in it is relative to the mod's root, the folder a person
 * installs, so `tools/` and `hooks/` sit at the root beside `.splice-mod/`, never inside it.
 *
 *   <mod>/
 *     .splice-mod/mod.json
 *     hooks/hooks.json         { "modules": ["./register.ts"] }
 *     hooks/register.ts        export const register: Register = on => { ... }
 *     tools/<name>.json        a tool's input schema (JSON Schema, type object)
 *     tools/<name>.md          a tool's description
 *     tools/<name>.meta.json   a tool's _meta, optional
 *
 * What a session or an app must see before, or apart from, the mod running is declared here; what
 * varies per request is answered by a hook. There is no tool, command or view registration at run
 * time (see mods/README.md for why).
 */
export interface ModManifest {
  /** The mod's name: `[a-z][a-z0-9]*`, at most 40 characters, the rule a mode's name follows, since
   *  it names the mod's MCP server and so sits in the model's `mcp__<server>__<tool>` names. It prefixes the
   *  mod's rows (`<name>:<id>`), names its MCP server, and is what `SPLICE_MODS_OFF` lists. */
  readonly name: string;
  /** Semantic version, e.g. "0.1.0". */
  readonly version: string;
  /** One or two sentences shown to the person at install. */
  readonly description: string;
  readonly author?: string;
  /** The apps the mod adds rows, pages or views to, by name, e.g. ["console", "desktop"]. Absent:
   *  every app that shows Splice's sessions. */
  readonly surfaces?: readonly string[];
  /** What the mod uses, shown to the person at install, which is their yes to it. Splice withholds what a mod uses
   *  and was not granted, keeps the rest of it running and offers the grant (`ModCatalogEntry.missing`). */
  readonly capabilities?: readonly Capability[];
  /** Tools, each a name or an object (`ToolDeclaration`). A name is `[a-z][a-z0-9_]*` with no `__`, read the way a mode's tools are read: the
   *  model is offered `mcp__<mod>__<tool>`, at most 64 characters in all. Each has `tools/<name>.json` (input schema) and `tools/<name>.md` (description),
   *  and may have `tools/<name>.meta.json` (its `_meta`). Splice offers them to a session on the
   *  mod's own MCP server. */
  readonly tools?: readonly (string | ToolDeclaration)[];
  /** Each event's limits. Checked and listed; no event is run by them yet. */
  readonly hooks?: { readonly [E in EventName]?: HookSettings };
  /** The settings the administrator fills, by name: 1–40 characters of a–z, 0–9 and `_`, starting with a letter.
   *  Checked and listed; no value is read yet. */
  readonly config?: { readonly [name: string]: ConfigSetting };
  /** Pages an app opens. The mod answers `ui.render` with `slot: { kind: "page", page: name }`. */
  readonly pages?: readonly PageDeclaration[];
  /** Commands a person runs. The mod answers `command.run` with the command's name. */
  readonly commands?: readonly CommandDeclaration[];
  /** Views a tool's answer may return. */
  readonly views?: readonly ViewDeclaration[];
}

// App discovery uses the installed manifest, not a running hook.
export const MOD_CATALOG_PATH = "/api/mods";

/**
 * `GET /api/mods`: every extension this Splice has, whatever runs it. The installed TypeScript mods come first,
 * disabled and failed ones included; after them the modes, a served project's archives and the capabilities of
 * splice.toml. An app that shows mods alone keeps the entries whose `runtime` is `"ts"`.
 */
export interface ModCatalogResponse {
  readonly mods: readonly CatalogEntry[];
}

export type CatalogEntry = ModCatalogEntry | ModeCatalogEntry | CapabilityCatalogEntry;

/** How an extension runs: its own Bun process, inside the daemon (built in, or from a JAR), or a worker Splice calls. */
export type ExtensionRuntime = "ts" | "builtin" | "jar" | "http" | "mcp";

/** Where an extension is declared. `text` says it in one line; the other fields are its parts, where it has them. */
export interface ExtensionDeclared {
  readonly where: "installed" | "linked" | "mods-folder" | "project" | "splice.jar" | "splice.toml";
  /** The manifest, archive or configuration file. */
  readonly path?: string;
  /** The table of splice.toml, e.g. `capabilities.ledger` or `mods.jar`. */
  readonly table?: string;
  /** The project folder whose sessions it serves. */
  readonly project?: string;
  readonly text: string;
}

/** What every entry says of itself, whatever kind of extension it is. */
export interface ExtensionFields {
  /** Unique in the list: the kind, a colon, and the name the kind knows it by. */
  readonly id: string;
  readonly extension: "mod" | "mode" | "capability";
  readonly runtime: ExtensionRuntime;
  /** Words that complete "Runs as …". */
  readonly runs: string;
  readonly declared: ExtensionDeclared;
}

/** The app-facing fields of a TypeScript mod's entry. The runner may also supply operational diagnostics. */
export interface ModCatalogEntry extends ModManifest, ExtensionFields {
  readonly extension: "mod";
  readonly runtime: "ts";
  readonly enabled: boolean;
  readonly state: "starting" | "running" | "restarting" | "stuck" | "failed" | "disabled";
  /** The capabilities a person granted it, by installing it or since. */
  readonly granted: readonly Capability[];
  /** What the running mod uses and was not granted. Splice withholds it until a person runs `command`. */
  readonly missing: readonly MissingCapability[];
}

export interface MissingCapability {
  readonly capability: Capability;
  /** The events, tools and settings that need it. */
  readonly uses: readonly string[];
  /** One sentence or two that say what is withheld. */
  readonly text: string;
  /** The command that grants it. */
  readonly command: string;
}

/**
 * A mode: tools and hooks that run inside the daemon. The entry is the mode's row of `GET /api/modes` with the shared
 * fields added; only the fields an app needs to name it are declared here. `project` is present on an archive of a
 * trusted project, which serves that project's sessions alone.
 */
export interface ModeCatalogEntry extends ExtensionFields {
  readonly extension: "mode";
  readonly runtime: "builtin" | "jar";
  readonly name: string;
  readonly display_name: string;
  readonly summary: string;
  readonly kind: "door" | "mcp";
  readonly project?: string;
}

/** A capability of splice.toml: a worker Splice calls around a turn, or offers to the model as a tool. */
export interface CapabilityCatalogEntry extends ExtensionFields {
  readonly extension: "capability";
  readonly runtime: "http" | "mcp" | "builtin";
  readonly name: string;
  /** Whether it is on for any provider. */
  readonly enabled: boolean;
  /** The providers it is on for. */
  readonly heads: readonly string[];
  readonly worker:
    | { readonly kind: "http"; readonly url: string }
    | { readonly kind: "mcp"; readonly server: string; readonly tool: string }
    | { readonly kind: "builtin"; readonly name: string };
}

/** What a mod may be granted. mods/README.md says what needs which. */
export type Capability =
  | "watch-sessions" // reads session.start / session.end
  | "change-launch" // changes a process's environment, arguments or MCP configuration
  | "watch-turns" // reads turn, request, stream and response events
  | "change-requests" // changes what is sent to a model or what comes back
  | "answer-tools" // answers tool calls on its own server
  | "add-rows" // adds or changes rows in the session list
  | "draw-ui" // draws pages, rows' views or tool views
  | "run-commands" // answers commands a person runs
  | "serve-http" // answers HTTP requests under its own path
  | "read-bodies" // reads what a request or a response says, not only its metadata
  | "splice-tools" // gives the model tools that Splice answers inside the turn
  | "use-secrets"; // reads secrets the administrator names in the mod's settings

/** One event's limits. NOT ACTED ON yet: Splice checks and lists them. */
export interface HookSettings {
  /** Whole seconds a handler may take. */
  readonly timeout_s?: number;
  /** What happens to the turn when the handler fails or runs out of time: `open` goes on without the mod, `closed`
   *  refuses the turn. */
  readonly on_failure?: "open" | "closed";
  /** A whole number. Mods run lowest first. */
  readonly order?: number;
  /** What answers the event in place of code in the mod. */
  readonly worker?: ModWorker;
}

/** A tool with its settings. `{ "name": "x" }` means the same as `"x"`. */
export type ToolDeclaration = HarnessToolDeclaration | SpliceToolDeclaration;

/** A tool the harness lists and calls on the mod's own MCP server. */
export interface HarnessToolDeclaration {
  readonly name: string;
  readonly answered_by?: "harness";
}

/** A tool Splice answers inside the turn. NOT RUN yet: Splice checks and lists it, and offers it to no model. */
export interface SpliceToolDeclaration {
  readonly name: string;
  readonly answered_by: "splice";
  /** How the client is told the tool ran: with its name (the default), or without it. */
  readonly shown?: "named" | "unnamed";
  /** `pause` (the default) holds the turn until the tool answers, `background` lets it go on, and `return` makes the
   *  tool's result the end of the reply. */
  readonly flow?: "pause" | "background" | "return";
  /** Whole seconds, or `cache`: until just before the provider's cached copy of the conversation goes cold. */
  readonly timeout_s?: number | "cache";
  /** `fail` (the default) tells the model the tool ran out of time, `refuse` refuses the turn, and `background` lets
   *  the turn go on and delivers the result later. */
  readonly on_timeout?: "fail" | "refuse" | "background";
  /** Keep the provider's cache warm while the tool holds the turn: nudge `before_s` seconds before it goes cold, at
   *  most `max` times. */
  readonly keep_warm?: boolean | { readonly before_s?: number; readonly max?: number };
  /** Whether the tool reports progress while it runs. */
  readonly progress?: boolean;
  /** What answers the tool in place of code in the mod. */
  readonly worker?: ModWorker;
}

/** A service that answers in place of code in the mod. `${config.<name>}` in `url` stands for a setting, and `auth`
 *  is always one: the name of a `secret` setting, never a key written in the manifest. */
export type ModWorker =
  | { readonly kind: "http"; readonly url: string; readonly auth?: `\${config.${string}}` }
  | { readonly kind: "mcp"; readonly server: string; readonly tool: string };

/** A setting the administrator fills. One without a `default` has to be filled; a secret never has a default. */
export type ConfigSetting = { readonly description?: string } & (
  | { readonly type: "string"; readonly default?: string }
  | { readonly type: "number"; readonly default?: number }
  | { readonly type: "boolean"; readonly default?: boolean }
  | { readonly type: "secret"; readonly default?: never }
);

export interface PageDeclaration {
  /** 1–40 characters of a–z, 0–9 and `-`. */
  readonly name: string;
  /** What the app shows as the page's title before the mod answers. */
  readonly title: string;
}

export interface CommandDeclaration {
  /** 1–40 characters of a–z, 0–9 and `-`. */
  readonly name: string;
  readonly description: string;
}

/**
 * A `ui://` view a tool's answer may return. With `file`, the view is that static HTML, relative to
 * the mod's root; without it, the mod answers `ui.render` with `slot: { kind: "view", uri }`.
 */
export interface ViewDeclaration {
  readonly uri: UiUri;
  readonly name: string;
  /** Default "text/html;profile=mcp-app". */
  readonly mimeType?: string;
  readonly file?: string;
}

/** `hooks/hooks.json`: the modules that export `register`, relative to `hooks/`. */
export interface HooksFile {
  readonly modules: readonly string[];
}

// ---------------------------------------------------------------------------------------------
// Tools: tools/<name>.json, tools/<name>.md, tools/<name>.meta.json

/** `tools/<name>.json`: the tool's input, as a JSON Schema whose type is object. */
export interface ToolInputSchema {
  readonly type: "object";
  readonly properties?: { readonly [name: string]: boolean | JsonObject };
  readonly required?: readonly string[];
  readonly additionalProperties?: boolean | JsonObject;
  readonly description?: string;
  readonly $schema?: string;
  readonly [keyword: string]: Json | undefined;
}

/** Who may call a tool: `model` is the model in the conversation, `app` is a row's action or a view. */
export type ToolVisibility = "model" | "app";

/**
 * `tools/<name>.meta.json`, the tool's `_meta`. `{ "ui": { "visibility": ["app"] } }` marks a tool
 * for views and actions only: Splice leaves it out of the `tools/list` it writes for the session,
 * and still answers a call to it from a row's action or a view. Splice checks the calling
 * surface at invocation too; clients need not enforce the visibility annotation.
 */
export interface ToolMeta {
  readonly ui?: {
    /** Absent: ["model", "app"]. */
    readonly visibility?: readonly ToolVisibility[];
    /** The view this tool's answers draw in. Must be a view the manifest declares. */
    readonly resourceUri?: UiUri;
  };
  readonly [key: string]: Json | undefined;
}

/** A tool as Splice assembles it from the three files and writes it into `tools/list`. */
export interface ToolDefinition {
  readonly name: string;
  readonly description: string;
  readonly inputSchema: ToolInputSchema;
  readonly _meta?: ToolMeta;
}

/** What a tool call answers, in MCP's shape. `$.ui.respond` builds one that carries a view. */
export interface ToolResult {
  readonly content: readonly ToolContent[];
  readonly structuredContent?: JsonObject;
  readonly isError?: boolean;
  readonly _meta?: JsonObject;
}

export type ToolContent =
  | { readonly type: "text"; readonly text: string }
  | { readonly type: "resource_link"; readonly uri: string; readonly name: string; readonly mimeType?: string };

// ---------------------------------------------------------------------------------------------
// Rows: the normalized v2 list, not the legacy SessionsRoutes wire

/**
 * Only `GET /api/sessions?kind=all` returns the v2 envelope below. Plain `GET /api/sessions`
 * stays on SessionsRoutes: `sessions` (with `session_id` and `waiting_for`), `reading`,
 * `note_versions`, `gone_mark` and, when present, `gone_held`, `gone_older` and `error`.
 * Build the legacy response from host sessions alone, without invoking the mod onion.
 */
export const ALL_ROWS_QUERY = "kind=all";

export interface SessionsListResponse {
  readonly rows: readonly SessionRow[];
  /** Changes when a mod invalidates the list or the serving roster changes. */
  readonly revision: number;
}

/** The one status set every row shares, so an app draws every mod's rows alike. */
export type RowStatus =
  | "working"
  | "waiting" // waiting on the person
  | "paused"
  | "done"
  | "failed";

export type SessionRow = HostSessionRow | ModSessionRow;

export interface HostSessionRow extends RowFields {
  /** The harness's own session ID (the legacy wire's `session_id`), never containing `:`. */
  readonly id: string;
  readonly kind: "session";
  readonly mod?: never;
  readonly actions?: never;
}

/**
 * At the v2 boundary, Splice validates rows added or changed by each handler against that mod's
 * installed manifest, not against the row's own ownership claim. A new row must name the mod,
 * use its exact prefix and a nonempty local ID, and must not claim the host-reserved `session`
 * kind. A host row's identity must come from the host listing, not from mod output. Actions
 * must name local tools declared by that same mod and visible to apps; reject a row attributed
 * to another mod or with an invalid action or more than four actions. These checks protect
 * display and compatibility, not authorization to call a tool.
 */
export interface ModSessionRow extends RowFields {
  readonly id: `${string}:${string}`;
  /** A mod-defined kind, e.g. "task". The host reserves "session". */
  readonly kind: string;
  readonly mod: string;
  /** At most four, drawn as buttons in order. */
  readonly actions?: readonly [] | readonly [RowAction] | readonly [RowAction, RowAction]
    | readonly [RowAction, RowAction, RowAction] | readonly [RowAction, RowAction, RowAction, RowAction];
}

interface RowFields {
  /** The row this one sits under: a session's `id` or another row's `id`. When no row in the same
   *  answer carries that id, Splice keeps the row at the top level and reports that its parent was
   *  not found, naming the mod, the row and the missing id, where the person sees a mod's state. A
   *  hierarchy that silently collapses would look the same as a mod with no hierarchy. */
  readonly parent?: string;
  readonly title: string;
  readonly status: RowStatus;
  readonly progress?: RowProgress;
  /** What the row needs from the person. On a session's row this carries what `waiting_for` says. */
  readonly needs?: RowNeeds;
  /** The session's labels, or the labels a mod gives its row. */
  readonly labels?: Labels;
}

export interface RowProgress {
  readonly done: number;
  readonly total: number;
}

export interface RowNeeds {
  readonly text: string;
  readonly deadline?: Instant;
}

/**
 * A button a reader draws on a row. Pressing it calls `tool` on the row's own mod's server with
 * `arguments`, plus the input's value under `input.name` when there is an input. An action names
 * the bare name of a tool declared by its own mod and visible to apps, never a qualified MCP name.
 */
export interface RowAction {
  readonly label: string;
  readonly tool: string;
  readonly arguments?: JsonObject;
  /** Ask the person before calling. */
  readonly confirm?: boolean;
  /** At most one text input, collected before the call and passed as `arguments[input.name]`. */
  readonly input?: RowActionInput;
}

export interface RowActionInput {
  readonly name: string;
  readonly label: string;
  readonly placeholder?: string;
  readonly multiline?: boolean;
}

// ---------------------------------------------------------------------------------------------
// ui.render

export type UiSlot =
  | { readonly kind: "page"; readonly page: string }
  | { readonly kind: "row"; readonly row: string }
  | { readonly kind: "view"; readonly uri: UiUri };

export type Theme = "light" | "dark";

export interface UiRenderRequest {
  /** The app asking, e.g. "console" or "desktop". */
  readonly surface: string;
  readonly slot: UiSlot;
  /** Width the app frames the answer at, in CSS pixels. */
  readonly width: number;
  readonly theme: Theme;
  /** The session the view or row belongs to, when it belongs to one. */
  readonly session?: string;
}

/**
 * A self-contained HTML document the app frames sandboxed, with no origin to load from: inline
 * every style, script and image. An answer for a page name the manifest did not declare is refused
 * and said to the person with the mod's name and the page's.
 */
export interface UiRenderAnswer {
  readonly html: string;
  readonly title: string;
  /** CSS pixels. Absent: the app sizes the frame to the document. */
  readonly height?: number;
}

// ---------------------------------------------------------------------------------------------
// Events

export interface ModLifecycle {
  readonly mod: string;
  readonly version: string;
}

export interface ModStart extends ModLifecycle {
  /** Events the mod registered that this host serves. */
  readonly served: readonly EventName[];
  /** Why other requested events or handle members are not served. */
  readonly refused: readonly string[];
}

export interface ModStop extends ModLifecycle {
  /** Why this host is stopping, e.g. "disabled" or "handover". */
  readonly reason: string;
}

export interface SessionStart {
  /** The harness's own session id, the `session_id` of `GET /api/sessions`. The id is the session:
   *  it stays one row however many processes serve it. */
  readonly session: string;
  readonly cwd: string;
  readonly labels: Labels;
  /** Whether this id was seen before: a resumed session, or a second process serving it. */
  readonly seenBefore: boolean;
}

export interface SessionEnd {
  readonly session: string;
  readonly cwd: string;
  readonly labels: Labels;
}

/** NOT SERVED by this Splice version: registering `launch.prepare` is refused at load.
 *  The shape is kept for contract reference only.
 *  @deprecated Unserved in this host; do not build against this hook. */
export interface LaunchPrepare {
  readonly session?: string;
  readonly cwd: string;
  readonly labels: Labels;
  readonly env: { readonly [name: string]: string };
  readonly args: readonly string[];
  /** The MCP configuration the process receives, `{ mcpServers: { … } }`. */
  readonly mcp: JsonObject;
}

/** The normalized listing request. The legacy HTTP response does not consume this onion's output. */
export interface SessionsList {
  /** The surface asking. */
  readonly surface?: string;
  /** Whether the normalized listing includes mod rows, as in `?kind=all`. */
  readonly allRows: boolean;
}

/** NOT SERVED: the full turn-start shape is declared for the wider contract, not run here.
 *  @deprecated Unserved in this host; use TurnStart from Register (observe). */
export interface FullTurnStart {
  readonly session: string;
  readonly turn: string;
  readonly labels: Labels;
  readonly model: string;
}

/** NOT SERVED: the full request shape is declared for the wider contract, not run here.
 *  A handler changes nothing by returning or passing a changed `e` to `next`.
 *  @deprecated Unserved in this host; use RequestSend from Register (observe). */
export interface FullRequestSend {
  readonly session: string;
  readonly turn: string;
  readonly model: string;
  /** The request body as the backend will receive it. */
  readonly body: JsonObject;
}

/** NOT SERVED: the full stream-event shape is declared for the wider contract, not run here.
 *  @deprecated Unserved in this host; use StreamEvent from Register (observe). */
export interface FullStreamEvent {
  readonly session: string;
  readonly turn: string;
  readonly event: JsonObject;
}

/**
 * A model call has an opaque, host-issued MCP session identity, not a session row id. Neither
 * tool arguments nor client metadata can supply it. App actions may have no session at all.
 * This shape is served for `Register<"serve">` tool.call answers; `Register<"full">` itself is
 * NOT served.
 */
export type FullToolCall = ToolCallFields & (
  | { readonly caller: "model"; readonly session: string }
  | { readonly caller: "app"; readonly session?: string }
);

interface ToolCallFields {
  readonly turn?: string;
  /** The MCP server the tool is on. A mod's own server is named after the mod. */
  readonly server: string;
  readonly tool: string;
  readonly arguments: JsonObject;
}

/** NOT SERVED: the full response shape is declared for the wider contract, not run here.
 *  @deprecated Unserved in this host; use ResponseReceive from Register (observe). */
export interface FullResponseReceive {
  readonly session: string;
  readonly turn: string;
  readonly model: string;
  readonly status: number;
  /** The whole response, assembled from the stream. */
  readonly body: JsonObject;
}

/** NOT SERVED: the full turn-complete shape is declared for the wider contract, not run here.
 *  @deprecated Unserved in this host; use TurnComplete from Register (observe). */
export interface FullTurnComplete {
  readonly session: string;
  readonly turn: string;
  readonly model: string;
  readonly stopReason: string;
  /** `input` includes `cacheRead` and `cacheWrite`: it is every token the request sent, not only the uncached part. */
  readonly usage?: { readonly input: number; readonly output: number; readonly cacheRead: number; readonly cacheWrite: number };
}

export interface CommandRun {
  readonly command: string;
  /** What the person typed after the command's name. */
  readonly args: string;
  readonly session?: string;
}

export interface CommandAnswer {
  readonly text: string;
}

/** NOT SERVED by this Splice version: registering `http.request` is refused at load.
 *  The shape is kept for contract reference only.
 *  @deprecated Unserved in this host; do not build against this hook. */
export interface HttpRequest {
  readonly method: string;
  readonly path: string;
  readonly query: { readonly [name: string]: string };
  readonly headers: { readonly [name: string]: string };
  readonly body?: string;
}

/** NOT SERVED by this Splice version: the answer shape of the unserved `http.request` event.
 *  @deprecated Unserved in this host; do not build against this hook. */
export interface HttpAnswer {
  readonly status: number;
  readonly headers?: { readonly [name: string]: string };
  readonly body?: string;
}

/** Every event: its payload `e`, its filter, and what `next(e)` and the handler return. */
export interface Events {
  "mod.start": { payload: ModStart; filter: never; result: void };
  "mod.stop": { payload: ModStop; filter: never; result: void };
  "session.start": { payload: SessionStart; filter: never; result: void };
  "session.end": { payload: SessionEnd; filter: never; result: void };
  /** NOT SERVED: registering launch.prepare is refused at load. */
  "launch.prepare": { payload: LaunchPrepare; filter: never; result: LaunchPrepare };
  "sessions.list": { payload: SessionsList; filter: never; result: readonly SessionRow[] };
  "turn.start": { payload: FullTurnStart; filter: never; result: void };
  "request.send": { payload: FullRequestSend; filter: never; result: FullRequestSend };
  "request.tagged": { payload: RequestTagged; filter: never; result: void };
  "stream.event": { payload: FullStreamEvent; filter: never; result: FullStreamEvent | null };
  "tool.call": { payload: FullToolCall; filter: { readonly server?: string; readonly tool?: string }; result: ToolResult };
  "response.receive": { payload: FullResponseReceive; filter: never; result: FullResponseReceive };
  "turn.complete": { payload: FullTurnComplete; filter: never; result: void };
  "ui.render": {
    payload: UiRenderRequest;
    filter: { readonly surface?: string } & (
      | { readonly slot: "page"; readonly page: string }
      | { readonly slot?: UiSlot["kind"]; readonly page?: never }
    );
    result: UiRenderAnswer;
  };
  "command.run": { payload: CommandRun; filter: { readonly command: string }; result: CommandAnswer };
  /** NOT SERVED: registering http.request is refused at load. */
  "http.request": { payload: HttpRequest; filter: { readonly path?: string; readonly method?: string }; result: HttpAnswer };
}

/**
 * The shapes this version of Splice serves for the six turn events: the full contract projected onto metadata.
 * Splice neither publishes bodies, frames and tool arguments nor runs a handler that changes a turn.
 * Every one carries `session` (null when the turn is not attributed to one), `turn`, `labels` and `at`
 * (Unix milliseconds).
 */
interface TurnFacts {
  readonly session: string | null;
  readonly turn: string;
  readonly labels: Labels;
  readonly at: number;
}

export interface TurnStart extends TurnFacts {
  /** The model the client asked for. */
  readonly model: string;
  readonly head: string;
  readonly compact: boolean;
  readonly agent: string | null;
}

export interface RequestSend extends TurnFacts {
  /** The upstream model this round goes to. */
  readonly model: string;
  readonly round: number;
}

/** Only the mod instance selected by the local owner receives these. No ordinary session id or labels. */
interface TagContext {
  readonly event_id: string;
  readonly episode_id: string;
  readonly session_id: string;
  readonly turn_id: string;
  readonly timestamp_ms: number;
  readonly task: "code" | "debug" | "review" | "test" | "docs" | "research" | "other";
  readonly phase: "plan" | "implement" | "verify" | "revise" | "other";
  readonly role: "lead" | "worker" | "reviewer" | "other";
}

interface TaggedRound {
  readonly request_id: string;
  readonly round: number;
  /** An exact public upstream model id shipped with Splice, or "other". */
  readonly model: string;
}

export type RequestTagged = TagContext & (TaggedRound & (
  | { readonly kind: "request" }
  | { readonly kind: "attempt"; readonly attempt: number; readonly transport: "http" | "ws" }
  | { readonly kind: "response"; readonly attempt: number; readonly status: number }
  | { readonly kind: "tool_requested"; readonly tool: "read" | "write" | "shell" | "search" | "mcp" | "other" }
) | {
  readonly kind: "turn_complete";
  readonly outcome: "ok" | "stopped" | "error" | "empty";
  readonly usage: TurnComplete["usage"];
});

export interface StreamEvent extends TurnFacts {
  readonly seq: number;
  readonly type: string;
  readonly bytes: number;
}

export interface ToolCall extends TurnFacts {
  /** A model opened a tool block. This says the model asked, not that the client ran the tool. */
  readonly caller: "model";
  readonly id: string;
  /** The MCP server, or null for a tool the client has natively. */
  readonly server: string | null;
  readonly tool: string;
}

export interface ResponseReceive extends TurnFacts {
  /** The model the client asked for. */
  readonly model: string;
  readonly status: number;
  /** The transport attempt. */
  readonly attempt: number;
}

export interface TurnComplete extends TurnFacts {
  readonly model: string;
  /** The stop reason in the client's clean ending, or null when no clean ending was written. */
  readonly stopReason: string | null;
  /** The daemon's outcome, distinct from the client's stop reason. */
  readonly outcome: string;
  readonly durationMs: number;
  /** `input` includes `cacheRead` and `cacheWrite`: it is every token the request sent, not only the uncached part. */
  readonly usage: { readonly input: number; readonly output: number; readonly cacheRead: number; readonly cacheWrite: number };
}

interface Observations {
  "turn.start": TurnStart;
  "request.send": RequestSend;
  "stream.event": StreamEvent;
  "tool.call": ToolCall;
  "response.receive": ResponseReceive;
  "turn.complete": TurnComplete;
}

export type EventName = keyof Events;
/** Event names the contract declares but this host refuses at load. */
export type UnservedEventName = "launch.prepare" | "http.request";
/** Event names this host serves. */
export type ServedEventName = Exclude<EventName, UnservedEventName>;
type ObserverEvents = { [E in EventName]: E extends keyof Observations
  ? { payload: Observations[E]; result: void } : Events[E] };
type ServingEvents = Omit<ObserverEvents, "tool.call"> & Pick<Events, "tool.call">;
/** Surfaces this host serves: "observe" and "serve". "full" is declared for the wider contract
 *  and is NOT served: turn handlers receive metadata only and cannot change a turn. */
type HookSurface = "observe" | "serve" | "full";
type HookEvents<S extends HookSurface> = S extends "full" ? Events : S extends "serve" ? ServingEvents : ObserverEvents;

export type Payload<E extends EventName, S extends HookSurface = "observe"> = HookEvents<S>[E]["payload"];
type KeysOfUnion<T> = T extends unknown ? keyof T : never;
type FilterKey = KeysOfUnion<Events[EventName]["filter"]>;
type EventFilter<F> = F extends object ? F & { readonly [K in Exclude<FilterKey, keyof F>]?: never } : never;

/** Keys belonging to other filters are invalid even when the filter is passed in a variable. */
export type Filter<E extends EventName> = EventFilter<Events[E]["filter"]>;
export type Result<E extends EventName, S extends HookSurface = "observe"> = HookEvents<S>[E]["result"];

/** Visits the next matching handler. sessions.list ends at $.sessions.list(); other requests
 * require an answer. Calling next again during recovery reuses the same downstream result. */
export type Next<E extends EventName, S extends HookSurface = "observe"> = (e: Payload<E, S>) => Promise<Result<E, S>>;

export type Handler<E extends EventName, S extends HookSurface = "observe"> = (
  $: Handle, e: Payload<E, S>, next: Next<E, S>,
) => Promise<Result<E, S>>;

/** What a handler threw, as the `.catch` handler receives it beside the event. */
export interface ModError {
  readonly message: string;
  readonly name?: string;
  readonly stack?: string;
}

/** Runs when the registration's handler throws or rejects. Its answer stands in for the handler's;
 *  calling `next` lets the event go on as though the handler were absent. */
export type CatchHandler<E extends EventName, S extends HookSurface = "observe"> = (
  $: Handle,
  e: Payload<E, S> & { readonly error: ModError },
  next: Next<E, S>,
) => Promise<Result<E, S>>;

export interface Registration<E extends EventName, S extends HookSurface = "observe"> {
  catch(handler: CatchHandler<E, S>): Registration<E, S>;
}

// Distribute over E, but compare each member with the whole inferred event type.
type SingleEvent<E extends EventName, Whole = E> = E extends EventName
  ? [Whole] extends [E] ? E : never
  : never;

/** Without a filter, a "serve" handler of tool.call names no tool to answer, so it only observes. */
type Unfiltered<S extends HookSurface> = S extends "serve" ? "observe" : S;

/** Register one event at a time: narrow a dynamic name before calling. The event determines the
 *  filter, the payload and the result of both the handler and its error handler. */
export interface On<S extends HookSurface = "observe"> {
  <E extends EventName>(
    event: E & NoInfer<SingleEvent<E>>,
    handler: Handler<NoInfer<E>, Unfiltered<S>>,
  ): Registration<E, Unfiltered<S>>;
  <E extends EventName>(
    event: E & NoInfer<SingleEvent<E>>,
    filter: Filter<NoInfer<E>>,
    handler: Handler<NoInfer<E>, S>,
  ): Registration<E, S>;
}

/** The runner calls register once. "serve" types local tool requests without implying access to turn bodies.
 *  "full" is NOT served by this host; use Register (observe) or Register<"serve">. */
export type Register<S extends HookSurface = "observe"> = (on: On<S>) => void;

// ---------------------------------------------------------------------------------------------
// The handle `$`

export interface Handle {
  /** The mod's own durable key-value store. Keys are the mod's alone. */
  readonly store: {
    get(key: string): Promise<Json | undefined>;
    set(key: string, value: Json): Promise<void>;
    delete(key: string): Promise<void>;
    /** Keys starting with `prefix`, every key when absent. */
    list(prefix?: string): Promise<readonly string[]>;
  };
  readonly clock: {
    /** Milliseconds since the Unix epoch. */
    now(): number;
    /** Runs `fn` after `ms` milliseconds; the returned function cancels it. */
    after(ms: number, fn: () => void | Promise<void>): () => void;
  };
  /** A line in Splice's log, under the mod's name. */
  log(msg: string): void;
  readonly sessions: {
    /** Host sessions visible to this mod, never mod rows. This cannot recurse into sessions.list. */
    list(): Promise<readonly HostSessionRow[]>;
    /** Tells every reader the rows changed, so they ask again and `sessions.list` runs again. */
    invalidate(): void;
  };
  readonly ui: {
    /** What a `tool.call` handler returns when its answer carries both the words the model reads
     *  and a declared `ui://` view. */
    respond(answer: { readonly text: string; readonly ui: UiUri }): ToolResult;
  };
}

// ---------------------------------------------------------------------------------------------
// Environment variables

/** `SPLICE_LABEL_<KEY>=<value>`: see `Labels` for the rules. */
export const LABEL_ENV_PREFIX = "SPLICE_LABEL_";

/**
 * `SPLICE_MODS_OFF`: `1` for every mod, or a comma-separated list of mod names, read at launch. A
 * session launched with it is told to no mod named, and no such mod's server is offered to it.
 */
export const MODS_OFF_ENV = "SPLICE_MODS_OFF";
