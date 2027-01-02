# TypeScript Mods v2 Reference

Authoritative quick reference for what Splice's TypeScript Mod host serves, refuses, and enforces today. Turn events are observed; a mod's own tools, views, rows, pages and commands are answered.
Full TypeScript declarations are bundled beside this file in [contract.ts](contract.ts).

## 1. Runtime & Process Model

- Each enabled TS mod runs in its own **Bun** process (`https://bun.sh`, not bundled with Splice) on Linux and macOS.
- Bun resolution order:
  - At install: `SPLICE_BUN`, then `PATH` (recorded with the mod).
  - At start: recorded path (if still executable), then `SPLICE_BUN`, then `PATH`, then `~/.bun/bin/bun`.
  - If missing: state is `failed` (`Bun not found`).
  - Splice starts Bun with a clean environment. Version-manager shims that inject environment variables fail start unless `SPLICE_BUN` points directly to the real Bun binary.
- Mods run as your OS user, **not in a sandbox**. Splice stops the host and processes remaining in its process group.

## 2. Package Layout & `mod.json`

```text
<mod>/
  .splice-mod/mod.json      # manifest
  hooks/hooks.json          # { "modules": ["./register.ts"] }
  hooks/register.ts         # export const register: Register = (on) => { ... }
  tools/<name>.json         # a tool's input schema (JSON Schema, type object)
  tools/<name>.md           # a tool's description
  tools/<name>.meta.json    # a tool's _meta, optional
```

- Paths in `mod.json` are relative to the mod root; module paths in `hooks/hooks.json` are relative to `hooks/`.
- `name`: `[a-z][a-z0-9]*`, max 40 chars (no hyphens or underscores).
- `version`: semantic version string (e.g. `"0.1.0"`).
- `description`: shown at install.
- `author`, `surfaces`: optional metadata.
- `capabilities`: what the mod may be handed, shown at install. Declare everything the mod uses: Splice withholds the rest, keeps the mod running and offers the user `splice mod enable <name> --grant <capability>` (the row's `missing`). Session events need `watch-sessions`, turn events `watch-turns`, answered tools `answer-tools`, `sessions.list` `add-rows`, `ui.render` `draw-ui`, `command.run` `run-commands`:
  `watch-sessions`, `change-launch`, `watch-turns`, `change-requests`, `answer-tools`, `add-rows`, `draw-ui`, `run-commands`, `serve-http`, `read-bodies`, `splice-tools`, `use-secrets`.
- `tools`: tool names, `[a-z][a-z0-9_]*` with no `__`; the model is offered `mcp__<mod>__<tool>`, at most 64 characters. Each needs `tools/<name>.json` and `tools/<name>.md`. An entry may be an object: `{ name, answered_by: "harness" }` is the same as the name; `{ name, answered_by: "splice", shown, flow, timeout_s, on_timeout, keep_warm, progress, worker }` is **checked and listed, not run yet**.
- `hooks` (by event: `{ timeout_s, on_failure, order, worker }`) and `config` (by setting: `{ type: "string" | "number" | "boolean" | "secret", description, default }`): **checked and listed, not acted on yet**. The types are in [contract.ts](contract.ts).
- `pages` (`{ name, title }`), `commands` (`{ name, description }`), `views` (`{ uri, name, mimeType?, file? }`): served, and listed in `GET /api/mods` from the manifest without running the mod. A view's `mimeType` defaults to `text/html;profile=mcp-app`; with `file` it is that static HTML, without it the mod answers `ui.render` for the uri.

## 3. Served Events & Exact Payload Shapes

Turn handlers use the default `Register` (equivalent to `Register<"observe">`). Every handler receives `($, e, next)`. Events are deeply frozen (`Object.freeze`). On turn events, return values and changed events passed to `next(e)` have **no effect on the turn** (logged once per event to `<logs>/mods/<name>.log`): a mod cannot modify, answer, drop or delay an actual turn.

Use `Register<"serve">` to answer your own tools without changing the turn event types. `Register<"full">` is **not served** by this host: it is declared by the contract for reference only. Use `Register` (observe) or `Register<"serve">`. Handlers that answer: `tool.call` filtered to the mod's own tool `{ tool }` or own server `{ server }` (receives that call's `arguments`, from a model or an authenticated app action; returns a `ToolResult`; an unfiltered `tool.call`, or one for another server's tool, only observes the model's tool blocks and never answers, and a declared tool no handler answers is not offered), `sessions.list` (returns rows), `ui.render` (returns `{ html, title, height? }`) and `command.run` (returns `{ text }`). A model's calls to other servers' tools stay metadata only. A mod handles at most **16** requests at once, counted until their handlers return; extra requests are refused at once. The `session` on a tool call that arrives over MCP identifies the connection and is opaque: do not parse it or compare it with a session row's `id`. Calling `await next(e)` invokes the mod's next handler for that event. `.catch(($, e, next) => ...)` is served and receives `e` plus `error: { message, name?, stack? }`.

