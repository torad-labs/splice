[README](../../README.md) · [Wiki Home](README.md)

# Splice Modes & Extensions

Extend what every session can do without touching the client: **modes** give the model tools splice answers, serve MCP App pages and act at the door's moments; **TypeScript mods** watch sessions and turns, and add tools, views and rows to sessions, from a process of their own; **capabilities** run your own work before a turn goes upstream; and **code mode** lets a ChatGPT model run a script of tool calls inside splice. Most of it is off until you switch it on; `ccd_session`, `visual` in Claude Desktop, and code mode are the exceptions.

[What is what](#what-is-what) · [Modes](#modes) · [Install an external mode](#install-an-external-mode) · [Turning a mode on and off](#turning-a-mode-on-and-off) · [Door hooks](#door-hooks) · [Modes that ship](#modes-that-ship) · [TypeScript mods](#typescript-mods) · [Capabilities](#capabilities) · [Code mode for ChatGPT](#code-mode-for-chatgpt) · [Logs and failures](#logs-storage-and-how-failures-are-reported)

**Adding a local extension?** See [folder discovery, project extensions and rollback](../../plugin/skills/splice-mods/SKILL.md)
or run `splice plugin show splice-mods`. The table and installation commands below describe built-ins and
managed installations; a folder package does not require an install record or a TOML pin.

**A project's own extensions.** A folder you trust in Claude Code can carry `.splice/mods/` and
`.splice/mcp-services/` with the same layout and the same powers as `~/.splice/`: TypeScript mods and mode archives
with tools, `ui://` views, rows, hooks and routes, and MCP server records. They run as you, unsandboxed, under the
same grant that lets Claude Code run the folder's `.mcp.json` servers and hooks. The folder's sessions get the tools
at their door as `mcp__project_<server>__<tool>`; while the folder is served, its mods and `kind = "mcp"` archives
are also listed as MCP servers under their clean `<name>` (or a readable `<name>-<repo-slug>` when another global mod,
mode, person's MCP server or repository holds that name) in the MCP list of a launch in that repository and in
Desktop's `claude_desktop_config.json` (its connectors). Linked git worktrees share their main checkout's
project, so one repository is one connector. An untrusted folder gets nothing. Splice checks which folder a session is
in when it offers the tools; a call then runs, and is refused only if you withdraw the folder's trust. Linux
and macOS. See the [skill](../../plugin/skills/splice-mods/SKILL.md) for naming and verification, and
[a project's own servers](mcp-hub-and-sync.md#a-projects-own-servers) for the records.

## What is what

Splice uses two words. A **mode** is Kotlin code on the JVM, inside the daemon: the ones that ship are built into `splice.jar`, and you can add more as a JAR. A **mod** is a folder of TypeScript that `splice mod` installs and runs in its own Bun process. Three names cross over, and all three are modes: the `splice.toml` table that loads an external mode JAR is `[[mods.jar]]`, a team server serves a mode's routes under `/server/mod/<name>/`, and the console's Settings part that lists and switches modes is called **Splice Mods**, where each mode is shown by a display name (`visual` is "Visual Stage"). The console's Splice Mods window switches modes. Below them it lists the TypeScript mods, a served project's archives and the capabilities of `splice.toml`, each with how it runs and where it is declared, and switches none of those. Console Sessions draws the rows a mod adds.

| What you are looking at | Where it lives | How you turn it on | What it can do |
| --- | --- | --- | --- |
| **Built-in modes with tools**: `ccdsession`, `tableapp`, `visual` | `modes/<name>/`, built into `splice.jar` | Each manifest's default; [`[modes.<name>]`](#turning-a-mode-on-and-off) in `splice.toml`, the console or `splice setup` | Tools the model calls, `ui://` pages, `/api/` routes, door hooks |
| **Request-lifecycle extensions with no tools and no UI**: [request-lifecycle-only modes](#a-request-lifecycle-only-mode) such as the built-in [`gather`](#gather) (off), any mode's [door hooks](#door-hooks), and [capabilities](#capabilities), among them the built-in [Context Getter](#the-context-getter) (off) | A mode manifest's `[hooks]`, or a `[capabilities.<name>]` table in `splice.toml` | A mode's switches (`[modes.gather] on = true` for `gather`); a capability's `heads` list | Add context to a session's first message, choose its model, rewrite or refuse requests, responses and tool calls, gather context before the first turn |
| **Starter templates**: `template`, `templateapp` | `modes/template/`, `modes/templateapp/`, built in and off | Built to be copied into a new mode; `splice setup` never offers them, and the console lists them apart under **Starter Templates** | One tool each, to show the shape of a door mode and of an mcp mode with an MCP App |
| **TypeScript mods** (Mods v2) | A folder with `.splice-mod/mod.json`, installed into `~/.splice/state/mods/` | `splice mod install`, `enable`, `disable`, `remove` | Observe sessions and turns, keep a store, write a log; serve its own tools at `/mcp/<name>`, `ui://` views, rows with buttons in Console Sessions, pages and commands. A mod cannot change, answer or slow a turn |
| **Pinned external JAR modes** | A JAR you build, named in `[[mods.jar]]` | `splice check-config`, then `splice restart` | Everything a built-in mode can do, from code splice did not ship |

## Which extension do I want?

| You want to | Use |
| --- | --- |
| Give the model new tools, answered inside splice, on any provider | A door mode (`kind = "door"`) |
| Serve an MCP server (with optional MCP App pages) without running a process | An mcp mode (`kind = "mcp"`) |
| Add context to a session's first message, choose its model, rewrite requests or responses, or refuse a turn | A mode's [hooks](#door-hooks), in a [request-lifecycle-only mode](#a-request-lifecycle-only-mode) when it needs no tools |
| Run a policy check, reviewer or context gatherer before a session's first turn, as a service you write | A [capability](#capabilities) |
| Give every session a quick orientation to its folder (layout, git branch and state, build manifests, doc headings, file paths that match the first message), with no model call and in at most 5 s | The [`gather`](#gather) mode, which ships off |
| Hand the model a summary of the project that a model explored for it: the files that matter with line ranges, entry points, how it builds and tests | The [Context Getter](#the-context-getter), a capability that ships off |
| Watch sessions and turns, count tokens, record what happened, without a JVM build | A [TypeScript mod](#typescript-mods) |
| Give sessions tools and MCP App views, or put rows with buttons in Console Sessions, from TypeScript with no JVM build | A [TypeScript mod](#typescript-mods) (tools, views and rows) |
| Let a ChatGPT model batch tool calls in a script | [Code mode](#code-mode-for-chatgpt) (on by default) |

## Modes

A mode packages tools, guidance and the code that answers those tools. Built-in modes come from `modes/<name>/` and ship in Splice's JAR. To load a mode without rebuilding Splice, [declare its external JAR](#install-an-external-mode) in `splice.toml`.

| Kind | Who answers a call | What the client sees |
| --- | --- | --- |
| `door` (default) | splice, inside the turn | Nothing: the client never sees a door mode's call. Works on Anthropic, Chat Completions and Responses providers |
| `mcp` | The daemon itself, as an MCP server at `/mcp/<server>` on the control port (no process) | The mode's tools as ordinary MCP tools, and its pages in clients that draw MCP Apps |

The model sees each tool as `mcp__<server>__<tool>`. A door mode's `prompt.md` is placed once per session, the same bytes on every request, alongside its tools; a door mode with no tools offers none, so its `prompt.md` is not placed (for an mcp mode it is the server's `instructions`). A broken mode is left out and said, with every finding listed at once, while the rest run; `splice check-config` reads the same catalog. Two modes may not share a name, a server name or an offered tool name, whether they are built in or come from JARs: of two built-in modes that share one, the later in name order is left out.

```text
modes/<name>/
  mode.toml                the manifest
  prompt.md                optional: guidance for the model
  tools/<tool>.json        each tool's input schema ("type": "object")
  tools/<tool>.md          each tool's description, as the model reads it
  tools/<tool>.meta.json   optional: the tool's _meta, passed to the client untouched
  resources/               optional: an mcp mode's ui:// pages
  build.gradle.kts         plugins { id("splice.mode") }
  src/main/kotlin/         the handler, in package splice.modes.<name>
  src/test/kotlin/         the mode's tests
```

A manifest looks like this (the `templateapp` one, shortened):

```text
name = "templateapp"
summary = "Shows a note as a page beside the conversation: an mcp mode with an MCP App, to copy."
server = "templateapp"
handler = "splice.modes.templateapp.TemplateAppMode"
tools = ["show_note"]
kind = "mcp"
on = false

[heads]
only = []
off = []

[callers]
off = []

[[resources]]
uri = "ui://templateapp/note"
name = "note"
mimeType = "text/html;profile=mcp-app"
file = "note.html"
_meta = { ui = { csp = { connectDomains = [], resourceDomains = [] } } }
```

The manifest's keys, the handler contract (`splice.modes.api.Mode`, `ModeAnswer.Text` / `ModeAnswer.Error`, `ModeStore`, `routes`, `serve`) and the steps for adding a mode (copy `modes/template` or `modes/templateapp`, then `./gradlew :modes-<name>:test`) are in [`modes/README.md`](../../modes/README.md). A mode's name is `[a-z][a-z0-9]*` and is also its folder's name; a server or tool name is `[a-z][a-z0-9_]*` with no `__`, and `mcp__<server>__<tool>` is at most 64 characters.

A handler that throws is answered for it: the model reads `mode <name> failed: <exception class>` as an error result, with nothing from the exception's message.

### A request-lifecycle-only mode

A mode does not need tools. A door mode that declares [hooks](#door-hooks) and no tools acts only at the door's moments: it never adds a tool, a prompt or an MCP server to a session. The built-in [`gather`](#gather) is one.

- **What the manifest may leave out.** `tools` may be omitted or written `tools = []`. `server` may be omitted on a `kind = "door"` mode with no tools, and then takes the mode's `name` (it still counts toward the rule that no two modes share a server name). A mode that lists any tool, and every mcp mode, still needs `server` (`mode <name>: server is missing`). `name`, `summary` and `handler` are always required.
- **What is refused**, each a boot finding listed with the rest:
  - `mode <name>: mode declares no tools, no hooks and no routes`: a mode with no tools and no hooks whose handler declares no management `routes`. A door mode with routes and nothing else loads, as an API-only mode.
  - `mode <name>: an mcp mode needs at least one tool or resource; use kind = "door" for a hook-only mode`: a `kind = "mcp"` mode with no tools and no `[[resources]]`, even when it declares hooks.
  - `mode <name>: a hook with no worker is answered in-process, and <handler> is not a ModeHooks`, as for any mode whose hook has no `worker`.
- **The handler.** `Mode.answer` has a default that answers an error (`this mode declares no tool <tool>`), so a tool-less handler implements only `ModeHooks.hook`, plus `routes` if it serves any. When every moment names a `worker`, the handler can be an empty class implementing `Mode`; it must still exist, because `handler` is required.
- **What it costs a session.** Nothing in the request but what its hooks add: no tool definitions and no `prompt.md` (the door offers only modes that have tools), no `--mcp-config` entry for a launch and no entry in Claude Desktop's configuration (only an mcp mode with a tool or a resource is served). Its hooks run wherever the mode is on, by the same [switches](#turning-a-mode-on-and-off) as any mode.
- **How it shows.** `GET /api/modes` gives it `"lifecycle_only": true` with `"tools": []` and `"resources": []` (`lifecycle_only` is true exactly when a mode has hooks, no tools and no resources; an API-only mode is `false`). `splice status` prints its hook moments where tools would be: `mode  gather  off  door  hooks: session_start`. The console's Splice Mods card badges it **Request Lifecycle** and **Hooks-only**, followed by a badge per moment, and lists each hook as `Hook · <moment>` with its worker, time limit and failure policy (`in-process · 5s · open`).

A manifest for one, answered by an HTTP worker so the handler needs no hook code (from [`modes/README.md`](../../modes/README.md#request-lifecycle-only-api-only-mods)):

```text
name = "policy"
summary = "Checks requests against an external HTTP policy service."
handler = "splice.modes.policy.PolicyMode"
kind = "door"
on = false

[hooks.request]
timeout_s = 5
on_failure = "closed"
worker = { kind = "http", url = "http://127.0.0.1:9100/hook", auth_env = "POLICY_HOOK_KEY" }
```

### An mcp mode

- **Where it is served:** the daemon answers `initialize`, `tools/list`, `tools/call`, `resources/list` and `resources/read` at `/mcp/<server>`.
- **How a client finds it:** every launch on a head where the mode is on for its caller gets one more `--mcp-config` file (for `claude` on the door, which runs no head, where the mode is on for every head for `door`), `~/.splice/state/own-mcp-<command>-<caller>.json`, or `own-mcp-door.json` for `claude` on the door (owner-only, with an MCP-scoped key). A caller on `[callers] off` gets none, nor does a caller the mode is not on for (a terminal's launch of `visual` while `splice.toml` says nothing), nor a launch that passes `--strict-mcp-config`, which asked for its own servers alone.
- **Timing:** a session already running when the mode is turned on sees it only on its next launch; turned off, the server stops answering at once.
- **Claude Desktop:** with Desktop on the gateway, a mode on for every head for `desktop` (by `splice.toml`'s `on`, else the manifest's `on` or `on_for`; no `[heads] only`, and no `"desktop"` on `[callers] off`) is listed in Desktop's `claude_desktop_config.json` as an entry naming splice's `desktop-mcp` bridge and the server, with no address or key; the bridge reaches the daemon with the MCP access key from the state folder. Splice updates that file at daemon start, at `splice desktop on` and when the mode is switched in the console or with `PUT /api/modes/<name>`, with no daemon restart, but Desktop reads it only when it starts: quit the whole app and reopen it.
- **Same name as one of yours:** a server of yours (imported, in `~/.claude.json`, installed with `splice mcp install NAME`, in your usual Desktop's `claude_desktop_config.json`, or one you added to a gateway profile's, where every entry but splice's `desktop-mcp` bridge entry is yours) with the mode's server name keeps it everywhere: splice's `/mcp/<server>` answers yours, and no launch or Desktop configuration lists the mode. `splice status` and `GET /api/modes` (`server_taken`) say so. Rename yours to have the mode.
- **Who calls:** the mode is told the caller a request names: `door` for `claude` (on the door, or wrapped on the Claude head, whose entry also names that head), `head` for a head's own command, `desktop` for Claude Desktop, and a named caller is answered where the mode is on for it (`[callers] off` and `on_for` included). A request that names none, such as a host reading a page with the management key, is answered while the mode is on for any caller, and the mode is told no caller. The caller is the `X-Splice-Caller` header the client sends: any holder of the MCP access key can write any caller in it, so it grants nothing, and a mode must not decide anything that matters on it. `[callers] off` only chooses where the mode is offered.
- **Pages:** a tool whose `tools/<tool>.meta.json` says `{ "ui": { "resourceUri": "ui://<server>/<page>" } }` shows that page in clients that draw MCP Apps. Others show the tool's answer as any tool's result.
- **The session it is told:** an mcp mode's call carries the client's MCP session id, not the id `/api/sessions` gives the session, and no folder or model: the MCP transport does not carry them.

### MCP App pages (`ui://`)

An mcp mode serves a page as an MCP resource, and a tool names the page its answers draw in:

1. Declare each page in the manifest as a `[[resources]]` entry: `uri` (`ui://<server>/<page>`), `mimeType` (`text/html;profile=mcp-app` for an MCP App), an optional `name` (the last part of `uri` by default), and either `file`, a file under the mode's `resources/` folder, or no `file`, in which case the handler's `resource(uri)` gives the content when a client reads it. `_meta` is passed to the client as written; the shipped pages use it for a content security policy that allows no origin, `{ ui = { csp = { connectDomains = [], resourceDomains = [] } } }`.
2. Point the tool at it in `tools/<tool>.meta.json`: `{ "ui": { "resourceUri": "ui://<server>/<page>" } }`. Add `"visibility": ["model"]` to ask a host that follows MCP Apps to refuse the page's own calls of that tool.
3. Write the tool's text answer so it stands on its own: a client that does not draw MCP Apps shows only that.

Claude Desktop draws MCP Apps beside the conversation. Claude Code in a terminal does not, which is why `visual` is offered to Desktop alone by default. Only an mcp mode serves resources; a door mode's calls never reach the client.

### Routes a mode serves

A mode can answer HTTP requests in two places. Neither exists until a mode declares it, and none of the built-in modes declares a team-server route.

| | Management routes | Team-server routes |
| --- | --- | --- |
| Declared by | The handler's `routes`: a list of `ModeRoute(method, path, handler)` | The handler's `serve(request)` |
| Path | The exact path the mode names, under `/api/` (the built-in modes use `/api/<something>`), on the control port. A `{name}` segment matches any one segment, as in `/api/suggested-tasks/{task_id}/claim` | `/server/mod/<mode name>/...` on the team server's listener |
| Who can reach it | Loopback only: the control plane refuses a request whose `Host` is not a loopback name. Bearer: the management key, or the console key the console holds in its place. Anything else gets 401 `{"error":"unauthorized"}` | A live personal team key, and only while `splice.toml` sets `[modes.<name>] server_routes = true`; `server_admin_only = true` keeps it to `[server] admins` (inside `admin_cidrs` when set) |
| What the mode is handed | `ModeRequest`: method, the request's path, its query (first value of each), its JSON body (or null), and the mode's store. A body that is not JSON is refused with 400 `{"error":"the body is not JSON"}` before the mode sees it | `ModRequest`: method, the path after `/server/mod/<name>` as decoded segments, the caller (`person`, `team`, `admin`, never their key), the headers `accept`, `content-type` and `user-agent` only, the query (minus any value that looks like a credential) and a body of at most 1 MiB read within 30 s |
| What it answers | `ModeResponse(status, body)`: a status and a JSON body | `ModResponse(status, contentType, body)`, or null for a path it does not have (404 `mode <name> has no such path`) |
| When the handler throws | 500 `{"error":"mode <name> failed: <exception class>"}` | 500 with the same words |
| A clash | Two modes, or a mode and splice, claiming one method and path leave the conflicting mode off, each finding naming the mode and the path (`GET /api/modes is splice's own`, `… is also mode <name>'s`) | A mode served here may not be named `server`, `door`, `health` or a name in `[server] commands`; such a `server_routes = true` is a finding |

The team listener's own refusals (401 without a live key, 404 `no mode named '<name>' serves this server`, 403 for an admins-only mode) are on [Team server mode](team-server-mode.md#mode-routes). The full shapes are in [`docs/specs/server-mode.md`](../specs/server-mode.md#mode-routes).

## Install an external mode

For automatic discovery and replacement, follow the [folder workflow](../../plugin/skills/splice-mods/SKILL.md).

### Pin a release instead

Add a `[[mods.jar]]` entry in `splice.toml` with a unique archive name, exactly one of `path` or `url`, and the trusted SHA-256 of the exact JAR. Replace the example hash with the publisher's trusted 64-digit hex digest. Relative paths start in `[mods].dir`, which defaults to `mods/` beside the configuration.

For agent-assisted authoring of both external JAR modes and TypeScript Mods v2 without a Splice source checkout, Splice bundles the `splice-mods` skill inside its Claude Code plugin (`splice@skills-dir`) in `splice.jar` (`splice plugin show splice-mods` prints it offline; `splice install --all` and `splice plugin install` install the plugin into `~/.claude/skills/splice` and standalone skills into `~/.agents/skills/`, and `splice upgrade` refreshes them automatically).

```toml
[[mods.jar]]
name = "inventory-release"
path = "inventory.jar"
sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

[[mods.jar]]
name = "inventory-download"
url = "https://example.com/inventory-1.2.0.jar"
sha256 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
```

Run `splice check-config`, then `splice restart`. Both instantiate the pinned code with the daemon account's permissions; pinning verifies the bytes, not their safety. Only configure JARs you trust. The archive name identifies the file; use the manifest's mode name in `[modes.<name>]`.

What splice checks before it loads a JAR, each failure a finding named `mods.jar[<n>]` or `mods.jar[<n>].<key>`, all listed at once:

- **The entry.** `name` is required and unique; exactly one of `path` or `url`; `sha256` is 64 hexadecimal digits. A `url` is `http` or `https` with a host, no user name or password in it, and a valid port. `[mods]` takes `dir` alone, and `[[mods.jar]]` takes `name`, `path`, `url` and `sha256` alone.
- **The file.** A local JAR is a regular file inside `[mods].dir` (a relative path may not escape it, and no link may lead out of it), in directories that are not symbolic links and not world-writable. A download follows no redirect, must answer a success status and must finish within 10 s. Either way the archive is at most 32 MiB and its SHA-256 must match the pin (`SHA-256 does not match the configured pin`).
- **The contents.** The JAR lists its mode folders in `splice-modes/index` and carries each mode's `META-INF/services/splice.modes.api.Mode` entry naming a class defined inside the archive itself. A JAR with no modes in its index, a provider class from outside it, or a mode name, server name or tool name another mode already has, is a finding.

At boot, a verified URL JAR is [cached by hash](disk-and-privacy.md#settings-and-statistics) as `~/.splice/state/mod-<sha256>.jar`, and the daemon log says `loaded mod JAR <path> (SHA-256 <pin>)` for each one. It is not auto-updated: to upgrade, change the pin and, if necessary, the URL, then restart. To stop loading the JAR, remove its entry and restart. See the [packaging, path and download requirements](../specs/server-mode.md#external-mode-jars) for details.

A JAR built against an older `:modes-api` that reads a call's `caller` as if it were always set fails on an mcp mode's call that names no caller: the caller has been nullable since 0.7.0.

## Turning a mode on and off

The manifest's `on` and `on_for` are the default; `splice.toml` overrides them per mode:

```toml
[modes.tableapp]
on = true                  # every head and caller; false: none, Desktop included. heads wins for a head it names
heads = { kimi = false }   # per head; each must be a head splice.toml declares
```

For a mode, a head and a caller, in this order:

1. A head outside the manifest's non-empty `[heads] only`, or on its `[heads] off`, and a caller on the manifest's `[callers] off` (`door`, `head` or `desktop`), are never offered the mode; `splice.toml` cannot turn it on.
2. Otherwise `heads.<head>` decides, then `on`.
3. Otherwise the manifest's `on` decides, or, for a caller its `on_for` names, the mode is on.

So with nothing in `splice.toml`, `visual` (whose manifest says `on_for = ["desktop"]`) is on for Claude Desktop's own sessions and for no terminal's; `[modes.visual] on = true` turns it on for every session and `on = false` off for every one, except on a head that `heads` names, which keeps its own setting. `on_for` takes `"desktop"` alone in this version, and a manifest that pairs it with `on = true` or a non-empty `[heads] only` is a finding.

| Key in `[modes.<name>]` | Type | Rule |
| --- | --- | --- |
| `on` | boolean | Unset defers to the manifest |
| `heads` | inline table `{ <provider> = true \| false }` | Each key names a provider `splice.toml` declares, or a head an older file still holds |
| `server_routes` | boolean | Off when unset. On a team server, key holders reach the mode at `/server/mod/<name>/...` |
| `server_admin_only` | boolean | Off when unset. With `server_routes`, only the server's admins reach it |

See [team mode routes](team-server-mode.md#mode-routes) for the last two. An unknown key or a table naming no loaded mode is a finding. A `heads` key names a provider splice.toml declares (or a head an older file still holds), and its entry wins over `on` for that provider's sessions.

| Where | What you can do |
| --- | --- |
| `splice setup` | Lists every built-in mode but the two templates with its state (`on`, `off`, or `on for Claude Desktop`), then asks "Turn on <mode>? <summary>" for each one that is off (`gather` and `tableapp` on a fresh install); a yes writes `on = true`. A mode on for Claude Desktop alone is not asked about; setup says where to have it in every session |
| `splice setup --update` | Offers the modes that are off and restarts a running daemon onto any you turn on |
| Console → Settings → **Splice Mods** | A card showing how many modes are on, which opens a modal of every mode by display name, with a filter, an **Enable all Splice Mods** switch, the modes under **Splice Mods** and the two templates apart under **Starter Templates**. Each card has badges for its kind (**Door Tools**, **MCP Server**, **MCP App**, or **Request Lifecycle** with **Hooks-only**), **External** for a JAR mode and **Starter Template**, its tools and hooks, and its switches. **Enable all** turns every mode that is not a template and not blocked on (`on = true`, clearing per-head overrides) or off (`on = false`, which takes `visual` out of Claude Desktop and `ccd_session` out of every session). The walkthrough is on [Console and sessions](console-and-sessions.md#settings) |
| `splice status` | One plain line per mode, read from the running daemon: `mode  <name>  <on>  <kind>  <tools>`, where `<on>` is `off`, `on`, `on <providers>` (the providers whose sessions get the mode, where that is not all of them), `on for <callers>` (on for Desktop while off for every head) or both of the last two; a mode with no tools prints `hooks: <moments>` in place of its tools. Then `not for <callers>` for the manifest's `[callers] off` and `not served: your MCP server '<server>' has the name` when one of yours keeps the name |
| `GET /api/modes` | `{modes: [...]}` sorted by name, each mode's `name`, `display_name` (the console's name for it: "Claude Desktop Sessions", "Interactive Tables", "Visual Stage", "Context Gatherer", "Door Mod Template", "MCP App Mod Template" for the built-in ones, else the name capitalized), `is_template`, `external` (only on a mode from a `[[mods.jar]]` archive, as `true`), `summary`, `kind`, `server`, `server_taken` (mcp modes only), `prompt`, `lifecycle_only`, `tools` (`name`, `offered_as`, `description`, `_meta`), `resources` (`uri`, `name`, `mimeType`, `_meta`), `hooks` (`moment`, `timeout_s`, `on_failure`, `order`, `worker`: `"in-process"` or `{kind, url}` / `{kind, server, tool}`), `callers_off`, `on_for`, `on` `{value, from}`, `callers` `{door, head, desktop: {on, from}}`, each caller's every-head value, and `heads` `{<head>: {on, from}}`; `from` is `manifest`, `splice.toml`, `head` or `never` |
| `PUT /api/modes/{name}` | Body `{on?, heads?: {<head>: true \| false \| null}}`; `null` clears a key. The next request follows, no restart. Answers the mode's row. 404 unknown mode, 400 bad body (a head the manifest never offers the mode on included), 409 write refused, 503 when `splice.toml` can't be written |

Both routes take the management key or the console key, and answer 503 `this daemon has not loaded its modes` before the daemon has loaded them.

## Door hooks

A mode may act at the door's moments, as Claude Code's hooks do inside Claude Code, whatever harness sends the turn and whatever provider answers it. A hook is declared in the mode's own `mode.toml`, never in `splice.toml`, and is on wherever its mode is on: the same head and caller switches decide. Of the built-in modes only [`gather`](#gather) declares a hook (`session_start`); other hooks come from a mode you build or load as a JAR. A mode can be hooks and nothing else: see [a request-lifecycle-only mode](#a-request-lifecycle-only-mode).

```toml
[hooks]
order = 10                 # among all modes' hooks of one moment; ties by mode name; default 0

[hooks.session_start]
timeout_s = 5              # 1 to 3600; default 30
on_failure = "closed"      # "open" (default): the turn goes on; "closed": it is refused

[hooks.request]
worker = { kind = "http", url = "http://127.0.0.1:9100/hook", auth_env = "HOOK_KEY" }
```

`[hooks]` takes `order` and one table per moment; each moment's table takes `timeout_s`, `on_failure` and `worker`. A worker is `{ kind = "http", url, auth_env? }` or `{ kind = "mcp", server, tool }`; without one, the mode's handler answers in-process. A manifest naming any other moment or key, or a worker key its kind does not take, is a finding.

| Moment | When it fires | `body` it receives | Answers it takes |
| --- | --- | --- | --- |
| `session_start` | A thread's first turn: the first request of the main thread, or of one subagent, that streams and carries tools while its history holds no answer yet. A session first seen mid-conversation never fires it | The whole request as splice is about to send it | `context` (add `text` at the end of the first user message), `model` (run the thread's turns on `model`), `refuse` |
| `request` | Every request of a session, on its way to the provider, after `session_start` | The whole request, with a model a session-start hook chose already set | `rewrite` (`body` replaces the request), `refuse` |
| `before_tool_call` | Before splice runs a tool call it answers itself: a door mode's tool or a capability the model calls | `{tool, input}` | `rewrite` (`body` becomes the input), `refuse` |
| `after_tool_call` | After such a call finishes with a text or error result | `{tool, input, result, is_error}` | `replace` (`text` becomes the result), `refuse` |
| `response` | Each round the provider answers in full, before the client sees it | `{content}`: the reply's content blocks | `rewrite` (`body` with a `content` list of blocks, or a `text`, is sent instead), `refuse` |
| `on_stop` | A round that ends with no tool call, after the `response` hooks | `{content, text}`: the blocks, and their text joined | `continue` (`text` is sent as the person's next message and the model goes on), `replace` (`text` is the reply), `refuse` |

Every moment also takes `pass`. A tool call the client runs (Claude Code's own `Read` or `Bash`, or an mcp mode's tool) is never seen by `before_tool_call` or `after_tool_call`: those run inside the client.

```mermaid
sequenceDiagram
  participant C as Client (Claude Code, Desktop)
  participant D as splice door
  participant H as Mode hooks
  participant P as Provider
  C->>D: first turn
  D->>H: session_start
  H-->>D: context / model / refuse
  D->>H: request
  H-->>D: rewrite / refuse
  D->>P: request
  P-->>D: response
  D->>H: response, then on_stop
  H-->>D: rewrite / replace / continue / refuse
  D-->>C: answer
```

### Which turns fire hooks

Hooks run in each head's request path, so they fire for every surface whose turns reach a head: `claude` on the door (caller `door`), a head's own command such as `claude-astra` (caller `head`), and Claude Desktop's own sessions through the gateway (caller `desktop`). A mode's hooks run for a session only where the mode is on for that head and caller, so a manifest's `[callers] off = ["desktop"]` keeps its hooks out of Desktop. A request that names no session runs no hook.

### Who answers, and the wire

- **In-process.** Without a `worker`, the mode's handler answers. It implements `ModeHooks` (`hook(call)`, `Pass` by default); a handler that does not is treated as passing. The call carries the moment, the session (`id`, `folder`, `head`, `model`, `caller`), the body and the mode's store.
- **HTTP.** `worker.kind = "http"` posts one JSON object, with `Authorization: Bearer <key>` when `auth_env` names a variable that holds one, and reads JSON lines from a 200, exactly as a [capability's worker](#the-workers-wire) does: any `progress` lines, then one `result` whose `text` holds the hook's answer, or one `refusal` with a `reason`, which refuses the turn.
- **MCP.** `worker.kind = "mcp"` calls `tool` on `server`, a server the MCP hub serves in the session's folder, with the same object as its arguments and `{mode, moment, session}` in the call's `_meta`. The tool's text content is the answer.

What an out-of-process worker is posted:

```json
{"moment": "request",
 "session": {"id": "<session id>", "folder": "/home/alice/project", "head": "astra", "model": "astra-large", "caller": "door"},
 "body": {"model": "astra-large", "messages": []}}
```

The answer is a JSON object with an `answer` field, and the field its answer needs:

```json
{"answer": "pass"}
{"answer": "context", "text": "The release branch is frozen."}
{"answer": "model", "model": "astra-small"}
{"answer": "refuse", "reason": "This folder is read-only today."}
{"answer": "rewrite", "body": {"model": "astra-large", "messages": []}}
{"answer": "replace", "text": "…"}
{"answer": "continue", "text": "Now run the tests."}
```

An HTTP worker puts that same JSON in the `text` of its `result` line:

```json
{"type":"result","text":"{\"answer\":\"pass\"}"}
```

`refuse` without a `reason` uses its `text`, else `mode <name> refused the turn`; `model` without `model` uses its `text`.

### Order, chaining and limits

- **Order.** Every mode's hooks of one moment run in `order`, ties by mode name. The first `refuse` ends the run; the answers before it are kept.
- **Chaining.** `before_tool_call` rewrites chain, each hook seeing the input the one before it left, and so do `after_tool_call` replacements and `response` rewrites. Every `request` hook sees the same request and the last `rewrite` wins. The last `session_start` `model` wins, and every `context` is placed in order. At `on_stop`, the first `continue` wins at once and the last `replace` wins otherwise.
- **Buffering.** A session with any `response` or `on_stop` hook has each round held back until those hooks have answered, so a refusal, rewrite or continue leaves nothing early on the client's screen. The client sees the round only then. A session with neither runs no buffering.
- **Continue cap.** `on_stop` can carry one turn on at most 8 times; past that its `continue` is not taken and the turn ends as it stands.
- **Kept.** What a session-start hook adds or chooses is recorded before the turn goes upstream and placed again byte for byte on every later request of the thread, so the prompt cache keeps hitting. A compaction that replaces the first message ends it.
- **What it is not.** A request hook shapes what the provider sees; it cannot run a tool for the harness, which still runs its own tools with its own permissions.

### Time and failure

Each hook has its own time limit, `timeout_s` (30 s by default). A hook that runs out of time, throws, cannot be reached, answers a status other than 200, sends a line that is not JSON or not `progress`, `result` or `refusal`, answers text that is not a JSON answer, or answers for another moment (a `context` at `request`) has failed. With `on_failure = "open"` (the default) the turn goes on as if it had passed, and splice's log says so: `[<head>] mode <name>'s <moment> hook <why>; the turn goes on`. With `on_failure = "closed"` the turn is refused with `mode <name> could not run its <moment> hook: <why>`.

A refused turn ends with splice's own error in the client, before anything more goes upstream: `mode <name> refused this turn: <reason>`. A refusal at `before_tool_call` or `after_tool_call` names the tool instead: `<tool> refused this turn: <reason>`. A refused first turn is not counted as the thread's first, so the next request runs `session_start` again.

## Modes that ship

| Mode (folder) | Console name | Server | Kind | Default | Callers left out | Tools |
| --- | --- | --- | --- | --- | --- | --- |
| `ccdsession` | Claude Desktop Sessions | `ccd_session` | door | **on** | `desktop` | `spawn_task`, `dismiss_task`, `mark_chapter` |
| `gather` | Context Gatherer | `gather` (from its name; nothing is served) | door, request-lifecycle only | off | none | none: one `session_start` hook |
| `tableapp` | Interactive Tables | `tableapp` | mcp | off | none | `render_table` (page `ui://tableapp/table`) |
| `template` | Door Mod Template | `template` | door | off | `desktop` | `say_back` |
| `templateapp` | MCP App Mod Template | `templateapp` | mcp | off | none | `show_note` (page `ui://templateapp/note`) |
| `visual` | Visual Stage | `visual` | mcp | **on** for `desktop` | none | `read_me`, `show_widget`, `html_render`, `feed` (page `ui://visual/reply.html`) |

Only `gather` declares a hook. None of them declares a team-server route.

### Starter templates

`template` and `templateapp` are working examples to copy, not features; `splice setup` does not offer them. `template` is a door mode whose `say_back` tool answers with the `text` it is given, keeps each text in the session's store, and serves `GET /api/template/said?session=<id>` (`{session, said}`; 400 without `session`). `templateapp` is an mcp mode whose `show_note` tool names the page `ui://templateapp/note`. To start a mode of your own, copy one to `modes/<name>`, rename every `template` / `Template` (or `templateapp` / `TemplateApp`) in the manifest, package and class, write your tools, then run `./gradlew :modes-<name>:test`. See [`modes/README.md`](../../modes/README.md#adding-a-mode).

### `ccd_session`: suggested tasks and chapters

On by default for door and head sessions, not for Claude Desktop's own sessions. The model can:

- queue an out-of-scope follow-up as a suggested task (`mcp__ccd_session__spawn_task`) without interrupting its work,
- withdraw one that is no longer relevant (`dismiss_task`),
- mark a chapter boundary when the session shifts into a new phase (`mark_chapter`).

The console's Sessions page shows the open session's suggested tasks as cards you can run in that session or dismiss, and shows its chapters in its rail. See [Suggested tasks and chapters](console-and-sessions.md#suggested-tasks-and-chapters).

The store keeps the last 100 finished tasks and 100 chapters of a session, and the 1,000 sessions written to last.

| Route (management key) | What it does |
| --- | --- |
| `GET /api/suggested-tasks` | `{tasks}`; `?session=<id>` narrows to one session |
| `POST /api/suggested-tasks/{task_id}/claim` | Claim one (body such as `{"surface": "console"}`; `unknown` when absent). Answers `{task, claim_id}`; 409 `in_flight` or `not_pending`, 404 `not_found`, 400 `invalid_task_id`. A claim nothing resolves within 60 seconds lapses, and the task is pending again |
| `POST /api/suggested-tasks/{task_id}/resolve` | Record its `outcome`: `started` (with `session_id`), `here`, `dismissed` or `released` (with the `claim_id` the claim answered). Answers `{task}`; 400 `body_required` without a body; 409 `claim_not_held` for a `released` that names no claim or one the task is no longer held under, which leaves the task with its holder until that claim is resolved or lapses |
| `GET /api/chapters` | `{chapters}`; `?session=<id>` narrows to one session |

To turn it off (the table key is the folder name, not the server name):

```toml
[modes.ccdsession]
on = false
```

### `gather`

The Context Gatherer: a [request-lifecycle-only](#a-request-lifecycle-only-mode) door mode, **off by default**, that hands each new thread a short orientation to its folder without calling a model. It has no tools, no pages and no `prompt.md`. Its manifest, whole:

```text
name = "gather"
summary = "Gathers compact project context from the workspace on a session's first turn (request lifecycle only, no UI or tools)."
handler = "splice.modes.gather.GatherMode"
kind = "door"
tools = []
on = false

[hooks]
order = 10

[hooks.session_start]
timeout_s = 5
on_failure = "open"
```

**Turning it on.** Write `on = true` in `splice.toml`, or `heads = { <head> = true }` for chosen heads only; switch it in the console (Settings → **Splice Mods** → **Context Gatherer**), answer yes when `splice setup` asks "Turn on gather?", or send `PUT /api/modes/gather` with `{"on": true}`. It leaves no caller out, so where it is on it runs for `claude` on the door, a head's own command and Claude Desktop's own sessions alike.

```toml
[modes.gather]
on = true
```

**When it runs.** One hook, `session_start`, so it acts once per thread: on the main thread's first turn and on each subagent's first turn, never on a later turn and never on a session first seen mid-conversation (see [door hooks](#door-hooks) for exactly which request that is). It adds nothing and lets the turn go on when:

- the session has no folder, or its folder is not an existing directory on this machine (a session relayed from another machine): nothing is recorded;
- the scan finds nothing to say (no git information, no top-level entries, no manifests and no docs): it records `outcome: "pass"`;
- it runs past its 5 s `timeout_s` or fails: `on_failure = "open"`, so the turn goes on and splice's log says `mode gather's session_start hook <why>; the turn goes on`.

**What it reads.** Only inside the session's folder, resolved to its real path: any entry whose real path lies outside the folder, such as a symbolic link out of it, is skipped. A link inside the folder is judged by the names of what it points to as well as by its own, so one that leads to a file or directory left out below is left out too.

| What | How much |
| --- | --- |
| Top-level layout | The names of up to 30 entries in the folder itself, directories first (with a trailing `/`), then by name |
| Git | When `.git` is a directory in the folder, or a `.git` file whose `gitdir:` line names a directory (a worktree, whose git directory may lie outside the folder): `HEAD`, the ref it names (directly, through `commondir`, or in the first 256 KiB of `packed-refs`), each of the others read at most 8 KiB, for the branch and the commit's first 12 hex digits. Then `git -C <folder> status --porcelain=v1 --untracked-files=normal` with `GIT_OPTIONAL_LOCKS=0` and `GIT_TERMINAL_PROMPT=0`, for `clean` or `dirty (<n> changed, <m> untracked)`; a status that takes longer than 800 ms is stopped and left out; a line naming a file that looks secret is not counted. The mode never reads `.git/config` itself, but the `git` it runs is yours and honours the repository's configuration as any `git status` does |
| Build manifests, top level only | `package.json` (its `name` and up to 8 script names), `settings.gradle.kts` / `settings.gradle` (how many modules it includes, where each is written out), `build.gradle.kts`, `build.gradle`, `Cargo.toml` and `pyproject.toml` (the first `name = "…"`), `go.mod` (its `module`), `pom.xml`, `Makefile` (up to 8 target names); one it cannot summarize is listed as `present` |
| Docs, top level only | Up to 8 `# ` and `## ` headings each from `AGENTS.md`, `CLAUDE.md`, `README.md` and `CONTRIBUTING.md` |
| File paths | A walk of the folder to three directories below it, by name, that stops at 1,500 files or 1.5 s, keeping relative paths, never contents. Up to 12 paths whose names contain a word of the first user message are kept (words of 3 or more characters, common words such as `the`, `file` or `code` dropped, the first 24 distinct); a word in the file's own name counts three times one in a directory name |

Each manifest or doc is read from its first 16 KiB, and one with a NUL byte in its first 512 bytes is taken as binary and skipped; every line it quotes is cut to 120 characters. The walk does not enter `.git`, `node_modules`, `.gradle`, `build`, `dist`, `target`, `out`, `.venv`, `venv`, `__pycache__`, `.idea`, `.vscode`, `.next`, `.nuxt`, `.cache`, `vendor`, `.terraform`, `.direnv`, `.aws`, `.ssh`, `.gnupg`, `.hg`, `.svn` or any directory whose name starts with `.env`, and does not list binary files (images, archives, fonts, media, `.jar`, `.class`, `.wasm`, libraries and executables, `.lock`).

**What it never reads or lists.** Any file or directory whose name, ignoring case, is `.env` or starts with `.env`, is `.npmrc`, `.pypirc`, `.netrc`, `.htpasswd`, `shadow`, `passwd`, `id_rsa`, `id_ed25519`, `id_ecdsa` or `id_dsa`, ends in `.pem`, `.key`, `.p12`, `.pfx`, `.jks`, `.keystore`, `.crt`, `.der`, `.kdbx`, `.sqlite`, `.db` or `.env`, or contains `secret`, `credential`, `token`, `private_key` or `privatekey`. Beyond the manifests, docs and git files above, it opens no file's contents.

**What it adds.** One block of text at the end of the thread's first user message, at most 6 KiB (6,144 bytes of UTF-8); a longer one is cut at a line and ends `[... truncated to fit budget]`. Splice records it and places the same bytes on every later request of the thread, so the prompt cache keeps hitting; it is not gathered again when the folder changes, and a compaction that replaces the first message drops it for good. It reads like this:

```text
[Workspace context gathered by splice gather mode]
Project: my-service
Git: branch main (0123456789ab), dirty (2 changed, 1 untracked)

Top-level layout:
- cmd/
- README.md
- go.mod

Project manifests:
- go.mod: module=example.com/my-service

Repository docs:
- README.md: # my-service | ## Build | ## Test

Prompt-matched files:
- cmd/server/MainHandler.go
```

**What it records.** Each run that had a folder writes a summary to the mode's store, `~/.splice/state/modes/gather/<session>.json` and `~/.splice/state/modes/gather/_latest.json` (owner-only; an id that does not start with a letter or a digit is kept as `session-<session>.json`): `session`, `project` (the folder's name), `brief_bytes`, `files_scanned`, `matched_files`, `manifests_found` and `docs_found` (file names), `elapsed_ms` and `outcome` (`added` or `pass`). The brief's text and file contents are never recorded.

| Route (management key or console key) | What it answers |
| --- | --- |
| `GET /api/modes/gather/last` | The last record of any session, or `{"last": null}` before any |
| `GET /api/modes/gather/last?session=<id>` | That session's record, or 404 `{"error": "no gather record for session <id>"}` |

The route is served whether the mode is on or off.

**Privacy.** The scan runs inside the daemon and reaches no network. What it gathers goes to the provider answering the session, as part of your first message: the folder's name, top-level entry names, branch, commit prefix and dirty counts, package and module names, script and target names, doc headings and matched file paths. Leave it off, or off for a head (`heads = { <head> = false }`), where those should not leave the machine.

**`gather` and the Context Getter.** They are two separate mechanisms with similar names. `gather` is this mode: a fixed scan in at most 5 s with no model call, file names and headings only. The [Context Getter](#the-context-getter) is a capability (`[capabilities.context-getter]`): it runs a Claude Code session in print mode on the head's fast model for up to 180 s, which reads files and reports the ones that matter with line ranges, entry points and how to build and test. Each has its own switch, and turning one on does not turn on the other.

### `tableapp`

An mcp mode, off by default. `render_table` turns a Markdown pipe table into a sortable table page beside the conversation in clients that draw MCP Apps, and returns a clean plain-text table otherwise. Turn it on with `[modes.tableapp] on = true`.

### `visual`

An mcp mode that lets the model draw in the conversation, as its reply or in the middle of it. On by default for Claude Desktop's own sessions, which draw MCP Apps; not offered to a terminal's, which draw nothing. `[modes.visual] on = true` turns it on for every session (for a machine whose app draws from a session's transcript), and `on = false` turns it off everywhere, Desktop included.

- `read_me` gives the guidance on call, so it costs nothing until the model asks: when a visual beats text and when it does not, the rules every visual keeps (the host's theme variables, no network, a fluid width), and one module per kind of visual: `chart`, `comparison`, `diagram`, `diff`, `explainer`, `tool`, `page`, and `live` for a card that updates itself. `modules` picks some; without it, every module but `live` comes back. The mode's `prompt.md` is one line that names the tools and says to call `read_me` first.
- `show_widget` takes `title`, optional `loading_messages`, and `widget_code`, an HTML or SVG fragment of at most 256 KiB.
- `html_render` takes `title`, `html`, a whole document of at most 256 KiB, and optional `height` (1 to 10000 CSS pixels). The mode keeps the page, and its answer names it as `vp_` and twelve hex digits. It takes the page as `html` only: a call naming `path` is refused, because the daemon may serve other machines and an mcp mode's call carries neither the session's folder nor who is calling, so a file read on the model's word could not be held to what that caller may read.
- Both drawing tools name one view, `ui://visual/reply.html`, so every host that draws MCP Apps draws them the same way. The view loads nothing from any origin and its `_meta.ui.csp` allows none, so a visual's own code reaches no network either. Both declare `_meta.ui.visibility = ["model"]`, so a host that follows MCP Apps refuses a drawn visual's own call of them; the mode cannot tell such a call from the model's when a host passes it on. A client that does not draw MCP Apps shows the tool's answer, which says what was drawn and asks the model to say it in words.
- `feed` writes or reads a feed: a small named JSON value that a card the model drew keeps itself up to date from, with no model turn and no network. `name` starts with a letter or digit and goes on with letters, digits, `-` or `_`, 40 characters at most. `data` writes it: any JSON value but `null`, strict JSON (a bare word, a leading zero, `+1` or `NaN` is refused), at most 64 KiB of compact JSON; a refusal says why and leaves the old value. Leaving `data` out reads it, answering `{ name, found, updated, data }` with the time it was written; a feed nobody wrote answers `{ name, found: false }`, never an error. At most 64 feeds are held, and a 65th drops the one written longest ago. A feed is held as its compact JSON text, never as a parsed tree, so 64 full feeds hold 4 MiB of values. A script writes a feed from a shell with `splice feed <name>`, which reads one JSON value from standard input, or with `splice feed <name> --follow`, which stays open and writes each line it is given as one value until its input ends (one process for a feed written again and again, where one call per write starts a program each time). It reads the management key from the state folder itself and asks the daemon's control port with it, so the script never holds a key. A card reads its feed with `watchFeed(name, onData, everyMs)` (every `everyMs`, never under a second; `onData(data, updated)` runs each time the feed was written since it last ran, a new value or the same one again, so a card can show how old its data is) and `readFeed(name)`, which the view gives it and which ask the app that frames the card to call `feed` on this server. An app that does not pass a card's calls on leaves the card as drawn, so the model is told to draw a card's first state from data inside it (`read_me` module `live`, which a bare `read_me` leaves out). `feed` carries no `visibility` mark: the card has to call it, and Claude Desktop passes a card's call on even for a tool marked for the model only. Feeds live in the daemon's memory, so a restart empties them, and every caller of the mode on this machine shares one set. A team server gives its key holders no route to them: the mode serves nothing under `/server/mod/visual/...` (`server_routes` reaches only a mode's own `serve`).
- Kept pages survive a restart and have no expiry by age: at most 200 pages, the 201st taking the oldest's place. See [Disk and privacy](disk-and-privacy.md).

Each route takes the operator's bearer, as every `/api/` route does: the management key, or the console key the console holds in its place.

| Route | What it answers |
| --- | --- |
| `GET /api/visual/view?uri=<ui://…>` | `{ html, meta }`: a view the mode declares, as `resources/read` gives it, `meta` its `_meta`; 404 for a view it does not have |
| `GET /api/visual/pages/<vp_…>` | `{ html, title, height }`, `height` only when the call gave one; 404 for a page it does not keep |
| `GET /api/visual/feeds/<name>` | `{ name, found, updated, data }`, what the `feed` tool reads, for an app that is not an MCP host to serve its own frame; a feed that is not held answers 200 `{ name, found: false }`, as the tool does; 400 for a name that is not one |
| `PUT /api/visual/feeds/<name>` | The body is the feed's value, as strict UTF-8 JSON; unpaired surrogate escapes are refused. Answers `{ said, name, updated, bytes }`. What `splice feed <name>` calls. 400 for a bad name, an empty body, `null` or a body that is not strict JSON (the old value stays); 413 past 64 KiB; each with `{ error }` saying why |

## TypeScript mods

A TypeScript mod (Mods v2) is a folder you install with `splice mod install`. Splice runs each enabled mod in its own [Bun](https://bun.sh) process, starts it, watches it, restarts it when it exits, and tells it about sessions and turns. A mod **observes turns only**: splice hands it each turn event and goes on, a turn never waits for a mod, and a turn handler's return value or a changed event passed to `next()` changes nothing. A mod can also answer for what it adds: its own tools, views, rows, pages and commands. The whole contract, with every event's fields and worked JSON, is in [`mods/README.md`](../../mods/README.md); its types are [`mods/contract/index.ts`](../../mods/contract/index.ts), and [`mods/example/`](../../mods/example/) is a complete mod, `reviews`.

```text
<mod>/
  .splice-mod/mod.json      the manifest: name, version, description, and optional author, surfaces, capabilities, tools, views, pages, commands
  hooks/hooks.json          { "modules": ["./register.ts"] }
  hooks/register.ts         export const register: Register = on => { ... }
  tools/<name>.json, .md    optional: a tool's input schema and description (and <name>.meta.json for its _meta)
```

`name` is `[a-z][a-z0-9]*`, at most 40 characters; `version` is a semantic version. `capabilities` (`watch-sessions`, `watch-turns`, `change-launch`, `change-requests`, `answer-tools`, `add-rows`, `draw-ui`, `run-commands`, `serve-http`, `read-bodies`, `splice-tools`, `use-secrets`) is shown to you at install, and installing is your yes to it. A mod that uses something beyond it still runs, without that one thing: splice says what is missing in the install output, `splice mod list`, `splice doctor` and the console, with the command that grants it. A mod that ran before splice had this wall keeps everything it had. [mods/README.md](../../mods/README.md#the-capability-wall) says what needs which capability.

`mod.json` may also set limits for each event (`hooks`), settings for each tool (an object in `tools`) and the settings an administrator fills (`config`). splice checks them at install and lists them in the console and `GET /api/mods`. It does not act on them yet, and says so when such a mod loads. [mods/README.md](../../mods/README.md#tool-hook-and-config-settings) has every field.

### Install and manage a mod

Bun is required and does not ship with splice; mods run on Linux and macOS. `splice mod` talks to the running daemon with the management key.

| Command | What it does |
| --- | --- |
| `splice mod install <folder-or-tarball>` | Checks `mod.json` and `hooks/hooks.json`, copies the files into splice's state, records the SHA-256 of every file, enables the mod and starts it. A tarball is a `tar` or `tar.gz` (read by its bytes, whatever its name), unpacked without following links. A mod installed under that name already is replaced |
| `splice mod install <folder> --link` | Records the folder by its path instead of copying it, so the edits you make there run at its next start. A linked mod is not hash-checked |
| `splice mod list` | One line per installed mod: version, enabled or disabled, its state and why, the last handler error, dropped events, and the Bun version; then its load notices. After the mods, one line for each mode and each capability of splice.toml; under every entry, how it runs and where it is declared |
| `splice mod enable <name>` | Starts it again. A copied mod whose files changed since install is refused, naming the files |
| `splice mod enable <name> --accept` | Accepts the files as they are now: re-reads `mod.json`, records new hashes and starts the mod |
| `splice mod enable <name> --grant <capability>` | Grants the mod a capability it uses and did not declare; repeat `--grant` for several. A running mod has it at once, without a restart |
| `splice mod disable <name>` | Stops the mod's process. It stays installed |
| `splice mod remove <name>` | Stops the mod and deletes its installed copy (a linked mod's folder is left alone). Its store and log stay on disk, and the command prints their paths and a `trash` command to delete them |

At install splice looks for Bun in `SPLICE_BUN`, then on `PATH`, and records the path it found. At each start it uses the recorded path if it is still an executable, then `SPLICE_BUN`, then `PATH`, then `~/.bun/bin/bun`. To point splice at one Bun: `SPLICE_BUN=/path/to/bun splice mod install <folder-or-tarball>`.

`install` prints what it did, the capabilities the mod declares, `Mods run as you, not in a sandbox. Only TypeScript mods run for now.`, every part of the mod this version does not serve (a `launch.prepare` or `http.request` handler), and then one of: `It will hear turns from now on, including in sessions already running. No session.start is replayed; new sessions announce their start.`, `Still loading. See splice mod list for its state.`, or `It is not running: <why>`. A `splice mod list` line reads:

```text
reviews 0.1.0: enabled; running; dropped events: 0; Bun 1.3.1
```

Load notices, when a mod has any, follow on indented lines.

The state is `starting`, `running`, `restarting`, `stuck` (events are waiting and the mod has taken none in 30 s; it is left running), `failed` or `disabled`.

| Exit code | Meaning |
| --- | --- |
| 0 | Done |
| 1 | The daemon refused (the reason is printed as `splice mod: <reason> (<status>)`), or the management key could not be read |
| 2 | Usage error: `usage: splice mod install <folder\|tarball> [--link] \| list \| remove <name> \| enable <name> [--accept] \| disable <name>` |
| 3 | No daemon answered: `splice mod: the daemon is not answering on :<port>. Is it running? (splice status)` |
| 5 | The daemon answered 502 or 503, such as `this daemon has not loaded its mods` |

The same catalog is `GET /api/mods` (and `GET /api/mods/<name>`) on the management API, readable with the management key or the console key; it lists every installed mod, disabled and failed ones included, without running mod code. After the mods it lists every other extension this Splice has: the modes it carries, as `GET /api/modes` rows; the archives of the projects it serves now; and the capabilities of splice.toml. Every entry says what it is, how it runs and where it is declared (`id`, `extension` (`mod`, `mode` or `capability`), `runtime` (`ts`, `builtin`, `jar`, `http` or `mcp`), `runs` and `declared` (`where`, `text`, and `path`, `table` and `project` where it has them)), and `GET /api/mods/<name>` answers for a TypeScript mod only. `POST /api/mods`, `PUT /api/mods/<name>` and `DELETE /api/mods/<name>`, which `splice mod` uses, take the management key alone and refuse with 400 for a bad folder or manifest, 404 for a mod that is not installed and 409 for files that changed since install. On a team server, only the machine's operator can install or switch a mod; a personal team key reaches none of these routes. The Splice Mods window lists mods below the modes and says how each is switched, without switching them; Console Sessions shows the rows they add.

### What a mod is told

Served events: `mod.start`, `mod.stop`, `session.start` (with `seenBefore`), `session.end`, `turn.start`, `request.send`, `stream.event`, `tool.call` (with its `{ server?, tool? }` filter), `response.receive` and `turn.complete`. The handle `$` serves `$.store`, `$.clock`, `$.log`, `$.sessions.list()`, `$.sessions.invalidate()` and `$.ui.respond()`. A turn handler is told metadata only: ids, the folder, model names, counts, sizes, timings, token totals, outcomes, tool names and the session's labels, never a request or response body, stream text, a model's tool arguments or a credential. The one exception is a call to the mod's own tools: its handler receives that call's arguments. A mod installed while sessions run hears their turns from then on; no `session.start` is replayed for a session that began before it.

### What a mod adds, and who sees it

A mod's `tools/` files become one standard MCP server per mod at `/mcp/<name>`: `tools/list` and `tools/call` for tools, `resources/list` and `resources/read` for its declared `ui://` views, served as `text/html;profile=mcp-app`. A view is static HTML from the manifest or answered by the mod's `ui.render` handler. A tool marked `_meta.ui.visibility: ["app"]` is available to Console row buttons but not to the model's `tools/list` or `tools/call`. A sandboxed view gets no Console credentials. A mod's rows come from its `sessions.list` handler; `$.sessions.invalidate()` tells readers to ask again.

| Reader | What it gets |
| --- | --- |
| A plain MCP client, such as a Claude Code session | The mod's tools as `mcp__<mod>__<tool>`, for sessions started after the mod's tools exist (a running session keeps the list it started with). A tool that names a view returns the model's words; the client draws no UI |
| A third-party MCP Apps host you connect yourself | The same server. The host reads a view with `resources/read`, draws it sandboxed, and its own consent flow decides what the view may call. Splice does not render mod views in Claude Desktop for you |
| The console | Console Sessions draws each mod row from `GET /api/sessions?kind=all` under its parent session, with status, progress, what it needs from you, labels and up to four buttons. The button on a parent row folds its children away; a folded parent says how many of them wait for you or failed, and stays folded until you open it or reload the page. A button calls the named tool on that mod's server, after asking you when the row says `confirm` and with the entered text when it has an `input` |
| Anything using plain `GET /api/sessions` | Nothing changes. Plain sessions look as they did, and only `?kind=all` carries mod rows |

Nothing a mod declares (rows, `surfaces`, `capabilities`, visibility or a mime type) makes the mod trustworthy; the mod's code runs as you.

Two environment variables, read where you start a session:

- `SPLICE_LABEL_<KEY>=<value>` arrives as `labels.<key>` (lowercased) on that session's events and rows. A key is 1 to 32 characters of `A–Z`, `0–9` and `_` starting with a letter, a value up to 256 bytes with no control characters, at most 16 labels; one that breaks a rule is left out and the launch says why.
- `SPLICE_MODS_OFF=1` hides the session from every mod; a comma-separated list hides it from those mods. A name that is not an installed mod is still honoured, and the launch warns `SPLICE_MODS_OFF names a mod that is not installed: <name>`.

### When a mod is refused or fails

- **At install.** A folder that is not a mod, a manifest that breaks a rule, a module listed in `hooks/hooks.json` that is missing or outside `hooks/`, a link, or more than 20,000 files or 200 MiB is refused; `splice mod` prints every fault and exits 1.
- **What this version does not serve.** Registering `http.request` or `launch.prepare` is refused in words when the mod loads (`Mod <name>: http.request is not served yet.`), while the mod's other handlers run; so is changing a turn, which a turn handler cannot do, and `Register<"full">` is not served (use `Register` or `Register<"serve">`). The refusals appear in the install output, in `splice mod list`, in the mod's log and in `mod.start`'s `refused`.
- **Imports.** A module that imports a file outside the mod's own folder (an absolute or `../` path, a link, a `tsconfig.json` alias, a `node_modules` above the mod, a `file:` URL) fails the load: `Mod <name>: <file> imports <specifier>, which is outside the mod's folder.`
- **At start.** No Bun: the mod is `failed` with `Bun not found`, and the install output says to install Bun and run `splice mod enable <name>`. A Bun launcher that adds environment variables back fails it with `This Bun launcher adds environment variables. Set SPLICE_BUN to the Bun binary.` Modules that have not finished `register` in 30 s fail it with `did not finish loading in 30 s`.
- **While running.** A handler still running after 5 s is abandoned for that event (`mod.stop` gets 2 s). Events wait in a queue of 2,048, where stream, request and response events may take 1,536 places; past that the newest is dropped and counted under `dropped events`. A mod that exits is restarted after 1 s, 5 s, then 25 s, and a fourth exit within 10 minutes marks it `failed` (`exited 4 times in 10 minutes`) until you enable it again.

A mod's store holds JSON values of at most 64 KiB, 16 MiB in all; its log takes at most 200 lines and 256 KiB a second and rotates at 8 MiB.

### A mod is not sandboxed

A mod runs as you. It can read any file you can, the management key and your sign-ins included, start programs and reach the network. Splice keeps its own keys out of a mod's events, environment and handle, and checks a copied mod's files against their hashes at each start, but neither stops what the code itself does. Install a mod only when you would run its code yourself. A mode JAR is no different: it runs inside the daemon with the daemon's permissions. See [Disk and privacy: Mods](disk-and-privacy.md#mods) for what a mod is shown, what it can reach, and every file it leaves.

## Capabilities

A capability is work splice runs for a session before its first turn goes upstream: a policy check, a reviewer, a helper that gathers context. Its worker is an HTTP service you write, a tool of an MCP server, or the Context Getter that ships with splice. What it returns goes into the session's first user message. Each one is its own table in `splice.toml`:

```toml
[capabilities.policy]
heads = ["claude"]                 # the heads it is on for; absent or empty, it is declared and off
call = "rule"                      # splice calls it, by the rule in `when`
when = { turn = "first", thread = "main", mode = "interactive" }
place = "first-user-message"       # or "none" for one that only lets a turn pass or refuses it
may = "add"                        # "add", "refuse" or "add-or-refuse"
message = "Checking the request"   # what the held turn says while it starts
color = "cyan"
timeout_s = 60                     # 1 to 3600
on_failure = "open"                # "open": the turn goes on as today; "closed": the turn is refused
send = ["first_user_message", "folder", "model"]   # also "head"; the worker gets nothing else
worker = { kind = "http", url = "http://127.0.0.1:9000/check", auth_env = "POLICY_WORKER_KEY" }
```

| Key | Default | Rule |
| --- | --- | --- |
| `heads` | empty: declared and off | Each must be a head `splice.toml` declares |
| `call` | `rule` | `rule`, `agent` or `both` ([the model can call it](#the-model-can-call-a-capability)) |
| `place` | `first-user-message` | `none` carries no text, so it needs `may = "refuse"` |
| `may` | `add` | A worker's refusal ends the turn only from `refuse` or `add-or-refuse`; from `add` it is a failure (`it refused the turn, which it may not`) that `on_failure` decides |
| `message` | the Context Getter's own, else the capability's name | What the held turn says as the work starts |
| `color` | `cyan` | `black`, `red`, `green`, `yellow`, `blue`, `magenta`, `cyan`, `white` or `gray` |
| `timeout_s` | 60 (180 for the Context Getter) | A whole number of seconds, 1 to 3600 |
| `on_failure` | `open` | `open` or `closed` |
| `send` | none | `first_user_message`, `folder`, `model`, `head` |
| `worker` | required | `{ kind = "http", url, auth_env? }`, `{ kind = "mcp", server, tool }` or `{ kind = "builtin", name = "context-getter", model? }` |

A capability's name is lowercase letters, digits and `-`.

| `when` key | Values | Default |
| --- | --- | --- |
| `turn` | `"first"`, `"any"` | `"first"` |
| `thread` | `"main"`, `"subagent"`, `"any"` | `"main"` |
| `mode` | `"interactive"`, `"print"`, `"any"` | `"interactive"` |
| `models` | Model ids it runs for (a non-empty list) | Every model |

`mode` reads Claude Code's user agent: `interactive` is a session in a terminal (`cli`), `print` a `claude -p` run (`sdk-cli`). A capability with `turn = "any"` runs on every turn, and since only a first turn places text, it must say `place = "none"`.

splice never calls a capability for a request that names no session, for a side request without tools, for Claude Code's auto-mode review, for a turn holding a local model server's slot of its own, for the Context Getter's own requests, or for a session first seen mid-conversation. Where two capabilities match a request, they run one at a time, in the order `splice.toml` declares them, and the first refusal stops the rest. Every refusal and failure is said in splice's log with the session's id, such as `[<head>] capability <name> failed: <why>; the turn goes on without it (session <id>)`.

### The worker's wire

While a capability works, the turn is held: Claude Code shows a live turn, and nothing goes to the provider until the work is done. splice posts the worker one JSON object, with `Content-Type: application/json`, `Accept: application/x-ndjson`, and `Authorization: Bearer <key>` when `auth_env` names a variable holding its key (read the way a provider's key is: the environment, a key file, splice's key store), and never a session's or a provider's credentials:

```json
{"capability": "policy", "session": "<session id>", "turn": "<turn id>",
 "fields": {"first_user_message": "…", "folder": "/home/alice/project", "model": "astra-large"}}
```

The worker answers 200 with JSON lines: any number of `{"type": "progress", "message": "…"}`, then one `{"type": "result", "text": "…"}` or one `{"type": "refusal", "reason": "…"}`. splice stops reading at that line.

| Outcome | What happens |
| --- | --- |
| `result` | Its text is added as a block of its own at the end of the session's first user message, after your words. The same bytes ride on every later request, so the prompt cache keeps hitting; the worker is not asked again. An empty text, or a `place = "none"` capability's result, lets the turn pass with nothing placed |
| `refusal` | Ends the turn with `<capability> refused this turn: <reason>`, from a capability whose `may` allows it |
| Worker fails or passes `timeout_s` | `on_failure = "open"`: the turn goes on as today. `"closed"`: it is refused with `<capability> could not finish its work (<why>), so the turn was not sent` |

A failure is any of: the URL cannot be reached, `auth_env` holds no key, a status other than 200, a line that is not JSON or not one of the three types, a body that ends with no result, or the time limit.

### The status line while a turn is held

The session's status line leads with what the capability is doing, in its `color`, and how long ago it said so: `Checking the request · 4s ago`, then the model's name. The capability's `message` comes first; each progress line the worker sends takes its place, its age starting again. A message that keeps changing reads as working; one whose age keeps growing reads as stuck. With two turns of the session held (a subagent's beside the main thread's), the line adds `· 2 turns`. A turn waiting on a usage limit says so in the same place. When no turn is held the line is as it always is, and no other session's line changes.

### Checking, listing, switching off

- A declaration splice cannot read stops the daemon from starting, with every finding listed at once and none quoting a value that could be a secret. `splice check-config` runs the same check.
- `splice status` lists each declared capability on its own line, `capability  <name>  on <heads>` (or `off` when none), and its worker: `http <url>`, `mcp <server>/<tool>` or `builtin <name>`.
- With none declared, splice says nothing of capabilities and sends every request as it does today.
- Switching a capability off stops new calls; a session that already carries its text keeps it.
- What each thread's capabilities placed is kept under `~/.splice/state/heads/<head>/capabilities/`, so a restart places the same bytes again. A thread no request has used for thirty days loses what was placed, and is not called for again.

### The model can call a capability

With `call = "agent"` (or `"both"`) and a `tool = { name, description, input }` table, a capability is offered as a tool after Claude Code's own, on a head that passes Anthropic's Messages through; naming any other head is a finding. `name` is 1 to 64 letters, digits, `_` and `-`; `input` is the tool's JSON schema as a table. A capability only the model calls names no `place` and no `when.turn`: its result goes into the tool's result, and the model may call it on any turn it is offered.

```toml
[capabilities.advisor]
heads = ["claude"]
call = "agent"
tool = { name = "ask_advisor", description = "Ask the project's advisor a question about this codebase", input = { type = "object", properties = { question = { type = "string" } }, required = ["question"] } }
send = ["folder"]
worker = { kind = "http", url = "http://127.0.0.1:9000/advise" }
```

Claude Code never sees that call: splice holds the turn, asks the worker with the call's input (as `fields.input`, beside the fields `send` names), gives the model the worker's text as the call's result, and streams the answer on as the rest of the same message. A failure with `on_failure = "open"` tells the model the capability failed and why; with `"closed"`, or a refusal from a capability that may refuse, the turn is refused. splice keeps each call and puts it back on the session's later requests, so the provider sees the conversation it produced. [Door hooks](#door-hooks) at `before_tool_call` and `after_tool_call` see these calls.

During a rolling restart, the retiring daemon lets model tool calls already in progress finish within the handover deadline. New turns go to the next daemon. If the deadline expires, check the tool's status before trying again: a missing reply does not mean a change failed. Splice does not repeat the call.

### An MCP tool as the worker

`worker = { kind = "mcp", server = "<server>", tool = "<tool>" }` calls a tool of an MCP server the hub runs, with the fields `send` names (and `input`, for a call the model made) as its arguments and `{capability, session, turn}` in the call's `_meta`. splice finds the server the way the hub would for the session's folder: a server with a command is started in that folder for the call and stopped when it ends, and one at a URL is spoken to where it is. The server's progress notifications are the held turn's messages, and its text content is the result. The call fails when the session's folder cannot be found, when the hub has no server of that name for the folder, or when the server's entry names an environment variable (`${NAME}`), which splice does not fill in. See [MCP hub and sync](mcp-hub-and-sync.md).

### The Context Getter

One capability ships with splice, off until you switch it on for a head. It is not the [`gather`](#gather) mode (shown in the console as "Context Gatherer"): that one is a mode with a fixed, model-free scan of names and headings, switched under `[modes.gather]`; this one is a capability that has a model explore the folder, switched by its `heads` list. The Context Getter gathers what another agent needs to start on the session's first message (the files that matter, with paths and line ranges, the entry points, how the project builds and runs its tests, and what its instructions say) and places it in that message. It changes nothing and does not do the task:

```toml
[capabilities.context-getter]
heads = ["claude"]
worker = { kind = "builtin", name = "context-getter" }   # model = "<id>" picks its model
```

It runs a Claude Code session in print mode (`claude -p --output-format stream-json`), in the session's folder, started the way splice starts any session on that head (its login, the MCP hub's tools, your settings), on the head's fast model at that model's own effort: splice removes `CLAUDE_CODE_EFFORT_LEVEL` and `MAX_THINKING_TOKENS` from its environment. For a session on the door it runs on the door and names the head that holds the waiting turn, so every request of the gather goes to the same head. Its requests carry `x-splice-gathers-for: <session id>`, and such a request never calls a capability itself.

The held turn says `Exploring files with <model>` and then each step it takes. It stops at 180 s unless `timeout_s` says otherwise; when it stops early or fails, the turn says `Exploring stopped, continuing without it` and goes on without it (unless `on_failure = "closed"`). It is not started, and the log says why, when the session's folder cannot be found (a session relayed from another machine has none here), when splice cannot start a session on the head, or when the head has no login that can serve its fast model.

The full design is [`docs/specs/harness.md`](../specs/harness.md); every key is in the [Configuration Reference](configuration-reference.md#modes-and-capabilities).

## Code mode for ChatGPT

Code mode lets a ChatGPT model write one script that makes many tool calls, which splice runs itself. It is **on by default** for Claudex-compatible providers (`auth.kind = "chatgpt-oauth"`, `dialect = "openai-responses"`), including custom head names, and exclusive to them. To turn it off, in the provider's existing quirks section:

```toml
[providers.codex.quirks]
code_mode = false # true or omitted enables both runner and guidance on Claudex-shaped providers
```

Every head using that provider shares the setting, and it is read only when the daemon boots: finish ongoing work, edit the TOML, then run `splice restart` for a **full daemon restart**. A head restart alone does not reload TOML. Pending JavaScript execution cannot survive a daemon restart, and splice never reruns lost source automatically. The old `code_mode_timeout_ms` quirk is retired: a file that still sets it is a finding telling you to remove the key.

### What the session sees

The script runs inside splice and never reaches Claude Code. The session shows the model's reasoning summaries and each tool call the script makes, never the program. Every real operation runs through Claude Code's permission-checked client handlers.

When on, an eligible turn declares `exec`, with Claude Code's `Skill` and hosted tools other than tool search beside it, the way Codex does for a model its catalog runs code-mode-only. Scripts do not have `Skill`: Claude Code gives a skill's instructions to the model and not to a script, so the model calls it itself. `exec` is splice's bundled JavaScript runner: its description lists every fully declared tool as a TypeScript declaration, with deferred tools named in `ALL_TOOLS`, called in a script as `await tools.Read({...})`. Orchestration guidance is appended to the caller's instructions.

### Which models

| Source | Effect |
| --- | --- |
| Models the Codex backend marks `tool_mode = "code_mode_only"` in its model list | Eligible. splice reads the list at start, keeps it for the next start, and checks the current roster on every turn, so a model the backend adds needs no edit |
| `code_mode_models` in the same quirks section | Adds ids; the only way to name a model the backend hides from its list, such as `codex-auto-review`. An empty list, or one with a blank id, is a finding |
| No list known at start (no answer and none kept) | Only `code_mode_models` runs code mode, and the head's log says so once |

Toolless turns and forced named-tool choices keep the ordinary path. A compaction is built exactly like the turn before it, so its prompt cache still hits.

### How a script runs

- A script starts once its complete tool item arrives (`response.output_item.done`), as in Codex. It does not wait for the response terminal, and incomplete source never executes. Tool callbacks can reach Claude Code while the upstream reader is still collecting the response's final status and usage.
- A later stream failure keeps the completed item and accepted callback results; recovery continues from that evidence rather than running the same source again.
- Tool calls a script starts together (for example under `Promise.allSettled`) go to Claude Code as one batch: splice collects calls that arrive within 10 ms of each other, for at most 50 ms, before sending them.
- A failing cell reports why (the rejected tool's error text, or a syntax error's position) with whatever it logged before failing.
- Logged text past the log budget ends with a `[truncated N chars]` marker; returned text past 64 KiB is cut with no marker. Neither fails the cell.
- A single tool result larger than the runner's 64 KiB text frame is truncated at admission behind a `[truncated N chars]` marker and the turn completes. Only its text is cut: an image in it reaches the model whole, with the MIME type and base64 Claude Code sent, in the script's output and on every later turn.

### Runtime: hosts and engines

Splice bundles its native code-mode host. You do not need a separate Codex or Node installation.

The provider's quirks set the head's admission limits:

| Setting | Default | What it limits |
| --- | --- | --- |
| `code_mode_workers` | 6 | Four cell slots per configured worker |
| `code_mode_heap` | 512 MiB | The native session's guest heap |
| `code_mode_memory_mb` | 24576 MiB | The head-wide admission reservation, not an operating-system resident-memory limit |

The host reserves 128 MiB, and each cell reserves twice the heap plus 64 MiB. The lower of the slot count and the number of cells that fit in memory wins. At the defaults that's 22 cells, not 24. A heap and budget that fit no cell at all are refused with the smallest budget that heap needs, instead of telling the model to try again later.

For example, these overrides allow 128 slots but only **56 cells**: 128 MiB for the host plus 56 × 576 MiB for the cells.

```toml
[providers.codex.quirks]
code_mode_workers = 32
code_mode_heap = 256
code_mode_memory_mb = 32768
```

### When engines and cells close

- Yielded scripts and scripts waiting for client tools still reserve capacity, and the timed sweep never closes a live client's. A full pool reclaims a parked callback (a script waiting on client tool results) before it refuses a new script, in this order, least recently used first within each: a session that ended, an owner whose witnessed processes exited, an unknown owner, a live session's subagent, and last a live session's own callback. A live session's stored values stay; only the paused program is closed, and when the old callback's result arrives, the model reads that it was closed under pool pressure, how full the pool was, and that the source was not rerun. With no callback left to reclaim, the pool closes the yielded script that has gone unread longest among those [a Claude Code session runs itself](configuration-reference.md#gpt-scripts-in-claude-code-sessions). Executing cells, borrowed cells and the other yielded engines are never reclaimed this way, so a pool full of those refuses. A yielded script also gives its slot back when its session is known to have ended. The choice of callback is checked again once its conversation is locked; if other scripts keep changing it, admission gives up after eight rechecks and refuses rather than wait.
- If a registered client removes its registration on exit or a known headless launch ends, Splice can reclaim a parked callback after confirming that all processes witnessed at handoff have exited. A live registration takes precedence. A sweep or a new admission can reclaim the slot; an executing or borrowed cell stays protected.
- A capacity refusal becomes an exec result asking the model to retry after a running script finishes. A closed script is never rerun; its evidence (results so far, unresolved calls, the reason) is what the model sees. That evidence is bounded only by the output ceiling of 1,048,576 characters; past it, each result is cut to an equal share behind a `[truncated N chars]` marker rather than the turn failing.
- An admitted script's failure that no retry can change ends the turn with a readable line (the warning mark and `splice`, then a bracketed code and the reason) instead of an API error, so the failure stays visible without starting an identical retry.

### Interrupted and unmatched scripts

When a streamed exec call is interrupted, replayed history uses its admitted source prefix and completed-call evidence rather than an uncertified raw input. The original retained call is not rewritten, and replaying history never reruns JavaScript. The daemon logs structural interruption causes without copying source text or upstream message text into that diagnostic.

If splice can no longer match a completed script to the conversation (the record aged out, the session switched model, the conversation moved underneath a running script), it sends the client's own history upstream instead, where the script's client calls are ordinary tool calls, and logs one `[code-mode]` line for the head. The conversation continues; only that script's batching is lost from the model's view.

## Logs, storage and how failures are reported

| Extension | Where a broken one shows | Where it keeps things |
| --- | --- | --- |
| A built-in or JAR mode | Splice leaves the affected mode or JAR off and reports why at startup and in `splice check-config`. A handler that throws answers `mode <name> failed: <exception class>` to the model or the route's caller | `~/.splice/state/modes/<mode>/<session>.json`, the `ModeStore`, one file per session; a URL JAR at `~/.splice/state/mod-<sha256>.jar` |
| A mode's hook | A failure in splice's log (`mode <name>'s <moment> hook <why>; the turn goes on`), or the turn refused in the client when `on_failure = "closed"` | Whatever a session-start hook placed, in the thread's record under `~/.splice/state/heads/<head>/capabilities/` |
| A capability | A failure in splice's log with the session's id; a refusal or a closed failure in the client; a bad declaration leaves the capability off | The same thread records |
| A TypeScript mod | `splice mod list` (state, why, last handler error, dropped events, notices) and its own log, `~/.splice/logs/mods/<name>.log` | Its copy, hashes, store and run records under `~/.splice/state/mods/` |

Every file and its permissions are listed on [Disk and privacy](disk-and-privacy.md#where-a-mods-files-live). The daemon's own logs are described in [Architecture and troubleshooting](architecture-and-troubleshooting.md#logs-and-records).

## Related pages

- [MCP hub and sync](mcp-hub-and-sync.md): the hub that serves mcp modes and MCP workers
- [Console and sessions](console-and-sessions.md#settings): Settings → Splice Mods, and suggested tasks and chapters on Sessions
- [Providers and accounts](providers-and-accounts.md#code-mode-and-capabilities): which providers get code mode
- [Configuration reference](configuration-reference.md#modes-and-capabilities): every `[modes]`, `[mods]`, `[capabilities]` and quirk key
- [CLI reference](cli-reference.md#mod-commands): `splice mod` and `splice plugin`
- [Disk and privacy](disk-and-privacy.md#mods): what a mod is shown, what it can reach, and its files
- [Team server mode](team-server-mode.md#mode-routes): serving a mode's routes to key holders
- [The Door, Launchers & Terminal Profiles](door-and-launchers.md): the door these hooks act on
- [Claude Desktop](claude-desktop.md): how Desktop gets mcp modes and draws their pages
- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
- Mode authoring: [`modes/README.md`](../../modes/README.md); mod authoring: [`mods/README.md`](../../mods/README.md); capability design: [`docs/specs/harness.md`](../specs/harness.md)
