# External JAR Modes Reference

For discovery, hot replacement and trusted project folders see [Build a Splice extension](../SKILL.md). The API and routes below apply to global and project archives alike.

Authoritative reference for packaging, compiling, wiring, and verifying external Splice Modes without touching the Splice source repository.

## 1. Exact JAR Layout

```text
my-mode.jar
  splice-modes/
    index                                 # newline-separated mode folder names (e.g. "inventory")
    <name>/
      mode.toml                           # mode manifest (required)
      prompt.md                           # optional: model guidance (door) or MCP instructions (mcp)
      tools/
        <tool>.json                       # required per listed tool: JSON Schema with "type": "object"
        <tool>.md                         # required per listed tool: model-facing description (trimmed)
        <tool>.meta.json                  # optional: tool _meta JSON passed to client untouched
      resources/
        <file>                            # optional: static content for [[resources]] with `file`
  META-INF/
    services/
      splice.modes.api.Mode               # FQCN of Mode implementation (one per line)
  <your/package/.../*.class>              # compiled classes (public no-argument constructor)
```

- One JAR may contribute one or more modes, each listed in `splice-modes/index`.
- Naming rules:
  - Mode `name`: `[a-z][a-z0-9]*` (must match folder name in `splice-modes/<name>/`).
  - `server` and each tool name: `[a-z][a-z0-9_]*` with **no** `__`.
  - Full offered name `mcp__<server>__<tool>`: max **64** characters.
- No discovered mode name, server name, or offered tool name may collide with a built-in mode or another external JAR.

## 2. Compiling Against Installed `splice.jar` (No Source Checkout)

Build a standalone Kotlin or Java project on **JDK 21** using `compileOnly` against the installed `splice.jar` (default `~/.local/share/splice/splice.jar`, or `$SPLICE_JAR`):

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }

val spliceJar = providers.environmentVariable("SPLICE_JAR")
    .orElse(providers.provider { "${System.getProperty("user.home")}/.local/share/splice/splice.jar" })

