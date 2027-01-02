# Modes

A mode is a set of tools splice gives the model of every session on its door, with the guidance for using them and
the code that answers them. One folder holds all of it, and adding a mode changes no file outside that folder.

For external packages, see [folder discovery, project extensions and hot replacement](../plugin/skills/splice-mods/SKILL.md).

## The folder

```
modes/<name>/
  mode.toml                the manifest: what the mode is called, its tools, and who it is offered to
  prompt.md                optional: guidance for the model, placed once per session, the same bytes on every request
  tools/<tool>.json        each tool's input schema, a JSON Schema object with "type": "object"
  tools/<tool>.md          each tool's description, as the model reads it (trimmed)
  tools/<tool>.meta.json   optional: the tool's _meta, passed to the client untouched
  resources/               optional: the content of the resources the manifest declares (an mcp mode's ui:// apps)
  build.gradle.kts         one line: plugins { id("splice.mode") }
  src/main/kotlin/         the handler, in the package splice.modes.<name>
  src/test/kotlin/         the mode's tests: its manifest loads through the catalog, and its handler answers
```

`modes/api` is `:modes-api`, the contract every mode implements and the catalog that finds and checks modes.
`modes/template` is a working door mode to copy, `modes/templateapp` a working mcp mode with an MCP App, and
`modes/gather` is the first shipped request-lifecycle-only mode (no tools, no UI; runs on `session_start`). All three
ship off by default.

