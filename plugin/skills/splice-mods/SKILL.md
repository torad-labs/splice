---
name: splice-mods
description: Author, configure, hook up, and verify Splice Mods (TypeScript Mods v2 via `splice mod install`) and Splice Modes (External JAR Modes via `[[mods.jar]]`, MCP tools, `ui://` MCP Apps, door hooks, and `/api/` or `/server/mod/` routes) without touching the Splice source repository. Use whenever creating a Splice mod, building a Splice mode, adding MCP tools or `ui://` views to Splice, wiring door hooks (`session_start`, `request`, `before_tool_call`, `after_tool_call`, `on_stop`, `response`), or debugging why a mod or mode is refused or not running.
---
<!-- splice-managed: splice-plugin -->

# Authoring Splice Mods and Modes

Build extensions for Splice **without modifying or rebuilding Splice itself**. Both TypeScript Mods v2 (`splice mod install`) and External JAR Modes (`[[mods.jar]]` in `splice.toml`) load externally into an installed Splice daemon.

---

## Step 0: Decision Matrix (MANDATORY FIRST STEP)

Pick the right extension mechanism **before** writing code:

| What you need to build | Use | Runs today? | Needs Splice source? |
| --- | --- | --- | --- |
| Observe sessions and turns, store per-mod state, log telemetry, or trigger external side effects | **Path A: TypeScript Mod v2** (`splice mod install`) | Yes (observe-only) | No |
| Give models tools, draw MCP App `ui://` pages in Claude Desktop, intercept/rewrite door turns (`session_start`, `before_tool_call`, `after_tool_call`, `on_stop`, `request`, `response`), or serve `/api/` or `/server/mod/` routes | **Path B: External JAR Mode** (`[[mods.jar]]`) | Yes | No (compile against installed `splice.jar`) |
| Expose MCP tools and/or `ui://` MCP Apps from an existing Bun/Node/Python/Rust CLI without a JVM build | **Path C: Standard MCP Server** (registered in Claude / Desktop / Splice MCP hub) | Yes | No |

> **CRITICAL WARNING — What TypeScript Mods v2 REFUSES at load today**
>
> TypeScript Mods v2 (Phase 1) is **observe-only**. Splice **refuses at load** all of the following:
>
> - `mod.json` declarations: `pages`, `commands`, `tools`, `views` (reported as `declared but not served yet`)
> - Event handlers: `sessions.list`, `ui.render`, `command.run`, `http.request`, `launch.prepare`
> - Handle calls: `$.sessions.invalidate()` (also throws if called), `$.ui`, `$.ui.respond()`
> - Turn mutations: handler return values and modified events passed to `next(e)` have **no effect** on any turn
>
> **Do NOT build tools, UI pages, rows, commands, or request rewriters as a TS Mod v2 expecting them to serve, and NEVER mock a fake Mods v2 host in tests to hide capabilities that the real Splice daemon refuses.** If you need tools, `ui://` views, door hooks, or HTTP routes inside Splice, use **Path B (External JAR Mode)** or **Path C (Standard MCP Server)**.

---

## Path A: TypeScript Mod v2 (Observe-Only)

Detailed API, fields, limits, and exact refusal messages: [references/ts-mod-v2.md](references/ts-mod-v2.md).
TypeScript contract declarations: [references/contract.ts](references/contract.ts).

### 1. Required folder layout

```text
my-mod/
  .splice-mod/
    mod.json          # manifest (required)
  hooks/
    hooks.json        # { "modules": ["./register.ts"] }
    register.ts       # export const register: Register = (on) => { ... }
  types/
    contract.ts       # optional local copy of references/contract.ts
```

- `hooks/` sits at the mod root beside `.splice-mod/`, never inside `.splice-mod/`.
- `name` in `mod.json` must match `[a-z][a-z0-9]*` (lowercase letters and digits only, max 40 chars; e.g., `turnwatch`, NOT `turn-watch`).
- `capabilities` in `mod.json` is an **install-time disclosure** shown to the user, **not a permission wall**. Splice serves whatever events you register regardless of `capabilities`.

### 2. Minimal `.splice-mod/mod.json` and `hooks/hooks.json`

```json
{
  "name": "turnwatch",
  "version": "0.1.0",
  "description": "Records turn counts and token usage per session.",
  "capabilities": ["watch-sessions", "watch-turns"]
}
```

```json
{
  "modules": ["./register.ts"]
}
```

### 3. Write `hooks/register.ts`