dependencies {
    compileOnly(files(spliceJar))
}
```

### Classloader & archive constraints

- Class loading is **parent-first**: the daemon's classpath always wins (`splice.modes.api.*`, `splice.core.*`, `kotlinx.serialization.json.*`, Kotlin stdlib).
- **Forbidden entries:** Do NOT include any class or resource under `splice/core/` or `splice/modes/api/` (boot refuses the JAR).
- **No `Class-Path`:** Manifest `Class-Path` is rejected. Bundle any third-party libraries that the daemon does not provide inside the pinned JAR (relocate if a private version differs from the daemon's).
- **Size limits:** Max **32 MiB** on disk (raw JAR bytes) and **64 MiB** expanded across all entries.
- **Provider locality:** Every `META-INF/services/splice.modes.api.Mode` provider class must be defined inside the JAR itself, not inherited from the parent classpath.
- Multi-release JARs (`META-INF/versions/<N>/...`) are supported.

## 3. Kotlin API Contracts (`splice.modes.api.*`)

Depend on the handler interfaces and their input and result types, including the team server's
`splice.core.server.ModRequest`, `ModCaller` and `ModResponse`. The daemon's catalog, manifest readers
and loading classes are not handler API. An existing unversioned JAR needs no version marker.

### `Mode`

```kotlin
interface Mode {
    fun answer(call: ModeCall): ModeAnswer
    fun resource(uri: String): String? = null
    val routes: List<ModeRoute> get() = emptyList()
    fun serve(request: ModRequest): ModResponse? = null
}
```

- `ModeCall(tool: String, input: JsonObject, session: ModeSession, store: ModeStore)` — `tool` is the bare manifest name (never `mcp__...`).
- `ModeAnswer`: `ModeAnswer.Text(text)` or `ModeAnswer.Error(text)`. Uncaught exceptions become `"mode <name> failed: <exception class>"`.
- `ModeStore`: `read(session: String): String?` and `write(session: String, text: String)`. Backed atomically (0600) under `<state>/modes/<mode>/<sanitized-session>.json`; survives restarts.
- `resource(uri)`: called for `kind = "mcp"` resources declared without a `file`.
- `routes`: `ModeRoute(method, path, ModeRouteHandler { req: ModeRequest -> ModeResponse(status, body) })`. Mounted under `/api/` behind the management key; colliding with any Splice or other mode route leaves this mode off.
- `serve(request: ModRequest): ModResponse?`: team-server route handler at `/server/mod/<name>/...` when `[modes.<name>] server_routes = true` (and restricted to admins if `server_admin_only = true`). `request.caller` identifies person/team/admin (never their key). Return `null` for 404.

### `ModeSession` (Breaking Nullability Note — Splice 0.7.0+)

```kotlin
data class ModeSession(
    val id: String,
    val folder: String?,
    val head: String,
    val model: String,
    val caller: ModeCaller?,   // NULLABLE since 0.7.0!
)
enum class ModeCaller(val wire: String) { DOOR("door"), HEAD("head"), DESKTOP("desktop") }
```

- **Since 0.7.0**, a missing or unrecognized caller (including an absent `X-Splice-Caller`) is `null`, not `HEAD`. The JVM signature of `getCaller()` is unchanged. Older binaries still link across this change, but a direct dereference on a callerless tool call yields an error result naming `NullPointerException`. Use `call.session.caller?.wire` and handle the unknown case explicitly. If the handler needs changing, rebuild it and update the SHA-256 pin.
- For `kind = "mcp"`, `session.id` is the client's MCP session id (not `/api/sessions`); absent id and head are empty strings, `folder` is null and `model` is empty. This is independent of the authenticated, non-null team server `ModRequest.caller`.
- **Security rule:** `X-Splice-Caller` is client-supplied and any holder of the MCP access key can set any value. Never make security decisions based on `session.caller`.

### `ModeHooks`

Implement `splice.modes.api.ModeHooks` alongside `Mode` for in-process door hooks:

```kotlin
interface ModeHooks {
    fun hook(call: ModeHookCall): ModeHookAnswer = ModeHookAnswer.Pass
}
```

`ModeHookCall(moment: ModeHookMoment, session: ModeSession, body: JsonObject, store: ModeStore)`.

### `ModeRawRoutes` — raw and streamed management routes

Implement `ModeRawRoutes` alongside `Mode` to answer routes that need exact bytes, headers, path parameters or
incremental streaming. Routes are served on the control port behind the management key and must not collide with
Splice's routes or another mode's routes (including parameterized `{name}` segments) or the mode stays off.

```kotlin
interface ModeRawRoutes {
    val rawRoutes: List<ModeRawRoute> get() = emptyList()
}
data class ModeRawRoute(
    val method: String,
    val path: String,
    val maxRequestBytes: Int = 1_048_576,
    val handler: ModeRawRouteHandler,
)
fun interface ModeRawRouteHandler {
    suspend fun handle(request: ModeRawRequest): ModeRawResponse
}
data class ModeRawRequest(
    val method: String,
    val path: String,
    val params: Map<String, String>,        // values of {name} path segments
    val query: Map<String, String>,         // first value of each query parameter
    val headers: Map<String, List<String>>, // credential headers removed
    val body: ByteArray?,                   // exact bytes, null when empty
    val context: ModeRawContext,            // store + host
) {
    val store: ModeStore get() = context.store
    val host: ModeHost get() = context.host
}
```

- `headers` omits `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie` and `X-Api-Key` (case-insensitive).
- A body over `maxRequestBytes` gets `413 {"error":"request body too large"}`. A thrown exception gets `500` with
  `{"error":"mode <name> failed: <exception class>"}`.
- `ModeRawResponse` is `Json(status, body: JsonElement, headers = emptyMap())`,
  `Bytes(status, bytes, contentType = "application/json", headers = emptyMap())`, or
  `Stream(status, contentType = "application/x-ndjson", stream: ModeStream, headers = emptyMap())`.
- `ModeStream.pump(sink: ModeStreamSink, disconnect: ModeDisconnect)` writes with `sink.write(bytes)` (write and
  flush), `sink.flush()`, `sink.close()`, and can wait for the client to leave with `disconnect.await()`. Status and
  headers are flushed before the pump starts. A write after disconnect fails and ends the pump.
- `ModeRawContext(store: ModeStore, host: ModeHost)`.

### `ModeHost` — host services for raw routes

```kotlin
interface ModeHost {
    suspend fun verifyNativeKey(secret: String, command: String): ModeNativeKeyVerdict
    val nativeChatAvailable: Boolean
    suspend fun allowedNative(principal: ModeNativePrincipal): Boolean
    fun launch(owner: String): ModeLaunchInfo?
}
sealed class ModeNativeKeyVerdict {
    data class Eligible(val keyId: String, val person: String, val command: String) : ModeNativeKeyVerdict()
    data class Refused(val reason: String) : ModeNativeKeyVerdict()
}
data class ModeNativePrincipal(val keyId: String, val person: String, val command: String)
data class ModeLaunchInfo(
    val owner: String,
    val pid: Long?,
    val alive: Boolean,
    val modsOff: Boolean,
    val modsOffNames: Set<String>,
) {
    fun suppresses(mode: String): Boolean = modsOff || mode in modsOffNames
}
```

- `verifyNativeKey(secret, command)` checks a candidate server key and command without recording use or retiring other
  keys. Refusal reasons: `invalid_or_inactive_key`, `non_ordinary_key`, `admin_key_forbidden`,
  `command_unavailable`, `server_unavailable`. `keyId` is the public prefix, never the credential or its hash.
- `nativeChatAvailable` tells whether the daemon has a live native chat server listener.
- `allowedNative(principal)` rechecks an existing ordinary, non-admin principal and command live, with no credential.
- `launch(owner)` returns the launch splice knows for `owner` with current liveness and mod opt-out, or `null`.

### `ModeLaunchClaims` — door launch association

```kotlin
interface ModeLaunchClaims {
    fun claimLaunch(request: ModeLaunchRequest): String? = null
}
data class ModeLaunchRequest(
    val launch: ModeLaunchInfo,
    val cwd: String?,
    val existingProof: String?,
    val store: ModeStore,
) {
    val owner: String get() = launch.owner
    val pid: Long? get() = launch.pid
    val modsOff: Boolean get() = launch.modsOff
    val modsOffNames: Set<String> get() = launch.modsOffNames
    val alive: Boolean get() = launch.alive
    fun suppresses(mode: String): Boolean = launch.suppresses(mode)
}
```

When splice composes the proof for a launch created on this daemon's own door, it asks modes that are on for every
head, in catalog order. Returning a string replaces the proof carried in the launch's local header; `null` leaves it
unchanged. A throwing mode is logged and leaves the proof unchanged.

### `ModeTurnObserver` — per-request turn observation

Implement `ModeTurnObserver` to observe admitted requests from start to settle. `begin` is called once per admitted
physical request for each observing mode that is on for the request's head and caller; it must return promptly and do
no I/O. Listener callbacks also must return promptly and must not do I/O; a throwing mode is logged without
disturbing the turn or other observers.

```kotlin
interface ModeTurnObserver {
    fun begin(request: ModeTurnRequest): ModeTurnListener? = null
}
data class ModeTurnIdentity(
    val sessionId: String?,
    val launchOwner: String?,
    val head: String?,
    val caller: ModeCaller?,
    val model: String?,
    val kind: ModeTurnKind,
)
data class ModeTurnRequest(
    val identity: ModeTurnIdentity,
    val headers: Map<String, List<String>>,
    val native: ModeNativePrincipal? = null,
    val launch: ModeLaunchInfo? = null,
    val store: ModeStore,
) {
    val sessionId: String? get() = identity.sessionId
    val launchOwner: String? get() = identity.launchOwner
    val head: String? get() = identity.head
    val caller: ModeCaller? get() = identity.caller
    val model: String? get() = identity.model
    val kind: ModeTurnKind get() = identity.kind
}
enum class ModeTurnKind { MESSAGES, NATIVE_CHAT }
interface ModeTurnListener {
    fun attempt(attempt: ModeUpstreamAttempt) {}
    fun settle(settle: ModeTurnSettle) {}
    fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {}
    fun onDisallowedToolCall(mode: DisallowedToolCallMode) {}
}
data class ModeUpstreamAttempt(val transport: ModeTransport, val status: Int?, val elapsedMs: Long)
enum class ModeTransport(val wire: String) { HTTP("http"), WS("ws") }
data class ModeTurnSettle(val outcome: ModeTurnOutcome, val usage: ModeUsage?)
enum class ModeTurnOutcome(val wire: String) { OK("ok"), STOPPED("stopped"), ERROR("error"), EMPTY("empty") }
data class ModeUsage(val input: Long, val output: Long, val cacheRead: Long, val cacheCreation: Long)
```

- `headers` carries every request-local `x-splice-*` header and Claude Code's `x-claude-code-session-id`,
  `x-claude-code-agent-id` and `x-claude-code-parent-agent-id`.
- `native` is present for a local native chat request and names the authenticated principal; `launch` is present for
  a known `launchOwner`.
- `attempt` runs for each upstream physical attempt as it ends, including failed connects and failover attempts;
  `status` is null when no HTTP response was received. `settle` runs once with the outcome and usage (`input` is
  inclusive of cache reads and writes), with `usage` null when not fully measured.
- `onToolSurfaceApplied` and `onDisallowedToolCall` report tool-surface policy shaping and denials for the turn.

### `ModeToolSurfaceProvider` — tool-surface policy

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
data class ModeToolSurface(val policy: ToolSurfacePolicy, val events: ToolSurfaceEventSink? = null)
```