## The manifest

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `name` | string | required | The mode's name: its folder's name. |
| `summary` | string | required | One line on what the mode gives the model, shown in the console and the list. |
| `server` | string | required for mcp or tool modes (`name` for zero-tool door modes) | The model sees each tool as `mcp__<server>__<tool>`. |
| `handler` | string | required | The class that answers the mode's calls, e.g. `splice.modes.template.TemplateMode`. |
| `tools` | list of strings | `[]` (at least one tool, hook, or route required) | The tools, in the order they are offered; each has `tools/<tool>.json` and `tools/<tool>.md`. Omit or set `[]` for a request-lifecycle-only or API-only mode. |
| `kind` | `"door"` or `"mcp"` | `"door"` | `"door"`: splice holds and answers each call inside itself, and the client never sees it. `"mcp"`: the mode is a real MCP server the daemon answers under `server`, so the client sees its tools and calls as any MCP tool's (see "An mcp mode"). |
| `on` | boolean | `false` | Whether the mode is on for every session by default. splice.toml's `[modes.<name>]` overrides it. |
| `on_for` | list of callers | `[]` | Callers the mode is on for by default while `on` is false. Today it takes `"desktop"` alone: on for Claude Desktop's own sessions and for no terminal's. A default like `on`, so splice.toml's `[modes.<name>] on` overrides it for every caller. `visual` says `["desktop"]`: Desktop draws, and a terminal draws nothing. |
| `[heads]` `only` | list of heads | `[]` | Empty: every head. Otherwise the only heads the mode is ever offered on. |
| `[heads]` `off` | list of heads | `[]` | Heads the mode is never offered on. |
| `[callers]` `off` | list of callers | `[]` | Callers the mode is never offered to: `"door"` (Claude Code on splice's door, plain `claude`), `"head"` (a head's own command, e.g. `claude-astra`) or `"desktop"` (Claude Desktop's own sessions). |
| `hooks` | table | none | The door's moments the mode acts on: each `[hooks.<moment>]` table, and `order` among the modes' hooks. See "Hooks". |
| `[[resources]]` | tables | none | Only for `kind = "mcp"`: each resource the mode serves. |
| `uri` | string | required | The resource's `ui://…` uri. |
| `name` (in `[[resources]]`) | string | the last part of `uri` | The resource's name. |
| `mimeType` | string | required | e.g. `text/html;profile=mcp-app` for an MCP App. |
| `file` | string | none | Its content, a file under `resources/`; without it, the handler gives the content. |
| `_meta` | inline table | none | Passed to the client as written, e.g. `{ ui = { csp = { connectDomains = [] } } }`. |

`on_for` is said only where every place that shows a mode can show it truthfully, as a hook moment appears when
splice serves it, never as a name that does nothing. So these are findings that leave the mode off: `"door"` or `"head"`
(not served yet), a caller `[callers] off` also names, `on_for` beside `on = true` (where it does nothing), and
`on_for` beside a non-empty `[heads] only` (Claude Desktop runs no head, so it would never get the mode).

Names: a mode's name is a lowercase letter, then lowercase letters and digits (`[a-z][a-z0-9]*`), so one word is the
folder, the Gradle id `:modes-<name>` and the package `splice.modes.<name>`. A `server` and each tool name are
`[a-z][a-z0-9_]*` with no `__` in them, and `mcp__<server>__<tool>` is at most 64 characters.

## How splice finds a mode

1. `settings.gradle.kts` includes every folder under `modes/` that holds a `mode.toml` as `:modes-<name>`, and `:app`
   depends on every one of them by the same listing.
2. The `splice.mode` convention plugin carries `mode.toml`, `prompt.md`, `tools/` and `resources/` as the mode's
   resources under `splice-modes/<name>/`, and writes the mode's `java.util.ServiceLoader` entry
   (`META-INF/services/splice.modes.api.Mode`) from `handler`.
3. The shadow jar merges every mode's service entry, so splice's jar carries every mode.
4. At boot the catalog loads every mode through the ServiceLoader, reads each one's manifest, tools and prompt from its
   own resources, and checks them. A broken mode stays off, with every finding listed at once.
5. One module-law line governs every mode: `:modes-* -> :core :modes-api`. A mode reaches no other mode and no feature.

## Adding a mode

1. Copy `modes/template` to `modes/<name>`, or `modes/templateapp` for an mcp mode.
2. Rename it in the manifest, the package and the class: every `template`, `Template` and `TEMPLATE` (or
   `templateapp`, `TemplateApp`) becomes your name.
3. Write the tools (`tools/<tool>.json`, `tools/<tool>.md`), list them in `tools`, and answer them in the handler.
4. Run `./gradlew :modes-<name>:test`: the mode loads through the catalog and its handler answers.
5. Build splice. The mode ships in the jar. No file outside the folder changes.

## Turning a mode on and off

The manifest's `on` and `on_for` are the default. splice.toml overrides them per mode:

```toml
[modes.<name>]
on = true                  # every head and caller; false: none, Desktop included. heads wins for a head it names
heads = { kimi = false }   # per head
server_routes = true       # on a team server: key holders reach it at /server/mod/<name>/...
server_admin_only = true   # and only the server's admins
timeout_s = 120            # one call of one of its tools: 1 to 3600 seconds; 60 when unset
max_result_bytes = 65536   # one result of one of its tools: 1024 to 16777216 bytes; 262144 (256 KiB) when unset
max_rounds = 50            # the rounds of one request that carries its tools: 1 to 10000; no cap when unset
```

The last three bound the mode's tools (docs/specs/harness.md, decision 14), and none of them ends a turn. A handler
that has not answered within `timeout_s` is no longer waited for, and the model reads a result that says so. A
result over `max_result_bytes` is cut there and its last line says so. At `max_rounds` the model's next calls are
not run, it is told to answer with what it has, and the turn ends with that answer. `max_rounds` caps the whole
request, not this mode's tools alone: a round counts whichever tool splice answered in it, and where more than one
tool the request carries sets a cap, the smallest applies.

For a mode, a head and a caller, in this order:

1. A head outside the manifest's non-empty `only`, or on its `off`, is never offered the mode, and a caller on
   `[callers] off` never is: splice.toml cannot turn it on. The template's `off = ["desktop"]` leaves out Claude
   Desktop's own sessions.
2. Otherwise splice.toml's `heads.<head>` decides, then its `on`.
3. Otherwise the manifest decides: its `on`, or, for a caller its `on_for` names, on.

So with nothing in splice.toml, `visual` (`on_for = ["desktop"]`) is given to Claude Desktop's own sessions and to
no terminal's; `on = true` gives it to every session, and `on = false` to none, except on a head that `heads` names, which
keeps its own setting.

What the door adds is listed by `GET /api/modes`, by `splice status`, and on the console's Settings > Modes, where a
switch per head writes `[modes.<name>]`, and a mode with `on_for` has one more switch, for every session: Default
clears `on`, On writes `on = true` and Off `on = false`, with what Claude Desktop and the terminal get now. A mode's row in `GET /api/modes` carries `on` (its every-head value),
`heads` (each head's), `on_for` (the manifest's), and `callers`: each caller's every-head value, `{on, from}`, which
for `visual` with nothing in splice.toml says `desktop` on and `door` and `head` off. `splice status` says `on for
desktop` for such a mode, and the console `Now on in Claude Desktop, off in claude in a terminal`. `splice check-config` lists a broken mode's findings, and a
`[modes.<name>]` table naming no mode, as boot does.

## An mcp mode

A door mode's tools ride the model's request and are answered inside the turn, so the client never sees them. An
mcp mode (`kind = "mcp"`) is an MCP server the client itself connects to, so its tools are the client's own tools
and a client that draws MCP Apps can show its pages.

- **Where it is served.** The daemon answers the server itself, at the address it serves hosted MCP servers on
  (`/mcp/<server>`): there is no process to start. `initialize`, `tools/list`, `tools/call`, `resources/list` and
  `resources/read` are answered in the reply to each request.
- **How a client finds it.** Every launch on a head where the mode is on for its caller (`head` for a head's own
  command, `door` for `claude` wrapped on the Claude head) is handed one more `--mcp-config` file that names the
  server. `claude` on the door runs no head, so for it the mode's every-head value for `door` decides, and a mode
  with a non-empty `[heads] only` is not handed to it. A caller on `[callers] off` gets no such file, and neither
  does one the mode is not on for, as a terminal's launch of `visual` while splice.toml says nothing. A launch that passes
  `--strict-mcp-config` asked for its own servers alone, so it is handed no mode's server, on the door or a head.
  A session already running when the mode is turned on does not see it until its next launch; turned off, the server
  stops answering at once.
- **Claude Desktop.** Desktop's own sessions run no head either, so a mode on for every head for `desktop` (by
  splice.toml's `on`, else by the manifest's `on` or its `on_for`), with an empty `[heads] only` and no
  `"desktop"` on `[callers] off`, is one of the MCP servers splice writes into the
  `claude_desktop_config.json` of each Desktop on the gateway: an entry naming splice's stdio bridge
  (`<state>/desktop-mcp`) and the server, with no address, header or key. The bridge reaches the daemon's own
  `/mcp/<server>` with the MCP access key it reads from splice's state folder when Desktop starts it. The daemon
  brings that file up to date at its start, when the catalog changes, at `splice desktop on`, and when
  `PUT /api/modes/<name>` switches an mcp mode, and records which modes it gave Desktop in
  `<state>/desktop-own-mcp.json`, so `splice mcp sync` and the bridge list and reach the same ones. Desktop reads the
  file when it starts: quit the whole app and reopen it to see a mode turned on or off. Turned off, the server stops
  answering at once, and a Desktop still holding the entry is told it is gone.
