# TypeScript Mods v2 Reference (Phase 1 — Observe-Only)

Authoritative quick reference for what Splice's TypeScript Mod host serves, refuses, and enforces today.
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
```

- Paths in `mod.json` are relative to the mod root; module paths in `hooks/hooks.json` are relative to `hooks/`.
- `name`: `[a-z][a-z0-9]*`, max 40 chars (no hyphens or underscores).
- `version`: semantic version string (e.g. `"0.1.0"`).
- `description`: shown at install.
- `author`, `surfaces`: optional metadata.
- `capabilities`: optional install-time disclosure list (shown to the user, **not** enforced as a permission wall):
  `watch-sessions`, `change-launch`, `watch-turns`, `change-requests`, `answer-tools`, `add-rows`, `draw-ui`, `run-commands`, `serve-http`.
- `tools`, `pages`, `commands`, `views`: parsed from `mod.json` for `GET /api/mods` catalog visibility, **refused at load today** (see section 6).

## 3. Served Events & Exact Payload Shapes

All handlers use the default `Register` (equivalent to `Register<"observe">`). Every handler receives `($, e, next)`. Events are deeply frozen (`Object.freeze`). Return values and changed events passed to `next(e)` have **no effect on the turn** (logged once per event to `<logs>/mods/<name>.log`). Calling `await next(e)` invokes the mod's next handler for that event. `.catch(($, e, next) => ...)` is served and receives `e` plus `error: { message, name?, stack? }`.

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
| `$.sessions.invalidate()` | **Refused** | Refused at load and throws if called. |
| `$.ui` / `$.ui.respond(...)` | **Refused** | Refused at load; not served yet. |

## 5. Exact Limits Table

| Limit | Value & behavior |
| --- | --- |
| Module load timeout | **30 s** (`did not finish loading in 30 s`) |
| Single handler timeout | **5 s** (abandoned for that event; logged). `mod.stop` gets **2 s**. |
| Ordering | Strict serial delivery: one event at a time per mod. |
| Event queue | **2,048** events bounded. Newest event dropped when full, counted in `dropped` / `droppedByEvent`. High-volume `stream.event`, `request.send`, `response.receive` may occupy at most **1,536** slots so session/turn events retain headroom. |
| Stuck detection | **30 s** without dequeuing a waiting event marks state `stuck` (process left running). |
| Crash restarts | Up to **3 restarts in 10 minutes** (backoff **1 s**, **5 s**, **25 s**). 4th exit in 10 min marks mod `failed` (`exited 4 times in 10 minutes`) until re-enabled. |
| Store size | **64 KiB** per JSON value; **16 MiB** total per mod. |
| Log rate & rotation | **200 lines/s** and **256 KiB/s**; rotates at **8 MiB** keeping 1 older file (`<name>.log.1`). |
| IPC line size | **256 KiB** per JSON message on the host pipe. |
| Install limits | Max **20,000 files**, **200 MiB** total; regular files only (**no symlinks**). |

## 6. Refused-Today List (Exact Load Notices)

Every mod receives the observe-only notice and the three handle notices on load. Event and declaration refusals appear when the mod registers or declares them. All appear in `splice mod install`, `splice mod list`, `GET /api/mods`, `<logs>/mods/<name>.log`, and `mod.start.refused`:

| Feature | Exact refusal line |
| --- | --- |
| Turn mutations (always) | `Mod <name>: handlers observe only in this version of Splice.` |
| `$.sessions.invalidate()` (always) | `Mod <name>: $.sessions.invalidate is not served yet.` |
| `$.ui` (always) | `Mod <name>: $.ui is not served yet.` |
| `$.ui.respond()` (always) | `Mod <name>: $.ui.respond is not served yet.` |
| `on("sessions.list", ...)` | `Mod <name>: sessions.list is not served yet.` |
| `on("ui.render", ...)` | `Mod <name>: ui.render is not served yet.` |
| `on("command.run", ...)` | `Mod <name>: command.run is not served yet.` |
| `on("http.request", ...)` | `Mod <name>: http.request is not served yet.` |
| `on("launch.prepare", ...)` | `Mod <name>: launch.prepare is not served yet; Splice does not run mod code while a session launches.` |
| `mod.json` `pages` / `commands` / `tools` / `views` | `Mod <name>: pages: <page> is declared but not served yet.` (likewise `commands: <name>`, `tools: <name>`, `views: <uri>`) |

## 7. Import Confinement Rules

Splice registers a Bun resolver/loader plugin (`splice-mod-root`) and places an empty `{}` `tsconfig.json` beside installed copies:

- **Allowed:** files inside the mod's own root folder (including its own `node_modules`) and Bun built-in modules (`bun:`, `node:`).
- **Refused at load:** absolute paths, `../` escapes outside the mod root, symlinks resolving outside the root, `tsconfig.json` path aliases outside the root, parent `node_modules` directories above the mod, and `file:` URLs outside the root.
- `import type { ... }` is erased by Bun before runtime resolution, so type-only imports from an external `contract.ts` work cleanly.

## 8. Environment Variables

- **`SPLICE_LABEL_<KEY>=<value>`**: set in the shell launching a session. Arrives on session/turn events and `$.sessions.list()` as `labels.<key>`.
  - `KEY`: 1–32 chars of `A–Z`, `0–9`, `_`, starting with a letter; lowercased on the wire (`SPLICE_LABEL_TICKET=ENG-412` -> `labels.ticket`).
  - `value`: 0–256 bytes of UTF-8 with no control characters (no newline, tab, or NUL).
  - Max **16** labels per session. Invalid labels are dropped with a launch warning.
- **`SPLICE_MODS_OFF`**: read at launch. `1` disables all mods for that session; a comma-separated list of mod names disables those mods (events and `$.sessions.list()` omit that session).

## 9. CLI Commands & `GET /api/mods` Diagnostics

| Command | Behavior |
| --- | --- |
| `splice mod install <dir\|tarball> [--link]` | Validates manifest/hooks, copies into `<state>/mods/installed/<name>/` and records SHA-256 hashes (or links in place without hashing with `--link`), enables, and starts. |
| `splice mod list` | Prints version, enabled/disabled, state, why, last handler error, dropped counts, Bun version, and notices. |
| `splice mod disable <name>` | Stops the mod process; keeps install, store, and logs. |
| `splice mod enable <name> [--accept]` | Starts the mod. A modified copied mod is refused unless `--accept` re-hashes it. |
| `splice mod remove <name>` | Stops and deletes installed copy (leaves linked source folder alone). Keeps store and logs and prints their paths. |

To inspect or manage the bundled `splice-mods` skill offline, use `splice plugin status`, `splice plugin install`, or `splice plugin show splice-mods`.

On a team server, mod lifecycle writes (`POST`/`PUT`/`DELETE /api/mods`) require the machine's loopback management key; personal team keys cannot install or toggle mods.

**`GET /api/mods`** (management key or console key) returns `{ mods, handoverDropped }` without executing mod code. Each entry includes manifest fields plus `runtime` (`"ts"`), `enabled`, `linked`, `hashChecked`, `state` (`starting` | `running` | `restarting` | `stuck` | `failed` | `disabled`), `why`, `dropped`, `droppedByEvent`, `restartsInWindow`, `lastError`, `notice`, `served`, `refused`, and `declaredNotServed`.
