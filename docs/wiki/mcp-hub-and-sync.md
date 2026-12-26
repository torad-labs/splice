[README](../../README.md) · [Wiki Home](README.md)

# Shared MCP Hub, User Import & Multi-Harness Sync

splice runs each stdio MCP server once and serves it to every Claude Code session, instead of one copy per session. You can also opt in to bringing the MCP servers you already set up in other apps into one splice registry, and splice keeps Claude Desktop, Antigravity (`agy`) and Codex in step with it.

[Shared hosting](#shared-mcp-hosting) · [Hub topology](#the-hub-front-and-holders) · [Settings](#mcp-servers-in-settings) · [Import](#import-your-existing-mcp-servers) · [Sync](#sync-to-other-harnesses) · [Commands](#the-splice-mcp-commands) · [Auto-sync and pruning](#automatic-sync-and-safe-pruning) · [Security boundaries](#security-boundaries) · [Console](#in-the-console)

## At a glance

| You want to | Do this |
| --- | --- |
| Share servers across sessions (the default) | Nothing; `[daemon] mcp_share` absent or `true` |
| Give every session its own copies | `[daemon] mcp_share = false`, or Settings → MCP servers → **Server instances** → Per session |
| Keep one server per session | `[daemon] mcp_hosting_exclude = ["name"]` |
| Turn hosting off entirely | `[daemon] mcp_hosting = false` |
| See what is hosted and why | `GET /api/mcp`, or Settings → MCP servers |
| See what sharing saves | Settings → MCP servers, or `GET /api/mcp/memory` |
| Check whether the hub is on | `GET /health` on the control port: `mcpHub` is `on` or `off`, and `mcpHubOffReason` says why |
| Move every app's servers to splice and connect every app | `splice mcp move`, Settings → MCP servers → **Move all to Splice**, or a yes in `splice setup` |
| Bring servers in from Claude Code, Desktop, agy or Codex | `splice mcp import` (opt-in) |
| Push splice's servers to agy, Codex or Desktop | `splice mcp sync --to agy,codex` (opt-in) |
| See what is synced and what could be imported | `splice mcp status` |
| Let agents in agy and Codex message their peers | Nothing extra: `splice mcp sync` writes the `splice-peers` server ([details](#the-splice-peers-server-on-agy-codex-and-claude)) |
| Understand who can call a hosted server | [Security boundaries](#security-boundaries) |

## Shared MCP hosting

Every Claude Code session normally starts its own copy of every stdio MCP server in its config. splice starts each such server once and serves it to every session over Streamable HTTP on loopback. Each head's `.claude.json` is rewritten to point at the hosted URL; your own config file is never edited.

Where the server runs depends on whether the MCP hub is on:

| | Without the hub | With the hub |
| --- | --- | --- |
| Where a shared server runs | In the daemon | In its own holder (`splice-mcp-holder`) under `app-mcp.slice`, outside the daemon |
| What sessions connect to | The daemon's control port | The hub's front (`splice-mcp-front`) |

### What gets hosted and what doesn't

| A server whose launch line… | Is |
| --- | --- |
| Names a client working directory, a relative path, a location flag such as `--root`, an existing absolute directory, or `${VAR}` | Launched per session; the reason is on `/api/mcp` |
| Names only a bare file name such as `server.js` | Hosted (a bare file name is not a path) |
| Is `http`, `sse` or `ws` | Passed through untouched |
| Is listed in `mcp_hosting_exclude` | Launched per session |

A **relative path** here is one that starts with `./` or `../`, or contains a slash and is not an absolute path, an npm `@scope/name`, a URL or a flag.

A hosted server runs in your home directory unless its [installed service](#install-name) specifies a fixed `cwd`. A [trusted project's own record](#a-projects-own-servers) runs in its project folder. A client or project `.mcp.json` entry of the same name does not inherit either exception. One that reads its working directory without naming it (`mcp-server-git` with no `--repository`) belongs in `mcp_hosting_exclude`.

### Lifecycle and limits

- Hosted servers start on first use. One with no open notification stream and no request for `mcpIdleTimeoutMs` (30 minutes by default) is closed at the next idle sweep.
- When a new server would exceed `mcpMaxServers` under `[defaults]` (32 by default, or `SPLICE_MCP_MAX_SERVERS`), the longest-idle server without an open stream is evicted. If every server is busy, the new one is refused with "MCP host at capacity".
- A forwarded request that gets no answer within `mcpRequestTimeoutMs` (30 minutes by default) fails in words, and splice tells the server to cancel it. A server that cannot answer its initialize handshake within `mcpInitializeTimeoutMs` (60 seconds by default) is not hostable.
- Each entry splice writes for Claude Code carries the same time as its `timeout`, so Claude Code waits as long as splice does instead of giving up after 60 seconds. It ends the whole call at that time, even one that still reports progress. An entry is written at launch, so a new value reaches a running session after its next launch.
- A long tool call does not look stalled to its client: splice begins the answer as an event stream while the tool still works, and sends a sign of life every 15 seconds. A client that takes only JSON gets one JSON answer at the end.
- One answer from a hosted server can be up to 64 MiB. A larger one fails that call alone.
- A crash fails pending calls; the next call restarts the server. A child that lived under 30 seconds counts as a crash. One crash respawns at once. Two in a row start a wait of five seconds that doubles (5, 10, 20, 40) to a cap of 60 seconds, and calls during the wait fail with "hosted MCP server 'name' keeps crashing (N times); next restart in S s".
- Settings' **Test** (`POST /api/mcp/<name>/test`) starts the server if it is not running, initializes it as a client would, and waits up to 10 seconds for its tool list. It answers `{ok, started, round_trip_ms, tools?, error?, kind?}`, where `kind` is `timeout`, `spawn`, `unshared` or `other`.

```toml
[daemon]
mcp_hosting = false            # turn hosting off: every session launches its own servers
mcp_hosting_exclude = ["name"] # keep named servers per session
```

### Which config files it reads

Hosting reads top-level servers from your global `~/.claude.json` and rewrites them only in each sharing head's own copy; project and plugin files are never changed.

Each launch also gets a `--mcp-config` file from splice:

- A plain `claude` reaches the shared servers through `wrapped-mcp-<command>.json`.
- `claude` on the door gets the hub's addresses the same way, and so does each session of Claude Desktop's Code tab: its launcher asks the daemon for them, and starts Claude Code with its own servers when the daemon does not answer within 3 seconds. A session started with `--strict-mcp-config`, `--bare`, `--safe-mode`, or `--setting-sources` without `user` gets none.
- With the hub on, a launch's own file carries the hub's addresses. These replace same-named project servers and can stand in for a plugin's own MCP.

`/api/mcp`'s `sources` section also lists the other four places a server can be declared on this machine: a project-scoped override inside `.claude.json`, a repo's own `.mcp.json`, and a plugin's own `.mcp.json` or inline `plugin.json`. That way you can see what is not hosted and why. splice does not rewrite those kinds in any head's file; only a hub launch's `--mcp-config` file routes them through the hub.

### Defaults and restarts

The shared-server limit and the activity-edge setting belong under `[defaults]`:

```toml
[defaults]
mcpMaxServers = "64"
messageEdges = "false"
```

An edit to `splice.toml` is read when the daemon starts, so it applies after `splice restart`. The four host knobs below are also live: `PATCH /api/config` (which the console's Settings uses) changes them in a running daemon with no restart. A new `mcpMaxServers` governs the next spawn, a new request or handshake budget the next request or start, and a shorter idle timeout the next idle sweep. Nothing already stopped comes back. The answer lists any knob that does need a restart under `restart_required`; of these, only `mcpSlice` does.

Related host knobs (all under `[defaults]`, see [Configuration Reference](configuration-reference.md#serving-knobs-in-defaults-and-override-tables)):

| Knob | Default | Env | What it does |
| --- | --- | --- | --- |
| `mcpMaxServers` | 32 | `SPLICE_MCP_MAX_SERVERS` | Most hosted MCP server processes at once |
| `mcpIdleTimeoutMs` | 1800000 | `SPLICE_MCP_IDLE_TIMEOUT_MS` | Idle time before a hosted server with no open stream is closed |
| `mcpRequestTimeoutMs` | 1800000 | `SPLICE_MCP_REQUEST_TIMEOUT_MS` | How long one forwarded request may wait, in splice and in Claude Code |
| `mcpInitializeTimeoutMs` | 60000 | `SPLICE_MCP_INITIALIZE_TIMEOUT_MS` | The child's initialize handshake budget |
| `mcpSlice` | `app-mcp.slice` | `SPLICE_MCP_SLICE` | The systemd slice hosted servers are spawned into (restart) |

The knobs are daemon-wide: a per-head override of them has no effect. With the hub on, the daemon's idle sweep applies the same `mcpIdleTimeoutMs` to holders: one that no session has called within it is retired.

## The hub: front and holders

The hub keeps every session's MCP connection alive through a daemon restart or upgrade. Two small native processes sit beside the daemon and outlive it:

- **`splice-mcp-front`** holds the MCP port (loopback `127.0.0.1:3095`) and every session's stream, checks the session's bearer, and routes each call to the right holder.
- **`splice-mcp-holder`**, one per server, joins the server's stdin and stdout to a socket in splice's state folder.

The daemon plans the servers, starts holders and tells the front where they are; it is not in the path of a tool call.

```mermaid
flowchart LR
  subgraph Sessions
    A[Claude Code session]
    B[Claude Code session]
  end
  subgraph systemd["systemd --user"]
    S[splice-mcp-front.socket<br/>127.0.0.1:3095] --> F[splice-mcp-front]
    subgraph slice[app-mcp.slice]
      H1[splice-mcp-holder] --> M1[stdio MCP server]
      H2[splice-mcp-holder] --> M2[stdio MCP server]
    end
  end
  D[spliced daemon<br/>control port 3096]
  A -->|Streamable HTTP + MCP bearer| S
  B --> S
  F -->|Unix socket| H1
  F -->|Unix socket| H2
  F -.->|/api/mcp/hub/* callbacks| D
  D -.->|plans servers, starts holders| slice
```

| Event | What happens |
| --- | --- |
| splice upgrade or daemon restart | Front and holders keep running; sessions' streams and each server's state are untouched. A call that needs a holder that doesn't exist yet waits at the front for the new daemon |
| `splice upgrade` | Swaps the new `splice-mcp-front` and `splice-mcp-holder` programs in beside the jar (both or neither, by rename, so a running one keeps its own file) and then reloads a running front with `USR2` over splice's own units, never a restart. Over a unit you own, the reload is printed for you to apply. The units themselves are not touched |
| Daemon crash | Treated like an unplanned upgrade; front and holders carry on |
| Front crash | systemd restarts it on the same socket, so connects queue rather than fail; only calls in flight fail, each in words |
| A server crashes | It restarts on the next call. A per-session copy's session is told in that call's result that the server's state was lost |

### Where the hub runs

The daemon decides at boot, logging the first check that fails:

1. A Linux x86-64 machine (the front and holder are Linux x86-64 binaries).
2. Both `splice-mcp-front` and `splice-mcp-holder` present and executable beside `splice.jar`.
3. A reachable `systemd --user` (`running` or `degraded`), since every holder starts in its own scope.

Anywhere a check fails, including macOS, the daemon hosts MCP in-process as before the hub, and logs `[mcp-hub] <reason>; MCP servers stay hosted in the daemon`. `GET /health` reports the verdict as `mcpHub` (`on` or `off`) with the reason in `mcpHubOffReason`. A daemon that does run the hub logs `[mcp-hub] on: holders run from <folder>`. There is no launchd equivalent. A launch offers hub addresses only after a front has run on the machine (its `front.json` exists) and while a front answers. When it doesn't answer, the session starts its own servers and the launch says so in one line.

### systemd units

| Unit | What it is |
| --- | --- |
| `splice-mcp-front.socket` | Holds `127.0.0.1:3095` so connects queue across a front restart |
| `splice-mcp-front.service` | Runs the front with `--hub` and `--control-port` from `~/.config/splice/mcp-front.env`; it runs in `app-mcp.slice` with `MemoryMax=128M`, `Restart=always`, `RestartSec=1` and no start-rate limit, and `UMask=0077` so anything it writes is owner-only; `ExecReload` sends `USR2` for an in-place handoff |
| `app-mcp.slice` | The memory-capped slice for the front, the holders and their servers (`MemoryHigh=12G`, `MemoryMax=16G`, `MemorySwapMax=4G`) |

The slice caps memory; it is not a sandbox. A hosted server runs as you (see [Security boundaries](#security-boundaries)).

These are splice-owned units in `~/.local/share/systemd/user`, replaced by every `splice install --all` on Linux. A unit of the same name in `~/.config/systemd/user` overrides splice's, and setup and upgrade then leave the hub to that unit's owner. `splice setup` with MCP sharing on enables and starts `splice-mcp-front.socket` over splice's own hub units. See [Disk and privacy](disk-and-privacy.md#settings-and-statistics) for the hub's state files and [CLI reference](cli-reference.md#optional-linux-x86-64-mcp-binaries) for the binaries' arguments.

## MCP servers in Settings

Whether sessions share MCP servers is your choice, kept as `[daemon] mcp_share` in `splice.toml`:

| `mcp_share` | Effect |
| --- | --- |
| absent or `true` | Each server that can be shared runs as one copy for every session |
| `false` | Every session starts its own copy |

`splice setup` asks "Share MCP servers between sessions? It uses less memory." once, when the key is not set yet; without a terminal it answers yes. In the console, Settings → **MCP servers** changes it with **Server instances**: Shared or Per session. The change reaches new sessions with no restart.

Below the choice, Settings measures the MCP servers running on this machine:

- The section's figures compare the memory the servers' copies take **now** against what one **shared** copy of each would take.
- **Not shareable** lists each server that runs per session or per project, with the reason (for example "Starts in its own folder", "A different folder in each project", "Keeps one session's work", "A different value in each session").
- The four host knobs as step pickers: **Stop idle servers after** (5 minutes, 15 minutes, 30 minutes, 1 hour), **Max running servers** (8, 16, 32, 64), **Request timeout** (5 minutes, 15 minutes, 30 minutes, 1 hour) and **Startup timeout** (30 seconds, 1 minute, 2 minutes). Only **Stop idle servers after** sits on the MCP servers page; the other three are under Settings → **Advanced**, in a group named MCP servers.
- **One place for every MCP server**, **Connected harnesses** and **User MCP servers** (see [the console's import and sync rows](#in-the-console)).

The same figures come from `GET /api/mcp/memory`, which takes the management key:

| Field (per entry under `servers`) | Meaning |
| --- | --- |
| `class`, `why` | How the hub runs it and the reason it is per session |
| `copies` | How many copies run now |
| `bytes_now` | The copies' proportional set size, or their resident size where that cannot be read |
| `bytes_if_shared` | What one shared copy would take |
| `held_by` | The sessions holding it, as `{session_id, name}` |

A session counts, one of Claude Desktop's Code tab included, when one of its own copies runs, or when the MCP hub has bound it to the server's shared holder.

## Import your existing MCP servers

splice can bring the MCP servers you already set up in other apps into one registry it hosts and syncs. It is **opt-in**: nothing is imported unless you run an import, from the CLI, the console, `splice setup`, or the installer's question.

### Move everything in one step

`splice mcp move` takes in every server your apps have and splice does not, then connects every app on this machine, so each server that can be shared runs once for all of them. **Move all to Splice** in the console does the same, and so does a yes in `splice setup` or to the installer's question.

- `~/.claude.json` is left as you wrote it: splice reads its servers from there and gives every session it starts the shared address instead.
- agy's and Codex's files are backed up before they are written ([undo](#undoing-a-sync)).
- An app keeps its own server where splice already has another by the same name. The console names each one kept.
- Claude Desktop keeps its own connectors.
- Running sessions keep the servers they started with. New ones use the shared ones.

### Import sources

| Source | File read (read-only) |
| --- | --- |
| Claude Code (`claude-code`, alias `claude`) | `~/.claude.json` `mcpServers` |
| Claude Desktop (`claude-desktop`, alias `desktop`) | `claude_desktop_config.json`: Linux `$XDG_CONFIG_HOME/Claude/` or `~/.config/Claude/`; macOS `~/Library/Application Support/Claude/`; Windows `%APPDATA%\Claude\` |
| Antigravity (`agy`, alias `antigravity`) | `~/.gemini/config/mcp_config.json` |
| Codex (`codex`) | `$CODEX_HOME/config.toml` or `~/.codex/config.toml`, `[mcp_servers.<name>]` |

- Disabled entries are skipped, and so are splice's own loopback entries, so a sync never re-imports itself.
- On a duplicate name, the first source wins, in the order above.
- Imported servers join `~/.claude.json`'s in what splice gives every Claude Code session and every synced harness. On a name clash the order is the installed service first, then `~/.claude.json`, then the registry: a server you declared in `~/.claude.json` hides an imported one of the same name.

```bash
splice mcp status                                  # servers, connected and detected harnesses, what can be imported
splice mcp status --json                           # keys: servers, connected_harnesses, detected_harnesses, available_to_import
splice mcp import                                  # every source
splice mcp import --from claude-desktop,agy        # some sources
splice mcp import --server exa --server github     # pick servers by name
```

`splice mcp` is not listed in `splice --help`, but every verb above works. Bare `splice mcp` is a usage error.

The registry is `~/.splice/state/mcp-registry.json` (owner-only), with backups under `~/.splice/state/mcp-registry-backups/`. It may hold HTTP auth headers or environment values. A registry splice cannot read is never overwritten.

### In `splice setup`

Interactive setup asks "Move all your MCP servers to Splice, so each runs once for every app?" (default No), naming how many there are and which apps they come from. After a no it asks which detected harnesses to sync. It stays silent without a terminal, and when there is nothing to move and neither agy nor Codex is detected. `splice setup --update` offers it again when agy or Codex is installed and not synced. `install.sh` asks the same question when it updates an existing setup and there is something to move; without a terminal it prints the command instead.

## Sync to other harnesses

`splice mcp sync` publishes the registry, plus `~/.claude.json`'s servers and registered services, to the harnesses you choose:

```bash
splice mcp sync --to agy,codex     # these harnesses
splice mcp sync --to all           # every harness
splice mcp sync --import           # import everything discovered first, then sync
splice mcp sync                    # the harnesses already connected, else the ones detected here
```

`--to` takes `claude` (aliases `claude-code`, `claude-desktop`), `agy` (alias `antigravity`), `codex`, or `all`. It exits 1 if any harness failed. A successful sync **remembers** that harness as connected in `mcp-registry.json`, and that is what turns on [automatic sync](#automatic-sync-and-safe-pruning).

| Harness | What sync writes |
| --- | --- |
| `claude` | Claude Code sessions load Splice MCP servers through splice's launch overlay. Each Claude Desktop gateway profile (`Claude-3p`, and each folder beside it for a second Desktop) is given them by name in its `claude_desktop_config.json`, for Desktop's chats and projects, beside your own connectors. A profile Desktop has not made is not created |
| `agy` | `~/.gemini/config/mcp_config.json`, in agy's own shape. Keeps unrelated keys and the servers you wrote. Backs up first to `~/.splice/state/mcp-sync-backups/`; writes owner-only. Refuses to overwrite a malformed file. Tracks the names it manages in `~/.splice/state/agy-mcp-managed.json` |
| `codex` | Through Codex's config API when its app-server is reachable, else directly into `config.toml` `[mcp_servers.<name>]` (HTTP headers go to `http_headers`). Keeps other sections and per-server restriction keys. Backs up to `~/.splice/state/native-codex-config-backups/` |

If splice cannot read an existing sharing configuration, sync stops before writing any harness file. Fix the configuration and sync again. For Codex, only an unavailable app-server permits a direct file edit. A failed read, write or reload on an established connection is reported as a failure, not retried through the file writer.

Servers splice hosts are written to agy and Codex as loopback `http://127.0.0.1:<port>/mcp/<name>` entries carrying an MCP-scoped bearer header.

agy counts as installed only when `agy` is an executable on `PATH`, or `~/.gemini/antigravity` or `~/.gemini/antigravity-cli` exists. A Gemini CLI `~/.gemini` alone does not count.

`splice doctor` shows agy and Codex rows "not synced with Splice MCP" when they are installed and not synced, with the fix `splice setup --update`.

### Claude Desktop gets splice's servers through a stdio bridge

Claude Desktop's chats and projects read MCP servers only from the gateway profile's `claude_desktop_config.json`. splice gives them every server of yours (imported, in `~/.claude.json`, or a registered service) and each [mcp mode](modes-and-extensions.md#an-mcp-mode) offered to Desktop, beside the connectors copied from your usual Desktop:

- Each becomes an entry whose `command` is `~/.splice/state/desktop-mcp` and whose `args` is `[<name>]`. The entry holds no address, header, command or key of the server's. For a server the daemon answers itself (an mcp mode), that program is a small Perl relay to the daemon. For any other, or where Perl is missing or the daemon does not answer, it runs `splice mcp stdio <name>`, a Java bridge.
- splice keeps its own entries current at every sync and takes them out when the server is gone. An entry you wrote yourself, or changed in any way, is yours: it stays as it is and its name is not bridged. Entries copied from your usual Desktop may hold URLs or credentials, as they do there.
- To keep a server out of Desktop, name it in `splice.toml` and run `splice mcp sync --to claude`. It stays in Claude Code, agy and Codex:

  ```toml
  [desktop]
  mcp_exclude = ["name"]
  ```
- A WebSocket server (`"type": "ws"`) is left out: the bridge doesn't speak it.

Desktop starts two processes for each server, for the whole app rather than one for each chat. The Java bridge takes about 80 MB each, so a server costs about 165 MB while Desktop is open, and five cost about 0.8 GB. An mcp mode's relay takes about 3.5 MB each.

A server you have in several places is still one in a session:

| Session | What happens |
| --- | --- |
| Code tab, on Claude Code | Desktop hands its servers to Claude Code, which keeps one server for a name and one tool for each of its names. Desktop's copy answers, also over one your project declares under the same name; exclude the server from Desktop if a project's must win |
| Code tab, on Gemini | `agy` starts the servers in its own `mcp_config.json`. `seatd` and `splice desktop acp` don't hand it another by such a name |
| Chat, on Gemini | The chat brings Desktop's servers, and splice runs `agy` without its own |

This runs at `splice desktop on`, each time the daemon publishes the Desktop configuration, and at `splice mcp sync --to claude`. Desktop reads the file only when it starts. `splice desktop` and `splice doctor` list the servers in it, and say so when they changed since Desktop last started: quit the whole app and reopen it. See [Claude Desktop](claude-desktop.md).

#### What the bridge does

`splice mcp stdio <name>` is what Desktop runs for a bridge entry the relay does not carry. It finds the server when it starts, from the same servers and the same plan every other harness gets, so a change reaches Desktop at its next start without a sync:

- A server splice hosts is reached at `/mcp/<name>` with the MCP access key. A server the daemon answers itself for Desktop (an MCP-kind mode, see [Modes and extensions](modes-and-extensions.md)) is reached at the daemon's own `/mcp/<name>` with Desktop named as the caller. A server of yours with the same name is yours, and is reached as before.
- A server you reach at an http(s) URL is reached at that URL with the headers you gave it. `${VAR}` and `${VAR:-default}` in the URL and header values are filled from the bridge's environment, as Claude Code does. A server of type `sse` is spoken to over legacy SSE; every other one over Streamable HTTP.
- A header whose name is not an HTTP token, or whose value holds a line break or control character, is refused without printing the value.
- A stdio server that splice does not host is started by the bridge itself, with the command, arguments, environment and `cwd` you gave it, on the bridge's own input and output. `${VAR}` is filled in as above.

Standard output carries only JSON-RPC. Everything else goes to standard error, which Desktop keeps in its MCP log, and it never holds a header value or the access key. A connection that cannot be made within 10 seconds is reported to Desktop as unreachable. The command exits 0 when the stream ends after the server was reached, 1 when the server was not found, never reached or could not be started, and 2 for a missing or flag-like name.

### The splice-peers server on agy, Codex and Claude

`splice-peers` is splice's own MCP server for messaging between agents (the six tools are listed under [Session MCP tools](peers-and-harnesses.md#session-mcp-tools)). It is a stdio server whose command is the `splice` launcher in the install's bin folder with the arguments `peer mcp`. It carries no key and no address: each call looks for the harness that owns it by walking the calling process's parents, and acts as that harness's registered peer.

| Harness | How `splice-peers` gets there |
| --- | --- |
| Claude Code | Every Claude Code that splice launches gets it in its `--mcp-config` word. Sync does not write it into Claude's files |
| agy | `splice mcp sync --to agy` adds a `splice-peers` entry to `~/.gemini/config/mcp_config.json`. Sessions started through `splice desktop acp` (Desktop's `claude-antigravity--` models, and a locally declared ACP harness named with `--harness <id>`) get it handed to them inline over ACP, so Desktop's agy sessions have it with no sync |
| Codex | `splice mcp sync --to codex` writes a `[mcp_servers.splice-peers]` table, through Codex's config API or directly into `config.toml` |

The parity is deliberate: agy and Codex get the same server with the same six tools as Claude Code. Sync writes it only for a harness whose built-in definition has peer auto-subscribe on, which it is for all three. A call from a process that no live auto-subscribed harness owns still lists the tools, and each call returns an error result `{"status":"unavailable","reason":…}` rather than failing the session. The reason says whether the control plane was unreachable, stopped answering, or no harness owns the session.

`splice-peers` is never imported back: `splice mcp import` and `splice mcp status` skip an entry of that name, so a sync never makes it a user server. See [Peers and harnesses](peers-and-harnesses.md#harness-peers) for how a harness becomes a peer.

### URL auth normalization

A remote MCP URL on **`https://mcp.exa.ai`** that carries a non-empty `?exaApiKey=…` is rewritten so the key travels as an `x-api-key` header, and the parameter is removed from the URL (other query parameters and any fragment stay). The value is percent-decoded first, with `+` kept literal. It happens in three places: when splice imports an entry, and when it writes to agy and to Codex.

- The parameter is always removed from the URL. If the entry already has an `x-api-key` or `Authorization` header (any case), that header is kept and the URL's key is dropped without replacing it.
- A key whose percent-encoding is malformed, an empty `exaApiKey=`, a non-https URL and a different host are all left exactly as written.
- Only Exa is rewritten. Every other URL passes through unchanged.

The point is that a key in a URL lands in `serverUrl` or `url` fields that tools log and echo, while a header does not.

## The splice mcp commands

Status, move, import and sync read and write files directly and do not need the daemon running. `splice mcp` is not listed in `splice --help`, and the CLI reference has the [same verbs](cli-reference.md#mcp-commands).

| Command | What it does |
| --- | --- |
| `splice mcp status [--json]` | Lists the servers splice gives every Claude Code session, the connected and detected harnesses, and the servers that could be imported |
| `splice mcp move` | [Moves everything in one step](#move-everything-in-one-step): imports from every source, then syncs every app on this machine |
| `splice mcp import [--from SOURCE[,SOURCE]\|all] [--server NAME]...` | Copies servers from other apps into the registry |
| `splice mcp sync [--to HARNESS[,HARNESS]\|all] [--import]` | Writes splice's servers into the chosen harnesses |
| `splice mcp stdio NAME` | The stdio bridge Claude Desktop runs; you rarely run it by hand ([details](#what-the-bridge-does)) |
| `splice mcp install NAME …` | Registers a process or an HTTP endpoint under its own server name |

Exit codes:

| Code | Meaning |
| --- | --- |
| 0 | Done, including "nothing matched" and "no target harnesses found" |
| 1 | The registry or a registration could not be written, a harness sync failed, or `stdio` could not reach its server |
| 2 | Usage error: an unknown verb or flag, an unknown source or harness name, a missing value. Bare `splice mcp` is one |

### status

Plain output is `Splice MCP servers (N):` with one `name (transport)` per line, then `Connected harnesses:` and `Detected harnesses:` (each a comma-separated list or `none`), then `Available to import (N):` with `name (transport, in <source>)` when there is any. `--json` prints one object with `servers` (`{name, transport}`), `connected_harnesses`, `detected_harnesses` and `available_to_import` (`{name, source, transport}`). Transport is the entry's `type`, or `http` for an entry with a URL and `stdio` otherwise. `servers` is what a Claude Code session gets: the registry, `~/.claude.json`'s servers and registered services, with the precedence under [Import](#import-your-existing-mcp-servers). It never prints a URL, header or environment value.

### import

Reads the sources you name (all four by default, read-only), keeps the first of any duplicate name in source order, and merges the result into the registry. `--from` takes a comma-separated list of `claude-code`, `claude-desktop`, `agy`, `codex` (and their aliases) or `all`; `--server NAME` repeats to pick servers by name. It prints `Imported N MCP server(s) into Splice MCP (<registry file>):`, one `name (transport, from <source>)` line per server, and the hint to run `splice mcp sync`. With nothing to import it prints `No matching MCP servers found to import.` and exits 0. Importing a name already in the registry replaces that entry.

### sync

With `--import` it first imports everything discovered, then picks the targets: those you named with `--to`, else the harnesses the registry remembers as connected, else the harnesses detected on this machine. It prints `Synced N MCP server(s) (H hosted via Splice MCP):` and one line per harness, `  <harness>: ok - <detail>` or `  <harness>: failed - <detail>`, where the detail names the file and what happened (`updated`, `synced`, or `already up to date`, with `via Codex config API` after it for Codex's API path). If the connected set cannot be saved it adds `  sync state: failed - could not save connected harnesses (<why>)`. Exit 1 means at least one harness failed; the others were still written. The per-harness writes and the pruning rules are under [Sync](#sync-to-other-harnesses) and [Pruning](#pruning-in-agys-mcp_configjson).

### install NAME

Use `install` when you want splice to remember how to start a service or reach one that already serves MCP. For example, these register two different servers:

```bash
splice mcp install notes --launch-file ./notes.json
splice mcp install docs --endpoint https://docs.example.org/mcp
```

A launch file contains a command and a list of arguments, for example `{"command":"notes-server","args":["serve"]}`. It can also set a fixed `cwd` and a string-to-string `env`. For a single script, use `--script FILE` instead; `--command COMMAND` changes the default runner from `bun`. An HTTP endpoint needs no process.

Each name has its own owner-only file, `<state>/mcp-services/NAME.json`. Reinstalling the same name backs up a changed registration before replacing it. Splice asks the daemon to refresh all installed services. At refresh and boot it starts eligible processes and updates native Codex entries grouped by Codex home. Use `--codex-home DIR` to select the home for one service. This is separate from connecting a harness to automatic sync.

Without a running daemon the registration is saved for the next boot. If live refresh fails, the registration is still saved; retry the install. See the [command reference](cli-reference.md#mcp-commands) for name rules and exit codes.

### A project's own servers

A project can declare servers in its own `.splice/mcp-services/NAME.json`, in the same format as an installed record: `{"server": {"command": "notes-server", "args": ["serve"]}}`, or `{"server": {"type": "http", "url": "…"}}`. A launch in that folder carries them only when you trust the folder in Claude Code, the same grant under which Claude Code runs the folder's `.mcp.json` servers and hooks; an untrusted folder's records are ignored. They load in any session started in the folder and take precedence over a user-scope server of the same name, as the folder's approved `.mcp.json` servers do.

A process record runs in the project folder, or in its `cwd` resolved against the folder. The hub keeps its usual rules: one shared copy per server and folder, so two sessions in one checkout share it and two checkouts each have their own, and a copy per session only when the launch line still depends on the session (a relative path, a location flag, `${VAR}`). `GET /api/mcp` lists each record in its folder's plan with how it is hosted. Nothing needs installing: edit the file and start a new session.

## Automatic sync and safe pruning

Once a harness is connected, the daemon keeps it in sync by itself:

- One sync at daemon startup.
- It watches `~/.claude.json`, `mcp-registry.json` and the named registrations under `mcp-services/` every 2 s. Adding, changing or removing a service triggers a sync after a 500 ms debounce.
- A failed sync is retried with exponential backoff, capped at 16 ticks (about 32 s).
- A service install can update its own native Codex entry without opting Codex into general harness sync.
- Console syncs and automatic syncs take turns on one lock. Log lines start with `[mcp-sync]`.

### Pruning in agy's `mcp_config.json`

| Entry | Removed when |
| --- | --- |
| One splice managed before (listed in `agy-mcp-managed.json`, or a splice loopback entry) | It is no longer in the source set |
| A stdio entry splice never managed | Its `command` is an absolute path confirmed absent, or a known script runner (`node`, `bun`, `deno`, `python`, `python3`, `sh`, `bash`, `zsh`, `ruby`, `perl`, `php`, `tsx`, `ts-node`) whose first script argument is an absolute path confirmed absent |

Disabled entries, relative paths, bare package commands, inline shells, inaccessible paths and every remote or loopback HTTP server are never pruned: a service that is down is not a deleted service.

Codex sync only adds and updates entries; it does not remove servers that left the source set.

### Undoing a sync

There is no `splice mcp` verb to disconnect a harness or restore a file. The connected set is the `harnesses` array in `~/.splice/state/mcp-registry.json`, which you can edit by hand. To roll a file back, copy a backup back by hand:

| Harness | Backups |
| --- | --- |
| Registry | `~/.splice/state/mcp-registry-backups/` |
| agy | `~/.splice/state/mcp-sync-backups/agy-mcp_config.json.bak-<hash>` |
| Codex | `~/.splice/state/native-codex-config-backups/` |

Rolling splice back to 0.6.4 leaves the entries splice wrote in agy's, Codex's and Desktop's configs; 0.6.4 neither syncs nor prunes them.

## Security boundaries

A hosted MCP server is a program running as you, so who can call it matters. The rules below are what the code enforces; [Disk and privacy](disk-and-privacy.md#threat-boundaries) has the wider picture of keys and listeners.

**Who can reach a hosted server.** Only a process on this machine that holds the MCP access key.

- The hub's front listens on `127.0.0.1:3095` only. Every request to `/mcp/…` must carry `Authorization: Bearer <MCP access key>`; without it the front answers 401 and closes the connection before reading the body.
- Without the hub, the daemon serves the same `/mcp/<name>` routes on its control port. They accept the MCP access key, the management key and the console key.
- The MCP access key opens `/mcp/<name>` and nothing else. It does not open `/api/…`, so a leaked copy of it cannot read config, rotate keys or sync harnesses. Only the management key (or the console key, which stands in for it in the browser) does that.
- The key is 64 lowercase hex characters in `<state>/mcp-hub/access-key`, in an owner-only folder, bound to the management key that issued it. The front re-reads it on every request and caches nothing. It treats a missing file, a symlink, a file or folder not owned by you, a file readable by group or others, and a value that is not exactly 64 lowercase hex characters all the same way: nothing is admitted.
- The front's management controls (drain, replace) take the management key, never the access key.
- Holders are reached by the front over Unix sockets in splice's state folder, never over the network.

**Rotating the key.** `splice rotate-key` replaces the management key and the MCP access key made from it. The old bearer stops working at once. A running Claude Code session reaches its hosted servers again after `splice sessions relaunch`. Entries splice wrote earlier into agy's and Codex's files carry the key that was current when they were written, so run `splice mcp sync` after a rotation to write the current one. `POST /api/mcp/access-key/rotate` and `POST /api/mcp/access-key/headers` (selective header regeneration after a partial rotation) take the management key only and never return a key.

**Where the key is written.** Anything that can read these files can call your hosted servers until the key is rotated, so treat them as credentials:

| File | Holds the key as |
| --- | --- |
| `wrapped-mcp-<command>.json` (written owner-only) and a launch's own `--mcp-config` file | `Authorization: Bearer …` in a loopback entry |
| agy's `mcp_config.json` (owner-only, written by sync) | The same loopback entry's header |
| Codex's `config.toml` | `http_headers` of the loopback entry |
| Claude Desktop's `claude_desktop_config.json` | Never: a bridge entry holds only the bridge path and the server name, and the bridge reads the key itself when it starts |

**What sync never copies.**

- Splice's own loopback entries and the `splice-peers` entry are never imported back into the registry.
- Disabled entries are skipped on import.
- A Desktop bridge entry carries no URL, header or credential of the upstream server.
- The CLI's output, `--json` included, names servers, transports, files and outcomes. The console routes below never return credentials, headers, environment values or raw URLs. The stdio bridge writes no header value or key to its standard error.
- The registry itself is the one place splice keeps imported servers' HTTP headers and environment values, because it must replay them to the servers it hosts and syncs. It is owner-only, and a registry splice cannot read is never overwritten.

**How auth survives a sync into Codex.** A Codex server entry can carry its own credentials, `bearer_token_env_var` and `env_http_headers`, that splice does not own. Sync keeps them only when it is safe: the entry's URL is unchanged, the new entry has no `Authorization` header and is not a stdio command. When the URL changes, or the entry now points at splice's loopback endpoint, or sync supplies its own `Authorization` header, those inherited settings are dropped. So a credential Codex held for one endpoint is never sent to another. The same rule applies on both of sync's write paths, the Codex config API and the direct `config.toml` edit. Query-string keys for Exa are moved to a header as described under [URL auth normalization](#url-auth-normalization).

**What a hosted server can do.** It runs as you in your home directory, with the environment splice gives it, under memory caps in `app-mcp.slice` that limit resources, not access. One process serves every session, so a server that keeps per-session state is run per session instead and the reason is on `/api/mcp`. Splice does not sandbox MCP servers; add only servers you trust, and keep any that read the current directory in `mcp_hosting_exclude`.

## In the console

Settings → **MCP servers** has three more rows:

| Row | Shows | Actions |
| --- | --- | --- |
| **One place for every MCP server** | How many servers your apps still have of their own and which apps, or that every app uses the servers in Splice | **Move all to Splice** |
| **Connected harnesses** | Each of `claude`, `agy`, `codex` as Connected, Detected or Not detected | **Sync** or **Resync** per harness; **Sync all detected** |
| **User MCP servers** | "N servers in Splice MCP · M available to import", each available server as name · transport · source, and the servers already in the registry | **Import** per server; **Import all (M)** |

The console calls these routes, which take the management key and never return credentials, headers, environment values or raw URLs:

| Route | Body | Answer |
| --- | --- | --- |
| `GET /api/mcp/harnesses` | | `{servers:[{name,transport,source,in_registry}], available:[{name,transport,source,source_label}], harnesses:[{id,label,detected,connected}]}` |
| `POST /api/mcp/harnesses/import` | `{sources?: [...], servers?: [...]}` | `{ok, imported, names, state}`; 400 on an unknown source |
| `POST /api/mcp/harnesses/sync` | `{harnesses?: [...], import?: bool}` | `{ok, server_count, hosted_count, outcomes:[{harness,ok,changed,server_count,hosted_count,detail,kept}], state}`, where `kept` names the app's own servers left as they are because splice has another by that name`; 400 on an unknown harness or when no target is detected; 500 when any harness failed |

### Other MCP routes

All of these are on the control port and take the management key; the console's browser key is accepted in its place.

| Route | What it does |
| --- | --- |
| `GET /api/mcp` | What is hosted and why, with a `sources` section ([above](#which-config-files-it-reads)) and a `plans` section listing each launch's plan |
| `GET /api/mcp/memory` | Memory now against memory if shared, per server (table under [MCP servers in Settings](#mcp-servers-in-settings)) |
| `POST /api/mcp/<name>/test` | Starts the server if needed and lists its tools (see [Lifecycle and limits](#lifecycle-and-limits)) |
| `GET /api/mcp/<name>/replacement` | Reports admissions and unsettled child requests separately; 404 when the server is not running |
| `POST /api/mcp/<name>/drain` | New calls wait instead of reaching the server; calls already admitted finish or can be cancelled. 404 when it is not running |
| `POST /api/mcp/<name>/resume` | Ends a drain; 503 while a replacement is in progress |
| `POST /api/mcp/<name>/replace` | Starts the server's current configuration alongside it, checks the live sessions' protocol and capabilities, then retires the old process. The old server's private state is not carried over. A refusal answers 503 and leaves the old process and its sessions in place, still draining until you resume |
| `POST /api/mcp/access-key/rotate`, `POST /api/mcp/access-key/headers` | Key rotation, see [Security boundaries](#security-boundaries) |
| `POST /api/mcp/services/refresh` | Re-reads installed services, starts eligible processes and refreshes native Codex entries; `splice mcp install NAME` calls it |
| `/api/mcp/hub/*` | The front's callbacks to the daemon (resolve, attest, start, listing, roots, and the replacement handshake). Present only when the hub is on; not for scripts |

## Related pages

- [Peers and harnesses](peers-and-harnesses.md#session-mcp-tools): the `[harnesses.<id>]` catalog shared by Desktop and MCP, and the six `splice-peers` tools
- [Claude Desktop](claude-desktop.md): the gateway profile and Desktop's MCP servers
- [Modes and extensions](modes-and-extensions.md): MCP-kind modes the daemon answers itself, and MCP workers for capabilities and hooks
- [Configuration reference](configuration-reference.md): `[daemon]` and `[defaults]` keys
- [CLI reference](cli-reference.md#mcp-commands): every `splice mcp` verb
- [Disk and privacy](disk-and-privacy.md#threat-boundaries): the registry, backups and hub state files, and the key and listener boundaries
- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
- Design background: [`docs/specs/mcp-hub.md`](../specs/mcp-hub.md)
