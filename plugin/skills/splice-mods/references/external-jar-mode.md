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
    kotlin("jvm") version "2.1.20"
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
- `routes`: `ModeRoute(method, path, ModeRouteHandler { req: ModeRequest -> ModeResponse(status, body) })`. Mounted under `/api/` behind the management key; colliding with any Splice or other mode route refuses boot.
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
- **`on_for` validation findings (refuse boot):** `"door"` or `"head"` in `on_for`, naming a caller also in `[callers] off`, setting `on_for` beside `on = true`, or setting `on_for` beside a non-empty `[heads] only`.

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
  const msg = event.data;
  if (!msg || msg.jsonrpc !== "2.0") return;
  if (msg.id !== undefined && pending.has(msg.id)) {
    const req = pending.get(msg.id);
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