`toolSurface` is called for requests of a mode that is on for the request's head and caller; return the policy for the
request or `null` to decline. The first non-null result in catalog order is enforced by splice. The call must be
cheap and must not do I/O; a throw is logged and treated as no policy.

`ToolSurfacePolicy` fields: `allow_tools` (null = unrestricted; empty = deny all), `deny_tools` (default empty),
`strip_disallowed_from_request` (default true), `max_tool_result_bytes` (default null), `compact_tool_results`
(default false), `disallowed_call_mode` (`REFUSE` default, or `RETURN_TOOL_ERROR`). Tool names match both bare and
`mcp__<server>__<tool>` forms. Splice strips disallowed declarations from provider requests, refuses or answers a
disallowed call with a tool error according to the mode, and filters MCP listings and calls. `events` receives
`onToolSurfaceApplied(ToolSurfaceTurnMetrics(policyDigest, declaredToolsCount, filteredToolsCount))` and
`onDisallowedToolCall(DisallowedToolCallMode)`; the turn's observer receives the same events.

### Generic example: one mode with all capabilities

```kotlin
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ExampleMode : Mode, ModeRawRoutes, ModeLaunchClaims, ModeTurnObserver, ModeToolSurfaceProvider {
    private val attempts = ConcurrentHashMap<String, Int>()

    override fun answer(call: ModeCall): ModeAnswer = ModeAnswer.Error("no tools")

    override val rawRoutes = listOf(
        ModeRawRoute("GET", "/api/example/stream/{name}") { request ->
            ModeRawResponse.Stream(
                status = 200,
                contentType = "application/x-ndjson",
                stream = ModeStream { sink, disconnect ->
                    val name = request.params["name"] ?: "unknown"
                    val launch = request.host.launch(request.query["owner"].orEmpty())
                    val line = buildJsonObject {
                        put("name", name)
                        put("alive", launch?.alive)
                    }
                    sink.write("$line\n".toByteArray())
                    sink.close()
                },
            )
        },
    )

    override fun claimLaunch(request: ModeLaunchRequest): String? =
        if (request.suppresses("example")) request.existingProof else "proof-${request.owner}"

    override fun begin(request: ModeTurnRequest): ModeTurnListener? =
        if (request.kind == ModeTurnKind.MESSAGES) {
            object : ModeTurnListener {
                override fun attempt(attempt: ModeUpstreamAttempt) {
                    val key = attempt.transport.wire
                    attempts.merge(key, 1, Int::plus) // in-memory only: callbacks do no I/O
                }
            }
        } else {
            null
        }

    override fun toolSurface(request: ModeSurfaceRequest): ModeToolSurface? =
        request.sessionId?.let {
            ModeToolSurface(
                ToolSurfacePolicy(
                    allowTools = listOf("read"),
                    disallowedCallMode = DisallowedToolCallMode.REFUSE,
                ),
            )
        }
}
```