- **A name the person already uses.** A server of the person's own with a mode's server name keeps the name
  everywhere, wherever splice reads it: imported into splice, in `~/.claude.json`, in the usual
  Desktop's `claude_desktop_config.json` (whose servers splice copies into a gateway profile), or in a gateway
  profile's own file, where every entry but splice's bridge entry is theirs. The daemon's `/mcp/<server>` answers
  theirs (or nothing, where splice does not host it), and no launch and no Desktop configuration lists the mode.
  `GET /api/modes` says `"server_taken": true` on the mode's row and `splice status` adds `not served: your MCP
  server '<server>' has the name`. Rename theirs to have the mode.
- **What the client is told.** Each tool under its own name (the client shows `mcp__<server>__<tool>`), with its
  description, schema and `_meta` as the folder writes them. `prompt.md` is the server's `instructions`.
- **Pages.** A tool whose `tools/<tool>.meta.json` says `{ "ui": { "resourceUri": "ui://<server>/<page>" } }` names
  a `[[resources]]` entry. The page is the entry's `file` under `resources/`, or what the handler's
  `resource(uri)` gives for an entry with no file. A client that does not draw MCP Apps shows the tool's answer as
  any tool's result, so the answer has to stand without the page.
- **The session.** A call's `ModeSession.id` is the client's MCP session id, not the id `/api/sessions` gives the
  session, and its folder and model are not known: the MCP transport does not carry them. Its `head` is the head the
  request names in `X-Splice-Head` (empty for `claude` on the door and for Claude Desktop), and its `caller` the one it
  names in `X-Splice-Caller`, which every entry splice gives for a mode carries: `door` for `claude`, on the door or
  wrapped on the Claude head (whose entry also names that head, so the two are told apart), `head` for a head's own
  command, `desktop` for Claude Desktop. A named caller is answered where the mode is on for it (`[callers] off` and
  `on_for` included), which chooses where the mode is offered, not who may call it. A request that names none (a
  host reading a page with the management key, an operator's tool) is answered while the mode is on for any caller,
  and its `caller` is null: who it is is not known. The client
  writes the header itself, and any holder of the MCP access key can name any caller, so the name says who claims to
  be calling and grants nothing: a mode must not decide anything that matters on it.

## Hooks

A mode may act at the door's moments, as Claude Code's hooks do inside Claude Code, whatever harness sends the turn
and whatever provider answers it.

```toml
[hooks]
order = 10                 # among all modes' hooks of one moment; ties by mode name

