# Writing a Splice mod

A mod is a small folder of TypeScript that Splice runs beside your sessions and tells about them. It can also give
sessions tools, views, rows and commands. This page has two parts. [What runs today](#what-runs-today) says what
this version of Splice does with a mod: what it serves, what it refuses, who sees what it adds, how to install one
and the limits it runs under. The rest of the page is the full contract, the shapes in
[`contract/index.ts`](contract/index.ts), with worked JSON in [`contract/examples/`](contract/examples/) and an
example mod in [`example/`](example/). The few parts of that contract that are not served say so.

Where a mod's files live, what it is shown and what it can reach are on
[Disk and privacy](../docs/wiki/disk-and-privacy.md#mods).

### [Folder discovery, project extensions and hot replacement](../plugin/skills/splice-mods/SKILL.md)

### Bundled Splice plugin (`splice-mods`)

Splice ships a bundled Claude Code plugin (`splice@skills-dir`) inside `splice.jar` containing the `splice-mods` skill (covering TypeScript Mods v2, External JAR Modes, and request-lifecycle-only modes, plus a bundled copy of `contract/index.ts`), alongside `splice`, `splice-peer`, and `splice-desktop-policy`. Run `splice plugin show splice-mods` to print it offline, or `splice plugin install` (also run automatically by `splice install --all` and refreshed on `splice upgrade`) to install the plugin into `~/.claude/skills/splice` and standalone skills into `~/.agents/skills/` without needing a Splice source checkout.

## What runs today

### In short

- Only TypeScript mods run, each in its own [Bun](https://bun.sh) process that Splice starts, watches and stops.
- A mod watches turns. Its turn handlers are told about sessions and turns; they cannot change, answer or slow a
  turn, and they never see a request or response body or a model's tool arguments.
- A mod also adds things people and models use: tools on its own MCP server at `/mcp/<name>`, `ui://` views, rows
  under Console Sessions, pages and commands. Each is answered by the mod when someone asks for it. See
  [What a mod adds, and who sees it](#what-a-mod-adds-and-who-sees-it).
- Plain sessions are unchanged. A session with no mod involved looks the same in `GET /api/sessions` and in the
  console as before.
- Mods run as you, **not in a sandbox**. Splice stops the host and processes that stay in its group. A process that
  deliberately leaves the group, for example by starting a new session, is the mod's responsibility.
  If a guardian is killed above a stuck host or does not exit after its pipe closes, Splice reports the group and refuses
  to start another copy until it is gone.

### Bun

Bun is required and is not bundled with Splice. Install it from <https://bun.sh>. Mods run on Linux and macOS.
At install Splice looks for Bun
in `SPLICE_BUN`, then on `PATH`, and records the path it found with the mod. At each start it uses the recorded
path if it is still an executable, then `SPLICE_BUN`, then `PATH`, then `~/.bun/bin/bun`. When it finds none, the
mod is `failed` with `Bun not found`, and `splice mod install` says how to fix it:

```
Bun not found. Install Bun from https://bun.sh, then run splice mod enable <name>.
```

To point Splice at a particular Bun: `SPLICE_BUN=/path/to/bun splice mod install <folder-or-tarball>`. Splice
starts Bun with a clean environment. A version-manager shim that adds variables back is caught at start, and the
mod fails with `This Bun launcher adds environment variables. Set SPLICE_BUN to the Bun binary.` when Bun cannot
drop them.

### Installing and managing mods

`splice mod` talks to the running daemon. Every command prints what it did.

| command | what it does |
| --- | --- |
| `splice mod install <folder-or-tarball>` | Checks the folder's `mod.json` and `hooks/hooks.json`, copies the files into Splice's state, records the SHA-256 of every file, enables the mod and starts it. A mod already installed under that name is replaced. |
| `splice mod install <folder> --link` | Records the folder by its path instead of copying it, so edits you make there run at the next start. A linked mod is **not hash-checked**. |
| `splice mod list` | One line per installed mod: version, enabled or disabled, its state and why, the last handler error, dropped events by kind, and the Bun version; then its load notices. After the mods it lists the other extensions this Splice has, the modes and the capabilities of splice.toml, and under every entry how it runs and where it is declared. |
| `splice mod disable <name>` | Stops the mod's process. It stays installed. |
| `splice mod enable <name>` | Starts it again. A copied mod whose files changed since install is refused, naming the files. |
| `splice mod enable <name> --accept` | Accepts the files as they are now: re-reads `mod.json`, records new hashes and starts the mod. |
| `splice mod remove <name>` | Stops the mod and deletes its installed copy. A linked mod's folder is left alone. Its store and log stay on disk. |

`install` prints, for the example mod in [`example/`](example/):

```
Installed reviews 0.1.0. Adds a row under each session that asks for a review, with buttons to approve it or ask for changes, and a page listing every open review.
Declared capability: watch-sessions
Declared capability: add-rows
Declared capability: draw-ui
Declared capability: answer-tools
Declared capability: run-commands
Copied into Splice state and recorded SHA-256 hashes.
Mods run as you, not in a sandbox. Only TypeScript mods run for now.
Mod reviews: turn handlers observe only; Register<"full"> is not served.
It will hear turns from now on, including in sessions already running. No session.start is replayed; new sessions announce their start.
```

All of the example's handlers and declarations are served, so the install prints no refusal for it. A mod that
registers `launch.prepare` or `http.request` is told in words at install, and its other handlers still run; see
[What is not served](#what-is-not-served).

New sessions are offered the mod's model-visible tools (`mcp__reviews__board`), and the rows the mod adds show in
Console Sessions. A session that is already running keeps the tool list it started with, because a tool list is
fixed for a whole conversation; start a new session to get a mod's tools.

With `--link`, the copy line reads `Linked to <path>; not hash-checked. It reads that folder at each start.` When
the mod is still loading, the last line is `Still loading. See splice mod list for its state.`; when it could not
start, `It is not running:` and why.

The other commands print:

```
Disabled reviews. It will stop receiving events. To run it again: splice mod enable reviews.
Accepted the current files and recorded new SHA-256 hashes.     (enable --accept only)
Enabled reviews.                                                 (then the same notices and last line as install)
Removed reviews. It will no longer receive events. Its installed copy was removed.
Removed reviews. It will no longer receive events. Its source folder was left alone.   (a linked mod)
No mods installed. Use splice mod install <folder|tarball> to add one.   (list, when empty)
```

If a mod left a store or logs behind, `splice mod remove` also prints the retained paths and a `trash` command.

`splice mod list` prints a line such as:

```
reviews 0.1.0: enabled; running; dropped events: 0; Bun 1.3.1
  Runs as its own Bun process. Declared in /home/you/.splice/state/mods/installed/reviews/.splice-mod/mod.json (installed copy).
```

Load notices, when a mod has any, follow on indented lines.

The state is one of `starting`, `running`, `restarting`, `stuck`, `failed` or `disabled`.

A mod installed while sessions are running hears their turns from then on. Splice does not replay a
`session.start` for a session that began before the mod; sessions that start later announce themselves as usual.

**On a team server**, installing, enabling, disabling and removing a mod need the machine's management key on the
loopback control plane. A person holding a personal team key cannot do any of them; installing is the
administrator's alone.

### What is served

- **Layout:** `.splice-mod/mod.json` and `hooks/hooks.json` as in [Layout](#layout); each module in `hooks.json`
  exports `register(on)`.
- **Turn and session events, observed:** `mod.start`, `mod.stop`, `session.start` (with `seenBefore`), `session.end`,
  `turn.start`, `request.send`, `stream.event`, `tool.call` (with its `{ server?, tool? }` filter),
  `response.receive` and `turn.complete`. The separate [`request.tagged`](requesttags/README.md) observer needs a
  local owner's one-launch grant; installing, enabling or subscribing never grants it. A handler's `.catch` is
  served too.
- **Answered when asked:** `tool.call` for the mod's own tools, `sessions.list` (rows), `ui.render` (pages, rows' views
  and dynamic views) and `command.run`.
- **Declarations in `mod.json`:** `tools`, `views`, `pages` and `commands`. Tools Splice answers, `hooks` and
  `config` are checked and listed, and not acted on yet.
- **The handle `$`:** `$.store`, `$.clock`, `$.log`, `$.sessions.list()`, `$.sessions.invalidate()` and
  `$.ui.respond()`.

### What a mod adds, and who sees it

A mod's tools are assembled from its `tools/` files into one MCP server per mod, at `/mcp/<name>`. It is standard
MCP: `tools/list` and `tools/call` for tools, `resources/list` and `resources/read` for the mod's declared `ui://`
views. A view is read as `text/html;profile=mcp-app` (the `mimeType` in `mod.json` defaults to it), from the
manifest's static `file` or from the mod's `ui.render` handler when the view has no `file`. A tool's `_meta.ui` can
mark it `visibility: ["app"]` (left out of `tools/list`; see [Tools](#tools)) and name the view its answers draw in
with `resourceUri`. A handler builds an answer that carries both the model's words and a view with `$.ui.respond`.

What a person or a client sees depends on what is reading:

| Reader | What it gets |
| --- | --- |
| **A plain MCP client**, such as a Claude Code session | The mod's server at `/mcp/<name>`, offered as `mcp__<mod>__<tool>`. `tools/list` holds the model-visible tools only. A tool whose answer names a view returns the model's words, and the client may ignore the view; a plain client draws no UI. A new session gets the list; a running one keeps the list it started with. |
| **Your own third-party MCP Apps host** | The same standard server. The host reads a view with `resources/read`, draws it sandboxed under its own rules, and decides what a view may call and whether to ask you first. Splice does not draw the view for it. Splice does not render mod views in Claude Desktop for you either; what a host does with a view is the host's own. |
| **The console** | Console Sessions draws each mod row from `GET /api/sessions?kind=all` under its `parent` session, with its title, status, progress, what it needs from you and its labels, and draws its `actions` as buttons. A button calls the named tool on that mod's server; `confirm` asks you first, and an `input` collects text. |
| **Everything else that lists sessions** | Plain `GET /api/sessions` and the sessions it lists are unchanged. Only `?kind=all` carries mod rows. |

The Mods section in Console Sessions also offers the mod's pages and commands. Declare them in
`mod.json` and answer them with `ui.render` and `command.run`. A row input can set `multiline: true`.

None of this is a promise about the mod. Rows, `surfaces`, `capabilities`, `_meta.ui.visibility` and a view's MIME
type describe what a mod says; Splice checks rows for display and compatibility and does not treat any of them as
permission. A mod's views and answers are its own code's output, and a mod is not sandboxed.

### What a handler is told

A turn handler for `Register` (the default) receives metadata, never a body. These are the shapes in
[`contract/index.ts`](contract/index.ts), each with a worked file in [`contract/examples/`](contract/examples/):

| event | fields beyond the common ones |
| --- | --- |
| `turn.start` (`TurnStart`) | `head`, requested `model`, `compact`, `agent` (null when absent) |
| `request.send` (`RequestSend`) | upstream `model`, `round` |
| `stream.event` (`StreamEvent`) | `seq`, `type`, `bytes` of one client SSE frame |
| `tool.call` (`ToolCall`) | `caller: "model"`, tool call `id`, `server` (null for native tools), `tool`. A model opened a tool block; it does not say the tool ran. |
| `response.receive` (`ResponseReceive`) | requested `model`, `status`, transport `attempt` |
| `turn.complete` (`TurnComplete`) | `model`, `stopReason` (the client's clean ending, or null), daemon `outcome`, `durationMs`, `usage` |

Every one of them also carries `session` (null when the turn is not attributed to one), `turn`, `labels` and
`at` (Unix milliseconds). None carries a request or response body, stream data or a model's tool arguments.

For a mod that answers its own tools, use `Register<"serve">` as in [the example](example/hooks/register.ts).
This gives `tool.call` its request and result types without exposing turn bodies. A handler filtered to
`{ tool: "<tool>" }` or `{ server: "<mod>", tool: "<tool>" }` (or `{ server: "<mod>" }` for every tool) receives that
call's `arguments`, from a model or an authorized app action. A handler with no filter, or for another server's tool,
only observes the model's tool blocks as metadata.

`usage` is `{ input, output, cacheRead, cacheWrite }`. `input` includes `cacheRead` and `cacheWrite`: it is every
token the request sent, so the uncached part is `input - cacheRead - cacheWrite`.

`mod.start` carries `served` (the events the mod registered that this host serves, `mod.start` itself among them when
it registered one) and `refused`, whose lines each begin with `Mod <name>: `. `mod.stop` carries `reason`.

### Turn handlers observe only

Splice hands each turn event to the mod and goes on; it never waits for a handler, and a turn never waits for a mod.
A turn handler's return value, and a changed event passed to `next()`, have no effect on anything: a mod cannot
modify, answer, drop or delay an actual turn, request, stream or response. `Register<"full">`, the wider surface
that would expose bodies, frames and turn-changing answers, is not served; use `Register` or `Register<"serve">`.
Splice says so when the mod loads, in the install output, in `splice mod list` and in the mod's log, and the first
time a turn handler for an event returns a
value or passes a changed event to `next()`, it writes a line saying so, once per event, to the mod's log.

Events reach a handler frozen; calling `next(e)` runs the mod's next handler for that event.

### What is not served

Each of these is refused in words when the mod loads, and the mod's other handlers still run. The refusals appear
in the install output, in `splice mod list` and in the mod's log, and they are passed to `mod.start` as `refused`.
An event is listed only when the mod registers it.

| not served | what the mod is told |
| --- | --- |
| `on("launch.prepare", …)` | `Mod <name>: launch.prepare is not served yet; Splice does not run mod code while a session launches.` |
| `on("http.request", …)` | `Mod <name>: http.request is not served yet.` |
| Changing a turn | A turn handler cannot change, answer or drop a request, stream event or response; `Register<"full">`, the wider body/frame/tool-argument surface, is not served (use `Register` or `Register<"serve">`). |

### Imports

A mod's modules may import only files inside the mod's own folder (its own `node_modules` included) and Bun's built-in
modules (`bun:`, `node:`). An import that resolves anywhere else, by an absolute or `../` path, a link, a `tsconfig.json`
alias, a `node_modules` folder above the mod or a `file:` URL, fails the load with
`Mod <name>: <file> imports <specifier>, which is outside the mod's folder.` Splice hashes the installed copy, and this
keeps the code that runs the code it hashed. It does not sandbox the mod.

### Limits

| limit | what happens |
| --- | --- |
| Load: 30 s | A mod whose modules have not finished `register` within 30 s fails with `did not finish loading in 30 s`. A module that throws while loading fails it with `could not load:` and the error. |
| A handler: 5 s | A handler still running after 5 s is abandoned for that event and logged as `<event>: handler exceeded 5 s; abandoned the event`. `mod.stop` gets 2 s. |
| One event at a time | A mod handles its events in order, one at a time. |
| Queue: 2,048 events | Events wait for the mod in a bounded queue. When it is full, the newest event is dropped and counted by kind under `dropped events` in `splice mod list`. `stream.event`, `request.send` and `response.receive` may fill only 1,536 places, so a flood of them leaves room for session and turn events. A mod with events waiting that has not taken one in 30 s shows as `stuck`, and is left running. |
| Restarts: three in 10 minutes | A mod that exits on its own is restarted after 1 s, then 5 s, then 25 s. A fourth exit within 10 minutes marks it `failed` (`exited 4 times in 10 minutes`) until you enable it again. Events sent while it was down may be lost. |
| Store | 64 KiB per JSON value, 16 MiB per mod. |
| Log | 200 lines and 256 KiB a second; rotates at 8 MiB keeping one older copy. |
| Install | At most 20,000 files and 200 MiB per mod; files only, no symbolic links. |

### `GET /api/mods`

The catalog route on the management API, named in the contract as `GET /api/mods`. It lists every installed mod,
disabled and failed ones included, from the installed manifest without running mod code: the manifest's fields,
`runtime` (`ts`), `enabled`, `linked`, `hashChecked`, `state` and `why`, `dropped` and `droppedByEvent`,
`restartsInWindow`, `lastError`, and once loaded `notice`, `served`, `refused` and `declaredNotServed`. Reading it
takes the management key or the console's key.

The list is one catalog of every extension this Splice has. After the TypeScript mods come the modes it carries
(each the mode's row of `GET /api/modes`), the archives of the projects it serves now (with `project`), and the
capabilities splice.toml declares. Every entry, a mod's included, says what it is, how it runs and where it is
declared: `id`, `extension` (`mod`, `mode` or `capability`), `runtime` (`ts`, `builtin`, `jar`, `http` or `mcp`),
`runs` and `declared` (`where`, `text`, and `path`, `table` and `project` where it has them).
An app that shows mods alone keeps the entries whose `runtime` is `ts`. `GET /api/mods/<name>` answers for a
TypeScript mod only. `POST /api/mods`, `PUT /api/mods/<name>` and
`DELETE /api/mods/<name>`, which `splice mod` uses, take the management key alone.

After a daemon handover, `handoverDropped` counts events the successor could not deliver and events the retiring
daemon could not transfer. Retrying a transfer after a lost reply does not send its events to mods twice. If the
successor cannot record the retiring daemon's count, the retiring daemon reports it in `daemon.log`.

Killing the old daemon with SIGKILL is a crash, not a graceful handover. Events still queued in its memory can be lost
without a count, and a `session.start` whose history had not been saved can be sent again with `seenBefore: true`.
The mod host and every process that stays in its process group are stopped even if no successor starts. The successor
waits for that group to clear; if it is still running, `splice mod list` shows the earlier copy's PID instead of starting
another one. Mods are not sandboxed: a process that deliberately leaves the group is the mod's responsibility.

## The contract

The rest of this page is the whole contract. Where a part of it is not served, it says so; the list above is the
full account. The contract's `Register<"full">` turn shapes are wider than what this version serves.

## What a mod is

A mod is a small folder you install into Splice, laid out the way a Claude Code mod is. It can:

- watch what passes through Splice: a session starting, a turn, a request on its way to a model, a tool call
  (the contract also describes changing them; this version does not serve that);
- add rows to Console Sessions and to `GET /api/sessions?kind=all`, with buttons that call its tools;
- add pages and commands;
- give the model and apps tools, whose answers can carry a `ui://` view.

Splice's core holds no code for any one mod. Everything a mod does goes through one function, `on`.

## Layout

```
<mod>/
  .splice-mod/mod.json      the manifest
  hooks/hooks.json          { "modules": ["./register.ts"] }
  hooks/register.ts         export const register: Register = on => { ... }
  tools/<name>.json         a tool's input schema (JSON Schema, type object)
  tools/<name>.md           a tool's description, as the model reads it
  tools/<name>.meta.json    a tool's _meta, optional
```

Every path in `mod.json` is relative to the mod's root, the folder you install. `tools/` and
`hooks/` sit at the root beside `.splice-mod/`, never inside it. Module paths in `hooks/hooks.json`
are relative to `hooks/`, and each module exports `register`.

Import the types only. A mod carries no runtime code from Splice:

```ts
import type { Register } from "<splice>/mods/contract/index.ts";
```

## `mod.json`

| field | |
|---|---|
| `name` | `[a-z][a-z0-9]*`, at most 40 characters, the same rule a Splice mode's name follows. It names the mod's MCP server and prefixes its rows. |
| `version`, `description` | Shown to the person at install. |
| `author`, `surfaces` | Optional. `surfaces` names the apps the mod adds to; absent means every app. |
| `capabilities` | Optional. What the mod says it does, shown to the person at install, from the list below. Splice withholds what a mod uses and was not granted ([below](#the-capability-wall)). |
| `tools` | Tools, each a name or an object with settings ([below](#tool-hook-and-config-settings)). A name matches `[a-z][a-z0-9_]*` and contains no `__`, the rule a mode's tools follow. The model is offered the tool as `mcp__<mod>__<tool>`, and that whole name is at most 64 characters, so a 40-character mod name leaves 17 for the tool. Each tool has its files under `tools/`. |
| `hooks` | Optional. Each event's limits, by event name ([below](#tool-hook-and-config-settings)). **Listed, not applied yet.** |
| `config` | Optional. The settings the administrator fills, by name ([below](#tool-hook-and-config-settings)). **Listed, not read yet.** |
| `pages` | `{ name, title }`: a page an app opens. `name` is 1–40 characters of `a–z`, `0–9` and `-`; `title` is shown before the mod answers. The mod draws it by answering `ui.render`. |
| `commands` | `{ name, description }`: a command a person runs. `name` is 1–40 characters of `a–z`, `0–9` and `-`. The mod answers `command.run`. |
| `views` | `{ uri, name, mimeType?, file? }`: a `ui://` view a tool's answer may return. `mimeType` defaults to `text/html;profile=mcp-app`. With `file`, the view is that static HTML, relative to the mod's root. Without it, the mod answers `ui.render` for that uri. |

For example, `campaignboard` and `reviews` are valid mod names; `campaign-board` is not.

The capabilities a mod may name, each shown to the person as one line:

| capability | the mod says it |
|---|---|
| `watch-sessions` | reads `session.start` and `session.end` |
| `change-launch` | changes a process's environment, arguments or MCP configuration |
| `watch-turns` | reads turn, request, stream and response events |
| `change-requests` | changes what is sent to a model or what comes back |
| `answer-tools` | answers tool calls on its own server |
| `add-rows` | adds or changes rows in the session list |
| `draw-ui` | draws pages, rows' views or tool views |
| `run-commands` | answers commands a person runs |
| `serve-http` | answers HTTP requests under its own path |
| `read-bodies` | reads what a request or a response says, not only its metadata |
| `splice-tools` | gives the model tools that Splice answers inside the turn |
| `use-secrets` | reads secrets the administrator names in the mod's settings |

### The capability wall

A mod gets what its capabilities cover. When it uses something they do not, the mod still loads and everything else in it
works. Splice withholds that one thing, says so, and offers the grant:

```
recorder uses turn.start and turn.complete, which need the capability watch-turns. You have not granted it, so Splice withholds them and runs the rest.
  To grant it: splice mod enable recorder --grant watch-turns
```

The same words are in the install output, `splice mod list`, `splice doctor`, the mod's log, the console's Splice Mods
window, and the mod's row in `GET /api/mods` (`granted`, and `missing` with `capability`, `uses`, `text` and `command`).
Nothing is granted until a person runs the command. The grant reaches the running process; it is not restarted.

| used | needs |
|---|---|
| `session.start`, `session.end` | `watch-sessions` |
| turn, request, stream and response events, a `tool.call` handler that only observes, `request.tagged` | `watch-turns`; `change-requests` or `read-bodies` also cover it |
| a tool the harness calls | `answer-tools` |
| `sessions.list` | `add-rows` |
| `ui.render` | `draw-ui` |
| `command.run` | `run-commands` |
| a tool with `"answered_by": "splice"` | `splice-tools` |
| a `config` setting of type `secret` | `use-secrets` |

`mod.start`, `mod.stop` and a view's static `file` need nothing. `mod.start`'s `served` list names what Splice serves, not
what this mod was granted.

- **Installing** a mod shows what it declares and is the yes to that. So is `splice mod enable <name> --accept` after its
  files changed.
- **A linked mod** that later declares more is offered the addition; a plain `splice mod enable` does not grant it.
- **A mod in a mods folder**, global or a project's, has what its manifest declares, because putting it there is the yes.
- **A mod that ran before this version** keeps everything it had and is asked nothing. Installing it again, or accepting
  changed files, puts it behind the wall.
- **Removing** a mod forgets its grants. They are in `mods/grants.json` in Splice's state folder.

Mods run as you, not in a sandbox. The wall decides what Splice hands a mod; it does not stop a mod's own code from
reading a file or opening a connection.

### Tool, hook and config settings

Splice checks these fields at install, names every wrong one in one answer, and shows them in `GET /api/mods` and the
console. **This version does not act on them yet**: it runs no tool with `"answered_by": "splice"`, applies no hook
setting and reads no `config` value. A mod that uses them is told so at load, in the install output and in
`splice mod list`, and the rest of it works. [`contract/examples/support`](contract/examples/support/) uses every field.

A tool is a name, or an object. `{ "name": "x" }` means the same as `"x"`: a tool the harness lists and calls on the
mod's own MCP server. Both forms need the tool's files under `tools/`. With `"answered_by": "splice"` Splice will answer
the tool inside the turn, and only such a tool takes the other fields:

| tool field | value |
|---|---|
| `name` | The tool's name. |
| `answered_by` | `"harness"` (the default) or `"splice"`. |
| `shown` | `"named"` (the default) or `"unnamed"`: how the client is told the tool ran. |
| `flow` | `"pause"` (the default) holds the turn until the tool answers, `"background"` lets it go on, `"return"` makes the result the end of the reply. |
| `timeout_s` | Whole seconds, or `"cache"`: until just before the provider's cached copy of the conversation goes cold. |
| `on_timeout` | `"fail"` (the default) tells the model, `"refuse"` refuses the turn, `"background"` delivers the result later. |
| `keep_warm` | `true`, `false` or `{ before_s, max }`: keep the provider's cache warm while the tool holds the turn. |
| `progress` | `true` or `false`: whether the tool reports progress. |
| `worker` | What answers in place of code in the mod; see below. |

`hooks` is an object keyed by event name. This is `mod.json`'s field; `hooks/hooks.json` still lists the modules.

| hook field | value |
|---|---|
| `timeout_s` | Whole seconds a handler may take. |
| `on_failure` | `"open"` goes on without the mod, `"closed"` refuses the turn. |
| `order` | A whole number; lowest runs first. |
| `worker` | What answers the event in place of code in the mod. |

A `worker` is `{ "kind": "http", "url", "auth" }` or `{ "kind": "mcp", "server", "tool" }`. `url` may use
`${config.<name>}`. `auth` is optional and is always `${config.<name>}` naming a `secret` setting, because a key written
in a manifest would travel with the mod.

`config` is an object keyed by setting name (1 to 40 characters of `a-z`, `0-9` and `_`, starting with a letter). Each
setting has a `type` (`"string"`, `"number"`, `"boolean"` or `"secret"`) and may have a `description` and, unless it is a
secret, a `default` of its type.

### Declared, never registered

There is no `$.tool.register`, no `$.command.register` and no `$.ui.register`. Each moved into
`mod.json`:

| instead of | declare it in `mod.json` | and answer it with |
|---|---|---|
| `$.tool.register` | `tools`, with each tool's files under `tools/` | a `tool.call` hook |
| `$.command.register` | `commands` | a `command.run` hook |
| `$.ui.register` | `pages` and `views` | a `ui.render` hook, or a view's static `file` |

The handle `$` keeps what changes while the mod runs: `store`, `clock`, `log`, `sessions` and
`ui.respond`. Anything a session or an app must see before the mod runs, or without it running, is
declared in `mod.json`. Anything that changes per request is answered by a hook.

The first reason is that Splice can list a mod's tools, commands and views without running its
code. `GET /api/mods` reads them from the installed manifest, so an app can show what a disabled,
failed or restarting mod offers, and a person can see what a mod adds before it ever runs.

The second reason is that a tool list has to stay the same for the whole conversation. Splice writes every
`tools/list` answer a session receives itself, and it refuses to carry a tool change partway through
a conversation. A request that removes a tool mid-conversation is declined, and the turn is not sent,
because Splice cannot make that removal hold. The tool list is also part of the prompt-cache key. If
tools were registered when a mod started, a session launched while that mod was restarting would get
a different list than its neighbour launched a second later. The two sessions would see different
tools and fall out of each other's cache, though nothing about them differs. Reading the list from
files makes it the same for every session that runs the same version of the mod.

## Tools

`tools/<name>.json` is the input schema, `tools/<name>.md` is the description and
`tools/<name>.meta.json` is the `_meta`. Splice assembles them into one `tools/list` entry
(`ToolDefinition`) on the mod's own standard MCP server at `/mcp/<name>`, answered with `tools/call`. The mod answers
a call with a `tool.call` handler filtered to its own tool (`{ tool: "board" }`) or, to answer all of them, to its
own server (`{ server: "<mod>" }`). A `tool.call` handler with no filter, or one for another server's tool, only
observes the model's tool blocks and never answers; the same mod can hold both. Splice offers a declared tool only when
a handler answers it, so a tool nothing answers is not in `tools/list`. A tool's name is
`[a-z][a-z0-9_]*` with no `__`, and the name the model is offered, `mcp__<mod>__<tool>`, is at
most 64 characters. The schema's root `type` is `object`; other JSON
Schema keywords such as `oneOf` are preserved.

`_meta.ui.visibility` lists who may call the tool, `model`, `app` or both (`ToolVisibility`); absent
means both. `_meta.ui.resourceUri` names the view its answers draw in, which must be a view the
manifest declares. A tool meant only for views and row buttons is marked:

```json
{ "ui": { "visibility": ["app"] } }
```

On `/mcp/<name>`, Splice lists and accepts only model-visible tools. A client cannot turn a tool
call into an app action by adding a caller or session field. The tool's `session` identifies the
MCP connection, not a session row. Treat it as opaque: never parse it or compare it with a session row's `id`. Console row buttons use the authenticated
app action route, which accepts only app-visible tools. The sandboxed document receives no key.

A third-party MCP Apps host can fetch and render a view over standard MCP; it does not acquire
Console action privileges. Visibility does not protect actions reachable through other routes,
files or shell commands. Authorize sensitive operations where they happen.

A tool's answer that names a view is built with `$.ui.respond({ text, ui })`: the model reads `text`, and a host that
draws MCP Apps reads the view named by `ui`. The view's address is `_meta.ui.resourceUri` on the tool, and it must
be one the manifest declares. A client that draws no views still gets the words.

## `on`, the one primitive

```ts
export const register: Register = (on) => {
  on("turn.complete", async ($, e, next) => {
    $.log(`Turn ${e.turn} ended: ${e.outcome}`);
    await next(e); // call this mod's next observer, not the turn
  }).catch(async ($, e, next) => {
    $.log(e.error.message);
    await next(e);
  });
};
```

`Register` is what this host runs for turns: its turn handlers receive the metadata in [What a handler is told](#what-a-handler-is-told).
The wider contract, `Register<"full">`, with turn bodies, frames, tool arguments and answers that change a turn, is
**not served** by this host; its shapes (`FullTurnStart`, `FullRequestSend`, `FullStreamEvent`, `FullToolCall`,
`FullResponseReceive`, `FullTurnComplete`) are kept for contract reference only. Neither a handler's return nor a
changed value passed to `next` changes a turn. Use `Register` (observe) or `Register<"serve">`. The answers this host
does serve (rows, views, pages, commands and your own tools' results) are the ones in [What a mod adds, and who sees it](#what-a-mod-adds-and-who-sees-it).

Use a literal event name, or narrow a dynamic name to one event first. That name determines which filter
keys are valid and the types of `e`, `next(e)` and the handler's answer, including in `.catch`.

### Events

For the turn events this table names what the wider contract declares. What a handler really receives is the metadata in
[What a handler is told](#what-a-handler-is-told), and nothing it returns or passes on changes a turn.

| event | filter | what it is |
|---|---|---|
| `mod.start` | | The mod loaded: `mod`, `version`, `served` (registered events this host supports), `refused` (why other requests are not served). |
| `mod.stop` | | The mod is about to unload: `mod`, `version`, `reason`. |
| `session.start` | | A process began serving a session: `session` (the harness's own session id, the `session_id` of `GET /api/sessions`), `cwd`, `labels`, and `seenBefore`, true when that id was seen earlier. |
| `session.end` | | The process serving that session is gone: `session`, `cwd` and `labels`. One id is one session, however many processes serve it. |
| `launch.prepare` | | **not served** (refused at load): the contract shape names `session`, `cwd`, `labels`, `env`, `args`, `mcp`. |
| `sessions.list` | | Splice is assembling normalized rows: `surface`, `allRows`. Wrap `await next(e)` to add rows or change them; `allRows` says whether the reader asked for mod rows. The legacy HTTP response does not use this chain's output. |
| `turn.start` | | A turn began: `session`, `turn`, `labels`, `model`. |
| `request.send` | | A request is about to go to the model: `session`, `turn`, upstream `model`, `round`. **Not served**: its `body`. |
| `stream.event` | | One event of the model's stream: `session`, `turn`, `seq`, `type`, `bytes`. **Not served**: the event itself, or dropping it. |
| `tool.call` | `{ server?, tool? }` | With a filter that names one of the mod's own tools, a call to answer: `caller`, `session`, `turn?`, `server`, `tool`, `arguments`. A `model` call always carries `session`; an `app` call can be sessionless. Answer a `ToolResult`: `content`, `structuredContent?`, `isError?`, `_meta?`. Any other handler observes the model's tool blocks as metadata, without `arguments`. |
| `response.receive` | | A response arrived: `session`, `turn`, `model`, `status`, `attempt`. **Not served**: its `body`. |
| `turn.complete` | | The turn ended: `session`, `turn`, `model`, `stopReason`, `usage` (`input`, `output`, `cacheRead`, `cacheWrite`; `input` includes the two cache counts). |
| `ui.render` | `{ surface?, slot? }`; add `page` only with `slot: "page"` | An app asks the mod to draw a page, a row or a view. |
| `command.run` | `{ command }` | A person ran one of the mod's commands: `command`, `args`, `session?`. Answer `{ text }`. |
| `http.request` | `{ path?, method? }` | **not served** (refused at load): the contract shape for a request under `/mods/<name>/…`. |

For `tool.call`, the host binds the session from trusted launch or session provenance. A tool
argument or untrusted request metadata cannot supply that identity. An app call tied to a session
gets its identity from host context too. The calls a handler answers are calls to the mod's own tools, selected by a
filter naming its own server or tool; a model's calls to any other server's tools, and every call an unfiltered
handler hears, reach a handler only as the metadata in [What a handler is told](#what-a-handler-is-told).

A mod handles at most 16 requests (`tool.call`, `sessions.list`, `ui.render`, `command.run`) at once. A request counts
until its handlers have returned, so a caller that gave up, or a handler that never ends, still holds its place;
a request over the limit is refused at once with an error. Keep handlers short and make a long one stop on its own.

### The handle `$`

- `$.store`: `get`, `set`, `delete`, `list(prefix?)`. A durable key-value store that belongs to the
  mod alone, of JSON values up to 64 KiB each and 16 MiB in all. It survives restarts and removal.
- `$.clock`: `now()`, and `after(ms, fn)`, which returns a function that cancels it.
- `$.log(msg)`: writes a line to the mod's own log, `<logs>/mods/<name>.log`.
- `$.sessions`: `list()` returns every session's row; `invalidate()` tells readers the rows changed, so they ask
  again and `sessions.list` runs again. Call it after a change that moves a row, such as the example's `resolve`.
- `$.ui.respond({ text, ui })`: the answer a `tool.call` handler returns when it carries both the
  words the model reads and a declared `ui://` view.

## App discovery and rows

> `GET /api/mods` and mod rows are served; see [above](#get-apimods). Rows reach readers through
> `GET /api/sessions?kind=all` and Console Sessions; plain `GET /api/sessions` carries none.

On connect, an app reads **`GET /api/mods`** ([example](contract/examples/mod-catalog.json)) on the
management API.
The `{ mods }` catalog includes installed mods even when disabled or failed, so an app can show
what they offer without running them. Each entry carries the manifest's identity and declarations
(including surfaces, capabilities, pages, views and tool names) along with the runtime, enabled
flag and state. The catalog also lists the other extensions this Splice has, modes and capabilities,
[after the mods](#get-apimods); a mod's entry is one whose `runtime` is `ts`. Its `state` is one of `starting`, `running`, `restarting`, `stuck`,
`failed` or `disabled`. An app chooses which surfaces and UI it supports.

**`GET /api/sessions?kind=all`** returns **`{ rows, revision }`** with normalized v2 rows
([example](contract/examples/sessions-list-response.json)). Compare the revision with the number returned
by `GET /api/mods/ui/revision` in its `revision` field. A different value means the serving mods changed
or a mod invalidated its rows. This does not track ordinary host session updates.
Plain `GET /api/sessions` stays on
the existing SessionsRoutes wire: `sessions` with `session_id` and `waiting_for`, plus `reading`,
`note_versions`, `gone_mark`, and, when present, `gone_held`, `gone_older` and `error`.
Splice builds that answer from host sessions alone without invoking `sessions.list`. No mod output
can change it, including a mod row incorrectly marked as a session.

The v2 `SessionRow` is either a `HostSessionRow` or a `ModSessionRow`. In TypeScript, check
`row.mod !== undefined` to narrow to a mod row. The fields include:

- `id`: for a session, `id` **is** the harness's own session id, the value `GET /api/sessions` has
  always answered as `session_id`. A row has no separate `session_id` field: key every lookup of a
  session on `id`. A mod's own rows are `<mod>:<id>`. A session id never contains `:`, so the two
  cannot collide.
- `kind`: `session` is reserved for host rows, which have no `mod`. A mod row has its own kind and
  a required `mod` naming its owner.
- `parent`: the `id` of the row this one sits under. When no row in the same answer carries that
  id, Splice keeps the row at the top level and reports that its parent was not found, naming the mod, the row and the
  missing id, where the person sees a mod's state. A hierarchy that silently collapsed would look the
  same as a mod with no hierarchy, so it is said instead.
- `title`.
- `status`, from one set every row shares: `working`, `waiting` (waiting on the person), `paused`,
  `done` or `failed`.
- `progress`: `{ done, total }`.
- `needs`: `{ text, deadline? }`. On a session's row it carries what `waiting_for` says; `deadline`
  is an ISO 8601 instant with its offset.
- `labels`: the session's labels, or the labels a mod gives its row, under the rules below.
- `actions`: up to four buttons. Each has a `label`, a `tool` on the mod's own server with its
  `arguments`, `confirm` to ask before calling, and at most one text `input`, which is collected
  and passed as `arguments[input.name]`. Use the bare tool name, not `mcp__<server>__<tool>`.

For each handler's changes, the host checks its installed manifest rather than trusting the row's
claim. New mod rows must name that mod, use its exact `<mod>:` prefix with a nonempty local ID and
use a kind other than `session`; native session IDs must come from the host listing. Splice rejects
a row that claims another mod's ownership, has more than four actions or names an action tool that
the owning mod did not declare or that is not visible to apps. These are display and compatibility
checks, not authorization. TypeScript checks the row shapes and action limit, not the installed
manifest or the host's session IDs.

See [`contract/examples/session-row.json`](contract/examples/session-row.json) and
[`contract/examples/mod-row.json`](contract/examples/mod-row.json).

## `ui.render`

The mod answers it for a `page` declared in `mod.json`, for a `row`, and for a `view` declared without a `file`
(a view with a `file` is served as that static HTML and needs no handler). The same HTML is what
`resources/read` returns for a dynamic view on the mod's MCP server.

The request carries the `surface`, a `slot` ([page](contract/examples/ui-render-request.json),
[row](contract/examples/ui-render-row-request.json) or [view](contract/examples/ui-render-view-request.json)),
the `width` in CSS pixels, the `theme` (`light` or `dark`) and, when the page, row or view belongs
to one, the `session`. The slot is `{ kind: "page", page }`, `{ kind: "row", row }` or
`{ kind: "view", uri }`. The answer is `{ html, title, height? }`.
`html` must be a self-contained document: the app frames it sandboxed with no origin to load from,
so inline every style, script and image. An answer for a page name the manifest did not declare is
refused, and the person is told the mod's name and the page's.

## Environment variables

### `SPLICE_LABEL_<KEY>=<value>`

Set this in the shell you start a session from, for any command Splice launches. It arrives as `labels` on that
session's events and on its row: `SPLICE_LABEL_TICKET=ENG-412` becomes `labels.ticket = "ENG-412"`. Today that row
is the session's entry in `GET /api/sessions` and in `$.sessions.list()`.

- `KEY` is 1–32 characters of `A–Z`, `0–9` and `_`, starting with a letter, and arrives lowercased.
  Environment names are upper case by custom and case does not carry reliably between shells, so a
  label key has a single case on the wire.
- The value is up to 256 bytes of UTF-8 with no control characters.
- A session can have at most 16 labels.

A variable that breaks one of these rules is left out, and the launch prints which one and why, such as
`ignoring SPLICE_LABEL_TICKET: duplicate key`. The limits
exist because labels ride on session events and on the normalized row in
`GET /api/sessions?kind=all`, which apps poll. However a launcher sets them, a session's labels must stay at a few
kilobytes. Labels are keys a reader filters on, such as a ticket, a project or a lane, not a place
to carry documents.

### `SPLICE_MODS_OFF`

Read at launch. `1` turns off every mod; a comma-separated list of mod names turns off those mods.
A session launched with it is reported to none of the named mods: they hear none of its session or turn events,
and it is left out of their `$.sessions.list()`. None of their servers is offered to it. A
name that is not an installed mod is still honoured, and the launch warns
`SPLICE_MODS_OFF names a mod that is not installed: <name>`.

## The example

[`example/`](example/) is a complete mod, `reviews`, and everything it registers or declares is served. A
`session.start` hook opens a review for a session launched with `SPLICE_LABEL_REVIEW=<title>`. `sessions.list` adds a
row under that session for each open review, with Approve and Ask-for-changes buttons that show in Console Sessions.
The buttons call `resolve`, a tool marked for the app alone, which closes the review and calls
`$.sessions.invalidate()`. The model's `board` tool answers with words and the `ui://reviews/board` view, and a
`queue` page lists every open review. `bun test mods` checks the
JSON examples against their declarations, compiles the configured hook modules, and checks that
buttons on a row the example produces target tools declared by the mod and marked app-only.