## 4. `mode.toml` Manifest Reference

```toml
name = "myapp"
summary = "One-line summary shown in console and splice status."
server = "myapp"
handler = "com.example.myapp.MyAppMode"
tools = ["show_card"]
kind = "mcp"           # "door" (default) or "mcp"
on = false             # default false
on_for = ["desktop"]   # optional: only "desktop" is served today

[heads]
only = []              # empty = all heads; otherwise allowlist
off = []               # heads never offered this mode

[callers]
off = []               # any subset of "door", "head", "desktop"

[[resources]]          # kind = "mcp" only
uri = "ui://myapp/card"
name = "card"
mimeType = "text/html;profile=mcp-app"
file = "card.html"     # file under resources/; omit to answer via Mode.resource(uri)
_meta = { ui = { csp = { connectDomains = [], resourceDomains = [] } } }
```

### `kind = "door"` vs `kind = "mcp"` vs Request-Lifecycle-Only Modes

- **`door`**: Splice injects declared tools into requests and answers them inside the turn loop across Anthropic, Chat Completions, and Responses providers. The client never sees the tool calls. Starter template: `modes/template`.
- **`mcp`**: The daemon serves `initialize`, `tools/list`, `tools/call`, `resources/list`, and `resources/read` at `/mcp/<server>` (no child process). Terminal launches receive an `--mcp-config` file (unless `--strict-mcp-config` was passed); Claude Desktop receives a `desktop-mcp` stdio bridge entry in `claude_desktop_config.json`. Starter template: `modes/templateapp`.
- **Request-Lifecycle-Only (API-only, zero-UI, zero-tool) mode:** Set `tools = []` with `kind = "door"`, omit `tools/` and `resources/`, and wire `[hooks.<moment>]` (in-process via `ModeHooks` or via external `http`/`mcp` workers). This attaches pure lifecycle interception (`session_start`, `before_tool_call`, `after_tool_call`, `on_stop`, `request`, `response`) without adding tool schemas or UI chrome. Built-in example: `modes/gather`.
- **`on_for` validation findings (mode stays off):** `"door"` or `"head"` in `on_for`, naming a caller also in `[callers] off`, setting `on_for` beside `on = true`, or setting `on_for` beside a non-empty `[heads] only`.