[hooks.session_start]
timeout_s = 5              # 1 to 3600; default 30
on_failure = "closed"      # "open" (default): the turn goes on; "closed": it is refused

[hooks.request]
worker = { kind = "http", url = "http://127.0.0.1:9100/hook", auth_env = "HOOK_KEY" }
```

- **Moments.**
  - `session_start`: a session's first turn — add context at the end of its first user message, choose the model its
    turns run on, or refuse the session with a reason the person reads.
  - `before_tool_call`: before a harness/mode tool call runs — rewrite its input (`rewrite`) or refuse the turn.
  - `after_tool_call`: after a harness/mode tool call finishes — replace its text result (`replace`) or refuse the turn.
  - `on_stop`: when the model stops without calling a tool — continue the turn with a follow-up message (`continue`),
    replace the final text (`replace`), or refuse.
  - `request`: sees the whole request on its way to the provider and may replace it (`rewrite`) or refuse.
  - `response`: sees the whole response on its way back to the client and may rewrite its content (`rewrite`) or refuse.
  A manifest naming any other moment is a finding: a moment appears here when splice serves it, never as a name that
  does nothing.
- **Who answers.** Without a `worker`, the mode's handler answers in-process and must implement `ModeHooks`
  (`hook(call)`, answer `Pass` by default). `worker.kind = "http"` posts the call as JSON and reads one JSON line
  back; `worker.kind = "mcp"` calls a tool the MCP hub serves. Both receive `moment`, `session` and `body`, and answer
  `{"answer":"pass"}`, `context`/`model`/`refuse` (with `text`, `model`, `reason`), `rewrite` (with `body`), or
  `replace`/`continue` (with `text`). An answer that lacks its field counts as a hook that errs.
- **Time and failure.** Each hook has its own time limit. One that errs or runs out of time lets the turn go on and
  says so in splice's log, unless its manifest says `on_failure = "closed"`, which refuses the turn.
- **Order.** Every mode's hooks of one moment run in the order their manifests' `order` decides, ties by mode name.
- **Kept.** What a session-start hook places or chooses is recorded before the turn goes upstream, and placed again
  byte for byte on every later request of the session. A compaction that replaces the first message ends it.
  So does a month in which no request of the session came.
- **What it is not.** A request hook shapes what the provider sees; it cannot run a tool for the harness. The harness
  still runs its own tools, on its own machine, with its own permissions.

`GET /api/modes` lists each mode's hooks with their moment, time limit, failure policy, order and worker, and marks a
zero-tool, zero-UI hook mode with `"lifecycle_only": true`.

## Request-lifecycle-only (API-only) mods

A mode does not need UI resources or model-callable tools. A **request-lifecycle-only** mode runs with `kind = "door"`,
`tools = []` (or `tools` omitted), and zero `[[resources]]`, acting strictly on request lifecycle hooks
(`session_start`, `before_tool_call`, `after_tool_call`, `on_stop`, `request`, `response`) and/or management and team
server API routes (`/api/...`, `/server/mod/<name>/...`). Splice never injects empty MCP tool declarations or MCP
server entries into launches or Claude Desktop configs for it.

- **In-process example (`modes/gather`).** `modes/gather` is the first shipped request-lifecycle-only mode (off by
  default; enable via `[modes.gather] on = true` or Settings > Modes). On `session_start`, it safely scans the session's
  workspace folder inside strict symlink, secret, time, and 6 KiB byte bounds and returns `ModeHookAnswer.AddContext` so
  Splice attaches the orientation brief to the first user message once and replays it byte-for-byte across subsequent
  turns until compaction. It also exposes `GET /api/modes/gather/last[?session=<id>]` for inspecting the last gather
  summary metadata.
- **Building your own in-process lifecycle mod:**
  1. Create `modes/<name>/build.gradle.kts` (`plugins { id("splice.mode") }`) and `modes/<name>/mode.toml` with
     `kind = "door"`, `tools = []` (or omitted), and at least one `[hooks.<moment>]` table (or `routes` on the handler).
     `server` may be omitted on zero-tool `door` modes and defaults to `name`.
  2. Implement `Mode` and `ModeHooks` in `splice.modes.<name>.<Class>` (`Mode.answer` defaults to an error answer when
     no tools are declared), override `hook(call: ModeHookCall)` to return `ModeHookAnswer`, and optionally expose
     management `routes` or `serve(request)`.
- **Out-of-process HTTP or MCP workers (no JVM hook logic required):**
  Declare a `worker` under `[hooks.<moment>]` in `mode.toml` so Splice posts JSON (`moment`, `session`, `body`) to your
  own local service or MCP server:

```toml
# mode.toml (request-lifecycle-only mode backed by an HTTP worker)
name = "policy"
summary = "Checks requests against an external HTTP policy service."
handler = "splice.modes.policy.PolicyMode"
kind = "door"
tools = []
on = false