```ts
import type { Register } from "../types/contract.ts";

export const register: Register = (on) => {
  on("session.start", async ($, e, next) => {
    $.log(`session ${e.session} started in ${e.cwd} (seenBefore=${e.seenBefore})`);
    await next(e);
  });

  on("turn.complete", async ($, e, next) => {
    const key = e.session ?? "unattributed";
    const count = ((await $.store.get(key)) as number | undefined) ?? 0;
    await $.store.set(key, count + 1);
    $.log(`turn ${e.turn}: model=${e.model} outcome=${e.outcome} in=${e.usage.input} out=${e.usage.output}`);
    await next(e);
  }).catch(async ($, e, next) => {
    $.log(`handler error: ${e.error.message}`);
    await next(e);
  });
};
```

- **Types only:** `import type { Register } from ...` is erased by Bun at runtime. Either point `import type` at the installed skill's `references/contract.ts` or copy `references/contract.ts` inside your mod folder for standalone `tsc`/IDE typechecking.
- **Import confinement:** At runtime, a mod may import **only** files inside its own folder (including its own `node_modules`) and Bun built-ins (`bun:`, `node:`). Any relative escape (`../` leaving the mod root), symlink, `tsconfig.json` alias, parent `node_modules`, or `file:` URL fails load.
- **Served events:** `mod.start`, `mod.stop`, `session.start`, `session.end`, `turn.start`, `request.send`, `stream.event`, `tool.call` (filter `{ server?, tool? }`), `response.receive`, `turn.complete`. Turn events carry metadata only (never prompt/response bodies or tool arguments).
- **Served `$` handle:** `$.store` (`get`, `set`, `delete`, `list`), `$.clock` (`now`, `after`), `$.log`, `$.sessions.list()`.
- **Labels & opt-out:** Launch sessions with `SPLICE_LABEL_<KEY>=<value>` (arrives lowercased in `e.labels`) or `SPLICE_MODS_OFF=1` / `SPLICE_MODS_OFF=<name1>,<name2>`.

### 4. Install and verify against the live daemon (MANDATORY)

Bun must be installed (`https://bun.sh`; override with `SPLICE_BUN=/path/to/bun`).

```bash
# Development: --link reads your folder directly on each start (not hash-checked)
splice mod install ./my-mod --link

# Distribution: copies files into Splice state and records SHA-256 hashes
splice mod install ./my-mod

# Live verification (required before declaring the mod hooked up)
splice mod list
```

Check every item in `splice mod list` (and optionally `GET /api/mods` on `http://127.0.0.1:3096` with the management key from `~/.splice/state/mgmt-key`):

1. State is `running` (not `failed`, `restarting`, or `stuck`).
2. `dropped events: 0` and no `last handler error`.
3. No unexpected `is not served yet` / `declared but not served yet` notices beyond the standard observe-only notice and the three always-printed handle notices (`$.ui`, `$.sessions.invalidate`, `$.ui.respond`).
4. Inspect `<logs>/mods/<name>.log` (default `~/.splice/logs/mods/<name>.log`) after running a real turn to confirm your handlers fired cleanly.

---

## Path B: External JAR Mode (`[[mods.jar]]`)

Detailed JAR spec, `Mode` / `ModeHooks` / `ModeSession` contracts, MCP App `ui://` handshake, hooks wire format, and security rules: [references/external-jar-mode.md](references/external-jar-mode.md).

Use an External JAR Mode when you need **tools**, **MCP App `ui://` views**, **door hooks** (`session_start`, `before_tool_call`, `after_tool_call`, `on_stop`, `request`, `response`), **management routes under `/api/`**, or **team-server routes under `/server/mod/<name>/...`**.

### 1. Required JAR layout

```text
my-mode.jar
  splice-modes/
    index                                 # one mode folder name per line (e.g. "mymode")
    mymode/
      mode.toml                           # manifest
      prompt.md                           # optional model guidance / MCP server instructions
      tools/
        <tool>.json                       # JSON Schema with "type": "object"
        <tool>.md                         # tool description for the model
        <tool>.meta.json                  # optional _meta (e.g. ui.resourceUri)
      resources/
        <page>.html                       # optional static ui:// MCP App resource
  META-INF/
    services/
      splice.modes.api.Mode               # FQCN of your Mode implementation
  com/example/mymode/MyMode.class         # compiled Kotlin/Java classes (public no-arg ctor)
```

### 2. Compile against the installed `splice.jar` (NO Splice source needed)