## 5. MCP App `ui://` Pages & JSON-RPC `postMessage` Handshake

1. Declare the resource in `[[resources]]` with `mimeType = "text/html;profile=mcp-app"`.
2. Link the tool in `tools/<tool>.meta.json`:
   ```json
   { "ui": { "resourceUri": "ui://myapp/card" } }
   ```
3. Always return a useful plain-text `ModeAnswer.Text(...)` so clients that do not render MCP Apps still show a meaningful result.
4. Keep HTML self-contained (inline CSS/JS, no external origins; set `_meta.ui.csp` empty arrays). The host frames the page sandboxed and speaks JSON-RPC 2.0 over `window.parent.postMessage`:

```js
const send = (msg) => window.parent.postMessage(msg, "*");
let nextId = 1;
const pending = new Map();
const ask = (method, params) => new Promise((resolve, reject) => {
  const id = nextId++;
  pending.set(id, { resolve, reject });
  send({ jsonrpc: "2.0", id, method, params });
});

window.addEventListener("message", (event) => {
  if (event.source !== window.parent) return;
  const msg = event.data;
  if (!msg || msg.jsonrpc !== "2.0") return;
  // An answer names no method. The host numbers its own requests, so one of them can have the id of yours.
  if (msg.method === undefined) {
    const req = pending.get(msg.id);
    if (!req) return;
    pending.delete(msg.id);
    if (msg.error) req.reject(msg.error); else req.resolve(msg.result);
  } else if (msg.method === "ui/notifications/tool-input") {
    render(msg.params && msg.params.arguments);
  } else if (msg.method === "ping" && msg.id !== undefined) {
    send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
});

ask("ui/initialize", {
  protocolVersion: "2026-01-26",
  appInfo: { name: "myapp", version: "1" },
  appCapabilities: {},
}).then(() => send({ jsonrpc: "2.0", method: "ui/notifications/initialized" }));
```

## 6. Door Hooks (All 6 Moments & Workers)

```toml
[hooks]
order = 10                 # default 0; ties broken by mode name

[hooks.session_start]
timeout_s = 5              # 1 to 3600; default 30
on_failure = "closed"      # "open" (default) lets turn proceed; "closed" refuses turn

[hooks.request]
worker = { kind = "http", url = "http://127.0.0.1:9100/hook", auth_env = "HOOK_KEY" }

[hooks.before_tool_call]
worker = { kind = "mcp", server = "policy", tool = "check_input" }
```