### Lifecycle & session events

| Event | Fields |
| --- | --- |
| `mod.start` | `mod`, `version`, `served: readonly EventName[]`, `refused: readonly string[]` |
| `mod.stop` | `mod`, `version`, `reason` (e.g. `"disabled"`, `"handover"`) |
| `session.start` | `session` (harness `session_id`), `cwd`, `labels`, `seenBefore: boolean` |
| `session.end` | `session`, `cwd`, `labels` |

Note: Installing or enabling a mod while sessions are already running delivers their subsequent turn events without replaying `session.start`.

### Turn observation events (metadata only — never bodies, frames, or tool arguments)

Every turn event includes `TurnFacts`: `session: string | null`, `turn: string`, `labels: Labels`, `at: number` (Unix ms).

| Event | Filter | Extra fields |
| --- | --- | --- |
| `turn.start` | none | `head: string`, `model: string` (requested), `compact: boolean`, `agent: string \| null` |
| `request.send` | none | `model: string` (upstream), `round: number` |
| `stream.event` | none | `seq: number`, `type: string`, `bytes: number` (one client SSE frame) |
| `tool.call` | `{ server?: string; tool?: string }` | `caller: "model"`, `id: string`, `server: string \| null` (`null` for native tools), `tool: string`. Fires when a model opens a tool block; does not prove the client executed the tool. |
| `response.receive` | none | `model: string` (requested), `status: number`, `attempt: number` |
| `turn.complete` | none | `model: string`, `stopReason: string \| null`, `outcome: string`, `durationMs: number`, `usage: { input, output, cacheRead, cacheWrite }` |

`usage.input` **includes** `cacheRead` and `cacheWrite` (every token sent in the request; uncached input is `input - cacheRead - cacheWrite`).

### Private request observations

`on("request.tagged", ...)` receives only `RequestTagged` (see contract.ts), not `TurnFacts`. The local
owner must grant the specific running mod one launch of a live PID and one explicit session through
`splice mod tags NAME PID on SESSION EPISODE TASK PHASE ROLE` before that process execs a local Splice
door command with `--session-id SESSION`. Use independent lowercase UUIDv4s. No existing launch, child,
agent, restarted mod, or subsequent run inherits the grant. `splice mod tags NAME PID off` revokes it.
A subscription, a manifest, launch labels and ordinary telemetry cannot grant access. Do not use a tool
request as an execution result or infer a task outcome from a successful turn.

## 4. Handle `$` API

| Member | Status | Behavior |
| --- | --- | --- |
| `$.store.get(key)` / `set(key, val)` / `delete(key)` / `list(prefix?)` | Served | Durable per-mod SQLite KV at `<state>/mods/data/<name>/store.sqlite`. Survives restarts and `splice mod remove`. |
| `$.clock.now()` / `after(ms, fn)` | Served | Epoch ms; `after` returns a cancel function `() => void`. |
| `$.log(msg)` | Served | Appends a line to `<logs>/mods/<name>.log` (stderr / `console.*` also lands here). |
| `$.sessions.list()` | Served | Returns `Promise<readonly SessionRow[]>` (current normalized host sessions; max 16 concurrent in-flight requests). |
| `$.sessions.invalidate()` | Served | Tells readers the rows changed, so they ask again and `sessions.list` runs again. |
| `$.ui.respond({ text, ui })` | Served | Builds the `ToolResult` a `tool.call` handler returns when it carries both the model's words and a declared `ui://` view. |