Point your Gradle (or Maven) build at the installed `splice.jar` (`~/.local/share/splice/splice.jar` or `$SPLICE_JAR`) as a `compileOnly` dependency on JDK 21:

```kotlin
// build.gradle.kts (standalone project, outside Splice)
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

- **Classpath rules:** Splice loads each pinned JAR with a parent-first `ModJarClassLoader`. The daemon's classpath always wins (`splice.modes.api.*`, `kotlinx.serialization.json.*`, Kotlin stdlib). **Never** bundle entries under `splice/core/` or `splice/modes/api/`, and **never** use a manifest `Class-Path` entry. Max 32 MiB on disk, 64 MiB expanded.
- **Handler contract:** Implement `splice.modes.api.Mode` (and `splice.modes.api.ModeHooks` for in-process door hooks) with a public no-argument constructor. Note that `ModeSession.caller` is **nullable** (`ModeCaller?`) since Splice 0.7.0.

### 3. Choose `kind` and configure `mode.toml`

- `kind = "door"` (default): Splice answers tool calls inside the turn across Anthropic, Chat Completions, and Responses providers; the client never sees the call.
- `kind = "mcp"`: The daemon serves an MCP server at `/mcp/<server>` (no child process). Clients see tools as `mcp__<server>__<tool>` and draw `ui://` MCP Apps listed in `[[resources]]` and linked via `tools/<tool>.meta.json`. Use `on_for = ["desktop"]` for Desktop-only UI modes.

### 4. Pin in `splice.toml` and verify live (MANDATORY)

Compute the exact SHA-256 of your JAR (`sha256sum my-mode.jar` or `shasum -a 256 my-mode.jar`), place it under `~/.config/splice/mods/` (or set `[mods] dir`), and add to `~/.config/splice/splice.toml`:

```toml
[[mods.jar]]
name = "mymode-release"
path = "my-mode.jar"
sha256 = "<64-hex-sha256>"

[modes.mymode]
on = true
```

Then validate, restart, and verify against the live daemon:

```bash
splice check-config          # validates pin, JAR layout, manifest, tools, hooks, and collisions
splice restart               # loads the pinned JAR into the running daemon
splice status                # verify the mode is listed and NOT marked "not served: your MCP server '...' has the name"
```

Also check `GET /api/modes` (with management key): verify your mode appears, `server_taken` is `false` (for `kind = "mcp"`), and `on` / `callers` match your intent.

> **Claude Desktop reload rule:** Splice updates Desktop's `claude_desktop_config.json` automatically for enabled `kind = "mcp"` modes (via the `desktop-mcp` stdio bridge), but Claude Desktop reads that file **only at launch**. Fully quit Claude Desktop and reopen it to pick up added, removed, or toggled MCP modes.

---

## Path C: Standard MCP Server (Non-JVM Tools & `ui://` Apps)

If you already have a Bun, Node, Python, or Rust server and only need tools or `ui://` MCP Apps without intercepting Splice's door turns:

1. Build a standard MCP server (stdio or Streamable HTTP).
2. Register it in `~/.claude.json` or Claude Desktop's `claude_desktop_config.json`, or import/sync it across harnesses via `splice mcp import` and `splice mcp sync`.
3. Do **not** wrap it as a TypeScript Mod v2 (TS Mods v2 does not serve MCP tools yet).

---

## Hard Rules & Anti-Patterns

1. **Zero Splice source edits per mod or mode.** Never patch Splice's repo to register a personal or third-party mod/mode. Use TS Mods v2 or `[[mods.jar]]`.
2. **Never mock away host refusals.** Do not write tests against a fake Mods v2 host that pretends `tools`, `ui.render`, `sessions.list`, or request rewriting work in Phase 1.
3. **Never confuse `capabilities` with a sandbox or permission wall.** In `mod.json`, `capabilities` are install-time user disclosures only. Neither TS mods nor external JARs are sandboxed; both run with the user/daemon account's permissions.
4. **Never trust `ModeSession.caller` or `_meta.ui.visibility` for authorization.** `X-Splice-Caller` is client-supplied, and hosts may forward app calls to model-only tools. Enforce real authorization where the action lives.
5. **Never skip live daemon verification.** A mod/mode is not wired up until `splice mod list` + `GET /api/mods` (Path A) or `splice check-config` + `splice restart` + `splice status` + `GET /api/modes` (Path B) confirm it is running cleanly with zero errors or `server_taken` collisions.