| Moment | When it runs | Allowed answers (every moment also accepts `Pass` / `"pass"`) |
| --- | --- | --- |
| `session_start` | First turn of a session (recorded and replayed byte-for-byte on later turns until compaction) | `AddContext(text)` (`context`), `ChooseModel(model)` (`model`), `Refuse(reason)` (`refuse`) |
| `before_tool_call` | Before a harness or mode tool call runs | `Rewrite(body)` (`rewrite` input), `Refuse(reason)` (`refuse`) |
| `after_tool_call` | After a harness or mode tool call finishes | `Replace(text)` (`replace` text result), `Refuse(reason)` (`refuse`) |
| `on_stop` | Model stops without calling a tool | `Continue(text)` (`continue`), `Replace(text)` (`replace` final text), `Refuse(reason)` (`refuse`) |
| `request` | Whole request before sending to provider | `Rewrite(body)` (`rewrite`), `Refuse(reason)` (`refuse`) |
| `response` | Whole response before returning to client | `Rewrite(body)` (`rewrite`), `Refuse(reason)` (`refuse`) |

- **In-process:** omit `worker` and implement `ModeHooks` on your `Mode` class.
- **HTTP worker (`kind = "http"`):** POSTs `{ moment, session, body }` (with `Authorization: Bearer` when `auth_env` is set). Responds HTTP 200 JSONL with `{"type":"result","text":"{\"answer\":\"pass\"}"}` (inner JSON uses `answer`: `pass` | `context` | `model` | `refuse` | `rewrite` | `replace` | `continue` with `text` / `model` / `reason` / `body`).
- **MCP worker (`kind = "mcp"`):** calls `server`/`tool` on the MCP hub with `{ moment, session, body }`; tool result text holds the same inner JSON answer.

## 7. Optional pinned installs: `splice.toml` security and switching

```toml
[mods]
dir = "mods"               # optional; default mods/ beside splice.toml

[[mods.jar]]
name = "myapp-release"     # unique archive label (not the mode name)
path = "myapp.jar"         # relative to mods.dir, or absolute path
sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

[[mods.jar]]
name = "remote-release"
url = "https://downloads.example.org/splice/remote-1.0.jar"
sha256 = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"

[modes.myapp]              # keyed by manifest `name`, NOT [[mods.jar]] `name`
on = true                  # true / false; unset defers to manifest on / on_for
heads = { kimi = false }   # per-head overrides
server_routes = false      # expose Mode.serve at /server/mod/<name>/...
server_admin_only = false  # restrict server_routes to team-server admins
```

### Security & pinning rules

- Exactly one of `path` or `url`, plus a 64-hex-char `sha256`.
- Local paths: `mods.dir` cannot be a symlink or world-writable; relative paths cannot escape `mods.dir`; absolute paths outside `mods.dir` are anchored to their own parent directory (which cannot be a symlink or world-writable); JAR symlinks cannot escape their anchor directory.
- URL entries: direct HTTP(S) only, no embedded credentials, **no redirects**, **10 s** total download deadline. Verified bytes are cached atomically (0600) at `<state>/mod-<sha256>.jar`. A corrupted cache is a boot finding (delete the bad cache file to re-fetch). No auto-updates: bump `sha256` (and `url`) and restart.
- Trust model: SHA-256 verifies bytes, **not** safety. Both `splice check-config` and boot instantiate `Mode` providers with the daemon account's permissions.

### `server_taken` collision check & Desktop reload

- If you already have an MCP server with the same name as a mode's `server` (imported, in `~/.claude.json`, or in Desktop's `claude_desktop_config.json`), your server wins everywhere. `GET /api/modes` reports `"server_taken": true` and `splice status` prints `not served: your MCP server '<server>' has the name`. Rename yours to enable the mode.
- **Claude Desktop:** Desktop reads `claude_desktop_config.json` only at startup. Quit Claude Desktop completely and reopen it after adding, removing, or toggling an `mcp` mode.

## 8. Verification checklist for pinned installs

```bash
splice check-config        # verifies pins, JAR structure, manifests, hooks, and collisions
splice restart             # reloads splice.toml and loads pinned JARs
splice status              # confirms mode is active and has no server_taken collision
```

Inspect `GET /api/modes` on `http://127.0.0.1:3096` (Bearer management key) to confirm `name`, `kind`, `server`, `tools`, `resources`, `hooks`, `on`, `callers`, and `server_taken == false`.