## 5. Exact Limits Table

| Limit | Value & behavior |
| --- | --- |
| Module load timeout | **30 s** (`did not finish loading in 30 s`) |
| Single handler timeout | **5 s** (abandoned for that event; logged). `mod.stop` gets **2 s**. |
| Ordering | Strict serial delivery: one event at a time per mod. |
| Request handlers | At most **16** requests (`tool.call`, `sessions.list`, `ui.render`, `command.run`) at once per mod, counted until their handlers return even if the caller gave up; more are refused at once. |
| Event queue | **2,048** events bounded. Newest event dropped when full, counted in `dropped` / `droppedByEvent`. High-volume `stream.event`, `request.send`, `response.receive` may occupy at most **1,536** slots so session/turn events retain headroom. |
| Stuck detection | **30 s** without dequeuing a waiting event marks state `stuck` (process left running). |
| Crash restarts | Up to **3 restarts in 10 minutes** (backoff **1 s**, **5 s**, **25 s**). 4th exit in 10 min marks mod `failed` (`exited 4 times in 10 minutes`) until re-enabled. |
| Store size | **64 KiB** per JSON value; **16 MiB** total per mod. |
| Log rate & rotation | **200 lines/s** and **256 KiB/s**; rotates at **8 MiB** keeping 1 older file (`<name>.log.1`). |
| IPC line size | **256 KiB** per JSON message on the host pipe. |
| Install limits | Max **20,000 files**, **200 MiB** total; regular files only (**no symlinks**). |

## 6. Tools, Views, Rows, Pages and Commands

- **Tools:** one standard MCP server per mod at `/mcp/<name>`: `tools/list` and `tools/call`. `_meta.ui.visibility: ["app"]` keeps a tool off both methods. A Console row action can still call it. An MCP client cannot grant itself app privileges.
- **Views:** `resources/list` and `resources/read` serve each declared `ui://` view as `text/html;profile=mcp-app`, static (`file`) or from `ui.render` with `slot: { kind: "view", uri }`. The HTML is one self-contained document: inline every style, script and image. `_meta.ui.resourceUri` on a tool must name a declared view.
- **Rows:** a `sessions.list` handler adds or changes `SessionRow`s. A new row is `<mod>:<id>` with its own `kind` (never `session`), `mod`, `title`, `status` (`working`, `waiting`, `paused`, `done`, `failed`), optional `parent`, `progress`, `needs`, `labels`, and at most four `actions`. An action names a bare tool of the same mod that apps may call, with `arguments`, `confirm` and at most one text `input`. Splice checks rows against the installed manifest for display and compatibility, not as authorization.
- **Where rows show:** `GET /api/sessions?kind=all` (`{ rows, revision }`) and Console Sessions. Plain `GET /api/sessions` and plain sessions are unchanged and never run `sessions.list`.
- **Readers:** a plain MCP client gets tools and the model's words, no UI. A third-party MCP Apps host the user connects reads the view and draws it sandboxed under its own consent rules. Splice does not render mod views in Claude Desktop automatically. Neither the manifest, `surfaces`, `capabilities`, a row nor a mime type establishes that a mod is trustworthy.
- **New sessions only:** a session keeps the tool list it started with.
- **Pages and commands:** declared in `mod.json`, answered by `ui.render` (`slot: { kind: "page", page }`) and `command.run`.

## 7. Refused-Today List (Exact Load Notices)

Event refusals appear when the mod registers the event. Turn handlers also get an observe-only notice on load. All appear in `splice mod install`, `splice mod list`, `GET /api/mods`, `<logs>/mods/<name>.log`, and `mod.start.refused`:

| Feature | Exact refusal line |
| --- | --- |
| Turn changes | An observe-only notice (turn handlers cannot change, answer or drop a turn). `Register<"full">` is not served. |
| `on("http.request", ...)` | `Mod <name>: http.request is not served yet.` |
| `on("launch.prepare", ...)` | `Mod <name>: launch.prepare is not served yet; Splice does not run mod code while a session launches.` |

## 8. Import Confinement Rules

Splice registers a Bun resolver/loader plugin (`splice-mod-root`) and places an empty `{}` `tsconfig.json` beside installed copies:

- **Allowed:** files inside the mod's own root folder (including its own `node_modules`) and Bun built-in modules (`bun:`, `node:`).
- **Refused at load:** absolute paths, `../` escapes outside the mod root, symlinks resolving outside the root, `tsconfig.json` path aliases outside the root, parent `node_modules` directories above the mod, and `file:` URLs outside the root.
- `import type { ... }` is erased by Bun before runtime resolution, so type-only imports from an external `contract.ts` work cleanly.

## 9. Environment Variables

- **`SPLICE_LABEL_<KEY>=<value>`**: set in the shell launching a session. Arrives on session/turn events and `$.sessions.list()` as `labels.<key>`.
  - `KEY`: 1–32 chars of `A–Z`, `0–9`, `_`, starting with a letter; lowercased on the wire (`SPLICE_LABEL_TICKET=ENG-412` -> `labels.ticket`).
  - `value`: 0–256 bytes of UTF-8 with no control characters (no newline, tab, or NUL).
  - Max **16** labels per session. Invalid labels are dropped with a launch warning.
- **`SPLICE_MODS_OFF`**: read at launch. `1` disables all mods for that session; a comma-separated list of mod names disables those mods (events and `$.sessions.list()` omit that session, and none of their servers is offered to it).

## 10. CLI Commands & `GET /api/mods` Diagnostics

| Command | Behavior |
| --- | --- |
| `splice mod install <dir\|tarball> [--link]` | Validates manifest/hooks, copies into `<state>/mods/installed/<name>/` and records SHA-256 hashes (or links in place without hashing with `--link`), enables, and starts. |
| `splice mod list` | Prints version, enabled/disabled, state, why, last handler error, dropped counts, Bun version, and notices. Then lists modes and splice.toml capabilities; every entry has a `Runs as … Declared in …` line. |
| `splice mod disable <name>` | Stops the mod process; keeps install, store, and logs. |
| `splice mod enable <name> [--accept] [--grant <capability>]` | Starts the mod. A modified copied mod is refused unless `--accept` re-hashes it. `--grant` gives a capability the mod lacks, without a restart. Run it only when the user said yes. |
| `splice mod remove <name>` | Stops and deletes installed copy (leaves linked source folder alone). Keeps store and logs and prints their paths. |

To inspect or manage the bundled `splice-mods` skill offline, use `splice plugin status`, `splice plugin install`, or `splice plugin show splice-mods`.

On a team server, mod lifecycle writes (`POST`/`PUT`/`DELETE /api/mods`) require the machine's loopback management key; personal team keys cannot install or toggle mods.

**`GET /api/mods`** (management key or console key) returns `{ mods, handoverDropped }` without executing mod code. Each entry includes manifest fields plus `runtime` (`"ts"`), `enabled`, `linked`, `hashChecked`, `state` (`starting` | `running` | `restarting` | `stuck` | `failed` | `disabled`), `why`, `dropped`, `droppedByEvent`, `restartsInWindow`, `lastError`, `notice`, `served`, `refused`, and `declaredNotServed`.

The same list is the catalog of every extension: after the TypeScript mods come modes (rows of `GET /api/modes`), served projects' JAR archives (with `project`) and splice.toml capabilities. Every entry has `id`, `extension` (`mod`, `mode` or `capability`), `runtime` (`ts`, `builtin`, `jar`, `http` or `mcp`), `runs` and `declared` (`where`, `text`, and `path`, `table` and `project` where it has them). Keep entries whose `runtime` is `"ts"` to read TypeScript mods alone.