[hooks.request]
timeout_s = 5
on_failure = "closed"
worker = { kind = "http", url = "http://127.0.0.1:9100/hook", auth_env = "POLICY_HOOK_KEY" }
```

`GET /api/modes` reports `"lifecycle_only": true` with `"tools": []` and `"resources": []`, and `splice status` shows
its hook moments (`hooks: session_start`) in place of tools.

## The contract

An external JAR implements the handler interfaces below, using the types in their signatures. The daemon
supplies those classes. Its catalog, manifest readers, class loader and other implementation classes are
not an extension API. Existing unversioned JARs need no new manifest field.

**Upgrading across 0.7.0.** Making `ModeSession.caller` nullable did not change the JVM signature of
`getCaller()`. An older tool or server handler still links across this change. That does not make a
non-null assumption safe: an old tool that dereferences a missing caller returns the error
`mode <name> failed: NullPointerException`, not a guessed caller or a successful result. Handle null
explicitly before rebuilding and updating the pin. The team server's `ModRequest.caller` is a separate,
non-null authenticated caller. See the [external JAR guide](../plugin/skills/splice-mods/references/external-jar-mode.md).

- The handler implements `splice.modes.api.Mode`. `answer(call)` gets a `ModeCall`: the tool's name as the manifest
  writes it, its input as a JSON object, the session, and the mode's store. It answers `ModeAnswer.Text` or
  `ModeAnswer.Error`, which the model reads as an error result. A handler that throws is answered for it.
- A door call gets `ModeSession(id, folder, head, model, caller)` with the id from `/api/sessions`. MCP uses
  the client's session id instead, a null folder, an empty model and empty strings for an absent id or head.
  A caller is `door`, `head`, `desktop` or null for a missing or unrecognized value, including synthetic calls.
  It is not proof of identity. See [An mcp mode](#an-mcp-mode).
- `ModeStore` keeps text per session for the mode, under splice's state folder, and survives a restart.
- `resource(uri)` gives the content of a resource the manifest declares with no `file`; only an mcp mode is asked.
- `routes` lists the management routes the mode answers (`ModeRoute`: method, path, and a handler from a
  `ModeRequest` to a `ModeResponse`). splice serves them under `/api/` behind the management key; a path already claimed
  by another mode or by splice leaves this mode off.
  Trusted project archives load later. They cannot replace control routes or take precedence over the operator's
  modes. If multiple active project modes match the same method and request path, Splice returns HTTP 409 to
  the management key holder and invokes neither handler. This includes raw routes and overlapping parameters;
  unrelated paths and other methods still work.
- `serve(request)` answers a team server's key holders under `/server/mod/<name>/...`, once splice.toml's
  `[modes.<name>] server_routes` is true (`server_admin_only = true` keeps it to the server's admins). The
  `ModRequest` names who is asking (`caller`: person, team, admin) and never their key, and carries the method, the
  path after the mode's name, a few headers, the query and the body; the answer is a `ModResponse` (status, content
  type, body), or null for a path the mode does not have. See docs/specs/server-mode.md, "Mode routes".

### Raw and streamed management routes

A mode that implements `ModeRawRoutes` adds `rawRoutes: List<ModeRawRoute>`. Each route is mounted on the
control port under its exact path behind the management key, like `ModeRoute`, but is written for request
bodies, headers, parameters and streams that the JSON-only `ModeRoute` cannot express:

```kotlin
data class ModeRawRoute(
    val method: String,
    val path: String,
    val maxRequestBytes: Int = 1_048_576,
    val handler: ModeRawRouteHandler,
)
fun interface ModeRawRouteHandler {
    suspend fun handle(request: ModeRawRequest): ModeRawResponse
}
```

- A `{name}` segment in `path` matches one non-empty path segment and appears in `ModeRawRequest.params`.
  The path claim is checked at boot against splice's own routes and every other mode's routes, parameterized
  and raw routes included, like any `ModeRoute`.
- `ModeRawRequest` carries `method`, the exact request `path`, path `params`, `query` (the first value of
  each name), `headers` (all values except `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie` and
  `X-Api-Key`, compared case-insensitively), the exact `body` bytes (`null` when empty), and
  `context: ModeRawContext(store, host)`. `request.store` and `request.host` forward to the context.
- A body larger than `maxRequestBytes` is refused with `413` and `{"error":"request body too large"}`. A
  handler may be `suspend`; an exception it throws is answered with `500` and `{"error":"mode <name> failed:
  <exception class>"}`.
- `ModeRawResponse` is one of:
  - `Json(status, body: JsonElement, headers = emptyMap())` — JSON body;
  - `Bytes(status, bytes, contentType = "application/json", headers = emptyMap())` — exact bytes;
  - `Stream(status, contentType = "application/x-ndjson", stream: ModeStream, headers = emptyMap())` — status
    and headers flush before `stream.pump(sink, disconnect)` writes anything. `ModeStreamSink.write(bytes)`
    writes and flushes, `flush()` flushes, `close()` ends the body, and `disconnect.await()` suspends until the
    client hangs up. A write after the client leaves fails and ends the pump. Headers set on any variant are
    applied before the body starts.

### Host services

`ModeHost`, reached as `request.host` from a raw route, answers only public facts about the running daemon;
it never stores or returns a credential:

```kotlin
interface ModeHost {
    suspend fun verifyNativeKey(secret: String, command: String): ModeNativeKeyVerdict
    val nativeChatAvailable: Boolean
    suspend fun allowedNative(principal: ModeNativePrincipal): Boolean
    fun launch(owner: String): ModeLaunchInfo?
}
```

- `verifyNativeKey(secret, command)` checks a candidate server key and command without recording use or
  retiring older keys on its device. It returns `ModeNativeKeyVerdict.Eligible(keyId, person, command)` or
  `Refused(reason)` with a fixed reason: `invalid_or_inactive_key`, `non_ordinary_key`,
  `admin_key_forbidden`, `command_unavailable`, or `server_unavailable` when server mode is not running.
  `keyId` is the key's public prefix, never the key or its hash.
- `nativeChatAvailable` is true while this daemon has a live native chat server listener.
- `allowedNative(principal)` rechecks an existing ordinary, non-admin principal and its command live, without
  presenting its credential.
- `launch(owner)` returns the launch splice knows for `owner` with current liveness and mod opt-out
  (`ModeLaunchInfo(owner, pid, alive, modsOff, modsOffNames)`, with `suppresses(mode)`), or `null` if
  unknown.

### Launch claims

A mode that implements `ModeLaunchClaims` may associate a door launch with its own proof token:

```kotlin
interface ModeLaunchClaims {
    fun claimLaunch(request: ModeLaunchRequest): String? = null
}
data class ModeLaunchRequest(
    val launch: ModeLaunchInfo,
    val cwd: String?,
    val existingProof: String?,
    val store: ModeStore,
)
```

When splice composes the proof for a launch created on this daemon's own door, it asks modes that are on for
every head, in catalog order, whose handler implements `ModeLaunchClaims`. `request.launch` is the launch's
current `ModeLaunchInfo`; `cwd`, `existingProof` and the mode's `store` are supplied alongside. Returning a
string replaces the proof carried in the launch's local header; returning `null` leaves it unchanged. A mode
that throws is logged and leaves the proof as it was. The request also exposes `owner`, `pid`, `modsOff`,
`modsOffNames`, `alive` and `suppresses(mode)` as shorthands for the launch fields.

### Turn observation

A mode that implements `ModeTurnObserver` sees every admitted physical request for which it is on, start to
settle, without touching credentials or doing I/O on the turn path:

```kotlin
interface ModeTurnObserver {
    fun begin(request: ModeTurnRequest): ModeTurnListener? = null
}
```

- `begin` is called once per admitted request with `ModeTurnRequest(identity, headers, native, launch, store)`.
  `identity` is `ModeTurnIdentity(sessionId, launchOwner, head, caller, model, kind)`; `kind` is
  `ModeTurnKind.MESSAGES` (door turns, including Claude Desktop) or `ModeTurnKind.NATIVE_CHAT` (server-mode
  OpenAI/chat routes). `headers` holds every request-local `x-splice-*` header and Claude Code's
  `x-claude-code-session-id`, `x-claude-code-agent-id` and `x-claude-code-parent-agent-id`; `native` is the
  authenticated `ModeNativePrincipal(keyId, person, command)` for a local native chat request; `launch` is
  the current `ModeLaunchInfo` for `launchOwner` when known; `store` is the mode's own store. The request's
  identity fields are also forwarded as `sessionId`, `launchOwner`, `head`, `caller`, `model` and `kind`.
- Returning `null` declines the request. Returning a `ModeTurnListener` receives:
  - `attempt(ModeUpstreamAttempt(transport, status, elapsedMs))` for each upstream physical attempt as it
    ends, including failed connects and each failover attempt; `transport` is `ModeTransport.HTTP` or
    `ModeTransport.WS`, and `status` is null when no HTTP response was received.
  - `settle(ModeTurnSettle(outcome, usage))` once the turn settles; `outcome` is `ModeTurnOutcome.OK`,
    `STOPPED`, `ERROR` or `EMPTY`. `usage` is `ModeUsage(input, output, cacheRead, cacheCreation)` with
    input inclusive of cache reads and writes, or null when usage was not fully measured.
  - `onToolSurfaceApplied(metrics)` and `onDisallowedToolCall(mode)` when the turn's tool-surface policy
    shaped declarations or observed a disallowed tool call (see below).
- `begin` and every listener callback must return promptly and must not do I/O. A mode that throws is logged
  and does not disturb the turn or other observing modes.

The daemon feeds these facts from `TurnLifecycleSource` in `core`; the low-level port is internal to splice
and an external mode implements `ModeTurnObserver`.

### Tool surface policy

A mode that implements `ModeToolSurfaceProvider` binds a `ToolSurfacePolicy` to sessions, launch owners,
native principals or MCP requests:

```kotlin
interface ModeToolSurfaceProvider {
    fun toolSurface(request: ModeSurfaceRequest): ModeToolSurface? = null
}
data class ModeSurfaceRequest(
    val sessionId: String?,
    val launchOwner: String?,
    val head: String?,
    val caller: ModeCaller?,
    val mcpServer: String?,
    val native: ModeNativePrincipal?,
    val store: ModeStore,
)
data class ModeToolSurface(
    val policy: ToolSurfacePolicy,
    val events: ToolSurfaceEventSink? = null,
)
```

`splice` asks providers of modes on for the request's head and caller, in catalog order, and uses the first
non-null `ModeToolSurface`. `toolSurface` must be cheap and must not do I/O; throwing is logged and treated as
no policy. The request carries what splice knows: `sessionId`, `launchOwner`, `head`, `caller`, `mcpServer`
(name of the MCP server for an MCP listing or call), `native` (the authenticated principal for a native chat
request) and the mode's `store`.

`ToolSurfacePolicy`'s fields are `allow_tools` (null means unrestricted; an explicit empty list denies every
tool), `deny_tools` (default empty), `strip_disallowed_from_request` (default true),
`max_tool_result_bytes`, `compact_tool_results` (default false), and `disallowed_call_mode` (`REFUSE` or
`RETURN_TOOL_ERROR`). Tool names match against both the bare name and the `mcp__<server>__<tool>` form.
Splice enforces the returned policy generically: it strips disallowed declarations from requests, refuses
the turn or returns a tool error for a disallowed call according to `disallowed_call_mode`, and filters MCP
tool listings and calls by `isMcpToolAllowed(server, tool)`. `events` receives `onToolSurfaceApplied` with
the policy digest and declared/kept tool counts and `onDisallowedToolCall` when a call is denied; the same
events also reach any `ModeTurnObserver` listening to that turn.
