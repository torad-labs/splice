[README](../../README.md) · [Wiki Home](README.md)

# Architecture and troubleshooting

How Splice sits between Claude Code and your model backends, what it does to keep long sessions alive, and how to find and fix a problem when something goes wrong. Start with `splice doctor`: every failing check prints its own fix. The full set of diagnostic tools, records and playbooks is on [Interpretability, observability and diagnostics](interpretability-and-observability.md).

## How it works

One Kotlin daemon, **spliced**, runs in one JVM on your machine between Claude Code (and Claude Desktop) and the model backends you configure. It translates Anthropic's Messages API into each provider's wire dialect and back; Claude Code remains the tool executor. The **door** lists models from configured providers with usable credentials. Your `/model` selection routes turns to a provider without requiring a legacy `[heads.<key>]` entry. Adding a backend that uses an existing dialect and auth kind is a TOML edit, not code; see [`app/src/main/resources/splice.example.toml`](../../app/src/main/resources/splice.example.toml) for the sample topology.

```mermaid
flowchart LR
    subgraph machine["your machine"]
        CC["Claude Code<br/>(claude · splice launch claude · head commands)"]
        DT["Claude Desktop"]
        subgraph D["spliced (one JVM)"]
            CP["control port 127.0.0.1:3096<br/>door /door/v1 · control API · console · /health"]
            HL["legacy head listeners<br/>one loopback port each"]
            TS["team server listener<br/>server.listen"]
        end
        HUB["MCP hub front<br/>127.0.0.1:3095"]
        SEAT["seatd seats"]
        MODS["mods (Bun processes)"]
        CC -- "Anthropic Messages API" --> CP
        CC --> HL
        DT --> CP
        D --- HUB
        D --- SEAT
        D --- MODS
    end
    TEAM["teammates' laptops"] --> TS
    D -- "provider wire dialect" --> API["backend APIs<br/>(ChatGPT · Grok · Kimi · OpenRouter · local …)"]
```

### Listeners

| Listener | Address | What it serves |
| --- | --- | --- |
| Control port | `127.0.0.1:3096` (`[daemon] control_port`, or `SPLICE_CONTROL_PORT`) | The door (`/door/v1/messages`, `/door/v1/models`, and the same routes under `/desktop/v1` for a Desktop set up before 0.7.0), the control API (`/api/…`), the web console, `/launch/<head>`, `/statusline/<head>` and `/health`. Loopback only; a request with a foreign `Host` header is refused. |
| Legacy head listeners | `127.0.0.1:<port>` for each `[heads.<key>]` | One provider per head command (`claudex`, `claude-grok`, …). Deprecated: each head command now starts Claude Code through the gateway, in the head's own Claude folder and on the head's model. See [Door and launchers](door-and-launchers.md). |
| LAN share | `[share]` port, 3097 by default | The door offered to your other machines; see [Peers and harnesses](peers-and-harnesses.md#share-a-door-on-your-lan). |
| Team server | `[server] listen` (`host:port`, no default) | The team door and the `/server/…` routes for teammates' keys; see [Team server mode](team-server-mode.md). |

`splice listeners` prints the addresses the daemon would bind as JSON, without binding them. Each listener needs its own key: `/health` needs none and reports the version and whether the heads are up, the control API needs the management key, and the door takes only the terminal's or Desktop's own gateway key.

### What runs inside and beside the daemon

| Part | What it does |
| --- | --- |
| Gateway and turns | Builds each provider's request, runs the turn with its retries, holds and recoveries, and writes the Anthropic stream back. Per-head traces, perf rows and the optional wire tap are recorded here ([Interpretability](interpretability-and-observability.md#traces-and-transcripts)). |
| Control plane | The `/api/…` routes the CLI and the console use: configuration, accounts, sessions, usage, budgets, diagnostics, restart. |
| Modes | Built-in and installed modes run in the daemon: door hooks that see a request or a response, MCP-kind modes, and external JAR modes. See [Modes and extensions](modes-and-extensions.md). |
| Mods host | Each TypeScript mod runs in its own Bun process that the daemon starts, watches and stops; a mod observes sessions and turns and cannot change them, and serves its own tools, `ui://` views and Sessions rows. |
| MCP hub | Two native Linux x86-64 binaries, `splice-mcp-front` (on 127.0.0.1:3095, socket-activated by systemd) and `splice-mcp-holder`, run the sessions' MCP servers and share them between sessions. See [MCP hub and sync](mcp-hub-and-sync.md). |
| seatd | A required open-source runtime that powers Claude Code in Claude Desktop's gateway mode, live model switching across providers, Gemini through Antigravity, and the named seats `splice launch claude` starts. `splice session` reads and controls those seats. See [The seatd runtime](getting-started.md#the-seatd-runtime). |
| Peers | A peer host serves each named peer's inbox socket, record and webhook pusher, so any session or program can send and receive messages. See [Peers and harnesses](peers-and-harnesses.md). |
| Team server | Admits teammates by key or sign-in, applies budgets and limits per person, and keeps the usage ledger. |

Every launcher is an `argv[0]` symlink to the shared launch shim [`app/src/main/dist/bin/splice-launch`](../../app/src/main/dist/bin/splice-launch): it cold-starts the daemon if needed, asks it for an exec recipe over the control port, and execs the real `claude`. Plain `claude` on the door and `splice launch claude` reach the gateway at `/door`; see [Door and launchers](door-and-launchers.md). `install.sh` builds the fat jar from a checkout (or fetches a release), installs the launch shim, links the commands into `~/.local/bin`, and finishes by running `splice doctor`.

### A turn, step by step

```mermaid
sequenceDiagram
    participant CC as Claude Code
    participant S as splice-launch
    participant D as spliced (door / gateway)
    participant P as provider
    S->>D: cold-start if needed, POST /launch/<head>
    D-->>S: exec recipe (env, argv)
    S->>CC: exec claude, pointed at the gateway
    CC->>D: Anthropic Messages request
    D->>P: same turn in the provider's dialect
    P-->>D: streamed answer
    D-->>CC: Anthropic SSE frames (keepalives during silence)
    CC->>CC: runs tools, sends the next turn
```

### Long-session reliability

Compaction uses the session's own model and reasoning effort and preserves its request shape. A stable prompt-cache key and unchanged prefixes support cache reuse, but the actual cache result depends on the backend and workload. Replaying earlier turns' reasoning into a new turn is separate and is described [below](#reasoning). Within a turn, ChatGPT, OpenAI and Muse providers re-send cached reasoning on tool round-trips by default.

A client disconnect during compaction detaches that client rather than cancelling the upstream work. A byte-identical retry can follow the running turn or receive its recorded result without starting a second upstream turn. This is compaction recovery, not a promise to replay arbitrary tool executions. Stopping a head ends compactions still running on it. By default, `splice restart`, `splice upgrade` and `POST /api/daemon/restart` hand over at once under Splice's systemd unit and wait only for compactions that the restart would cut — compactions on a Muse head, a local runtime with `slot_affinity` on, or a daemon not running under the unit; pass `--wait` (or `?wait=1` on `POST /api/daemon/restart`) to wait for compactions on every head, or `--now` (`?now=1`) to skip every wait. An unreadable in-flight count is reported before restarting without the wait. A finished answer whose client disconnected is kept on disk for identical retries for up to two hours without another upstream turn. Expired recordings are swept at head start and when another answer is saved.

```bash
splice restart          # hand over; wait only for compactions a restart would cut
splice restart --wait   # wait for compactions on every head
splice restart --now    # skip every wait
```

A restart under Splice's systemd unit does not cut an answer that is already arriving. The launcher keeps the unit's first process and the listening sockets, and a restart starts the next daemon beside the running one. The running daemon stops taking requests, hands over, and finishes the answers already arriving, for up to 15 minutes. A compaction that is already answering finishes the same way; one whose client has hung up is ended, and the retry its client sends reaches the next daemon. The next daemon serves every new request meanwhile and counts each finished answer's request row, tokens and cost. A request its provider had not begun answering ends with the restart line, and Claude Code sends it again.

Two kinds of head still stop whole, every running turn ending with the restart line: a Muse head, and a local runtime with `slot_affinity` on. So does every running turn on a daemon started outside the unit or on macOS. On a ChatGPT head that runs code mode the answer finishes, and a script still running when its answer ends is reported to the model as lost, so the model runs it again; the conversation's next turn waits for the running daemon to let go of it. `splice restart`, `splice upgrade`, the console's Restart and a console save that needs a restart all go this way; an upgrade that brings a newer launcher restarts the unit whole, once, so that launcher starts. The daemon is then the launcher's child and no longer the unit's first process (`/health` names its `pid`). On a machine whose own tools take a unit's first process for the service, such as an out-of-memory keeper that protects that process and treats the unit's other processes as expendable, set `SPLICE_HANDOVER=off` in the unit's environment (a drop-in with `Environment=SPLICE_HANDOVER=off`): the daemon stays the unit's first process, and a restart ends every running turn with the restart line as before. A team server's zero-cut restarts are on [Team server mode](team-server-mode.md#restarting-without-cutting-turns).

A `context_window` edit in `splice.toml` needs no restart. The running daemon re-reads the windows (a model's `context_window`, `extra_windows`, `window_rules`, `default_context_window` and a head's `context_window`) when the file changes. Running sessions start compacting at the new size right away; new sessions start with it. A local runtime is asked about a new window first and a window it refuses is not applied; a file that does not parse keeps the windows in force. The daemon log names what moved, or why nothing did. The `[compaction]` table and `[daemon]` `mcp_share`, `update_channel` and `auto_update` are also read live. Every other key is read at boot, and `splice doctor` reports the file stale until `splice restart`.

During upstream silences, Splice sends SSE keepalives so Claude Code can distinguish an open stream from a stalled connection, and holds a model that is thinking in silence rather than ending its turn. Optional progress messages identify themselves as Splice-authored status, never model reasoning. Failed or truncated streams remain failures rather than being presented as finished answers. How each of these looks on the wire is on [Honest errors](interpretability-and-observability.md#honest-errors).

## Backends and protocols

Splice speaks three upstream wire dialects, selected per provider in the topology. The rows are what `splice add` writes for each profile:

| Dialect | Profiles |
| --- | --- |
| `openai-responses` | ChatGPT (`codex`, at `https://chatgpt.com/backend-api/codex`), Grok, Muse |
| `openai-chat` | OpenRouter, local runtimes, and the generic `api-key` profile |
| `anthropic-passthrough` | Claude, Kimi, DeepSeek |

A provider you declare yourself can use any dialect its endpoint speaks; an OpenAI API key, for example, uses `openai-responses` with `base_url = "https://api.openai.com/v1"` and `auth = { kind = "api-key", env = "OPENAI_API_KEY" }`. On the codex provider, `websocket = true` under `[providers.codex.quirks]` sends Responses turns over a WebSocket. It ships off, and a failure before any answer, or a declined handshake, falls back to the ordinary stream:

```toml
[providers.codex.quirks]
websocket = true
```

### Throttles and account pools

When a provider answers 429 without naming a quota window or reset, Splice moves the same turn to an available pooled login before any answer reaches Claude Code. With no available sibling, it retries after 2, 4, 8, 16, 30, 30 and 30 seconds, within the turn's deadline, then returns a retryable failure. The two-minute retry budget is shared across logins so a throttle affecting the whole pool can lift without an indefinite hold. A named exhausted window with no reset, or a billing-cycle limit, also permits a pool handoff but ends promptly with the provider's words when no sibling can answer. Stated resets retain their bounded wait policy. A new provider limit reading releases that login's Use-now pins; a cached refusal can hand off without extending its cooldown. No account switch or fresh throttle resend occurs after answer content reaches the client. Every other failure's retry budget is listed under [Retries are total](interpretability-and-observability.md#retries-are-total).

## Reasoning

"Reasoning" here means one of three narrow things, never the model's raw private chain-of-thought:

- **Provider-generated reasoning summaries**: a short summary the backend itself produces and returns.
- **Readable reasoning fields**: supplied explicitly by the backend on the wire (e.g. `reasoning_content` or summary fields).
- **Opaque encrypted reasoning-item replay**: carrying the backend's own encrypted reasoning items forward into a later request, verbatim and unread.

Splice never has, exposes, or reconstructs the model's raw chain-of-thought or exact reasoning. Provider-native readable fields are displayed as thinking blocks, but `mirror_reasoning` is pinned off after every configuration layer: TOML, state, environment variables, a head override and a runtime PATCH cannot enable a synthetic transcript summary.

Replaying reasoning (`replay_reasoning`) ships on: every earlier turn's reasoning goes back to the model until the conversation compacts, the way Codex sends it. Off, Splice drops each reasoning item that came before the last real prompt, and a session driven by peer messages loses its reasoning at every message. The `reasoning_cache` ships on for ChatGPT, OpenAI and Muse (off for Grok): it persists reasoning at verified positions in the conversation. Encrypted reasoning stays in that server-owned history; Claude Code receives readable model reasoning without opaque replay blocks that appear as empty “Thinking…” rows. Old transcript replay envelopes remain readable. If the upstream supplies no readable reasoning, Splice invents none. Set `replay_reasoning = false` or `CLAUDEX_REPLAY_REASONING=0` to keep earlier turns' reasoning out.

Reasoning effort is part of the prompt-cache key, so Splice never varies it by turn type, compaction included. Display settings, the mirror's wire format, what is replayed to which backend and how effort shows are on [Reasoning display and replay](interpretability-and-observability.md#reasoning-display-and-replay).

## Layout

[app](../../app/) wires the daemon and CLI together. [features](../../features/) implements operations such as serving a turn. [core](../../core/) defines shared types and policy; [integrations](../../integrations/) talks to clients and providers.

| What are you tracing? | Start here |
| --- | --- |
| A request | [DesktopRoutes](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt) registers both `/door/v1/messages` and `/desktop/v1/messages`. [DesktopDoor](../../features/desktop/src/main/kotlin/splice/desktop/DesktopDoor.kt) checks the caller and selects a route. [DoorRelay](../../features/desktop/src/main/kotlin/splice/desktop/DoorRelay.kt) sends the turn to the selected provider. |
| Model selection | [CatalogBuild](../../features/models/src/main/kotlin/splice/models/catalog/CatalogBuild.kt) collects provider listings. [GatewayModelPolicy](../../features/models/src/main/kotlin/splice/models/catalog/GatewayModelPolicy.kt) specifies which models to advertise. [GatewayModels](../../features/desktop/src/main/kotlin/splice/desktop/GatewayModels.kt) builds discovery rows; [DoorRouting](../../features/desktop/src/main/kotlin/splice/desktop/DoorRouting.kt) resolves the model named on a turn. |
| Turn admission | [ProviderRuntime](../../features/turns/src/main/kotlin/splice/head/ProviderRuntime.kt) passes the gateway turn directly to [HeadAdmission](../../features/turns/src/main/kotlin/splice/head/admission/HeadAdmission.kt). A legacy [HeadEngine](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt) enters the same admission code through its own listener. |
| Upstream credentials | [KeyAuth](../../app/src/main/kotlin/splice/app/provider/KeyAuth.kt) handles API keys and credential commands. For pooled logins, [AccountPool](../../integrations/upstream/src/main/kotlin/splice/upstream/credentials/AccountPool.kt) selects an account. [TokenRenewal](../../integrations/upstream/src/main/kotlin/splice/upstream/credentials/TokenRenewal.kt) coordinates refreshing file-backed logins. |
| Configuration | [TopologyKnobLayer](../../core/src/main/kotlin/splice/core/topology/TopologyKnobLayer.kt) separates shared settings, provider overrides and legacy head overrides. [ConfigService](../../integrations/storage/src/main/kotlin/splice/storage/config/ConfigService.kt) resolves the effective value for the requested route. |
| How an answer ends | [TurnPipeline](../../features/turns/src/main/kotlin/splice/head/pipeline/TurnPipeline.kt) separates success, failure and disconnect. [SseEmitter](../../features/turns/src/main/kotlin/splice/head/wire/SseEmitter.kt) writes a stop on success, an error on failure or nothing for a departed client. [CollectingTerminal](../../features/turns/src/main/kotlin/splice/head/wire/CollectingTerminal.kt) uses the same terminal envelope for non-streaming JSON. |
| Tests | [GatewayNoHeadsDaemonTest](../../app/src/test/kotlin/splice/app/desktop/GatewayNoHeadsDaemonTest.kt) exercises discovery and turns without a head. [DoorPickerRowsTest](../../features/desktop/src/test/kotlin/splice/desktop/DoorPickerRowsTest.kt) checks that advertised selectors route correctly. [SseEmitterTest](../../features/turns/src/test/kotlin/splice/head/wire/SseEmitterTest.kt) and [CollectingTerminalTest](../../features/turns/src/test/kotlin/splice/head/wire/CollectingTerminalTest.kt) cover the two response formats. |

### Where to change behavior

- **Provider.** For an endpoint with a supported dialect and auth kind, use [provider TOML](configuration-reference.md#providers-models-and-prices). For a built-in `splice add` profile, start at [AddProfileCatalog](../../features/onboarding/src/main/kotlin/splice/onboarding/AddProfileCatalog.kt) and check that the generated topology loads, as in [OpenRouterProfileTest](../../features/onboarding/src/test/kotlin/splice/onboarding/OpenRouterProfileTest.kt). [ProviderAssembly](../../app/src/main/kotlin/splice/app/provider/ProviderAssembly.kt) connects dialects and credentials to [vendor adapters](../../integrations/providers/).
- **Setting.** [Knob](../../core/src/main/kotlin/splice/core/config/Knob.kt) defines the key, default and restart behavior. Follow its scope in [KnobKind](../../core/src/main/kotlin/splice/core/config/KnobKind.kt) and its [effective value](../../core/src/main/kotlin/splice/core/config/SpliceConfig.kt) to the consumer. For example, `[providers.<id>.overrides]` can set `upstreamTimeoutMs`, `firstByteTimeoutMs`, `streamIdleMs` and `stallReanchorMs` for the gateway and every head on that provider. A head's own `[heads.<key>.overrides]` rejects all four. See [ProviderOverrideLayerTest](../../integrations/storage/src/test/kotlin/splice/storage/config/ProviderOverrideLayerTest.kt) and [configuration precedence](configuration-reference.md#locations-and-precedence).
- **Protocol.** Shared wire formats live in [integrations/dialects](../../integrations/dialects/). For [Responses](../architecture/responses-conversion.md), change outgoing bytes in [ResponsesRequestBuilder](../../integrations/dialects/openai-responses/src/main/kotlin/splice/dialect/responses/request/ResponsesRequestBuilder.kt) and interpret incoming events in [ResponsesStreamTranslator](../../integrations/dialects/openai-responses/src/main/kotlin/splice/dialect/responses/stream/ResponsesStreamTranslator.kt). Check the [canonical request](../../integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesContractTest.kt) and [truncated stream](../../integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesTruncatedEndingTest.kt). A new dialect also needs a [topology spelling](../../core/src/main/kotlin/splice/core/topology/TopologySchema.kt) and a [request-byte contract](../architecture/request-byte-contracts.md).

See [AGENTS.md](../../AGENTS.md) for wire invariants and [CONTRIBUTING.md](../../.github/CONTRIBUTING.md) for the gate.

## Historical notes

The [original Node proxy](../PROVENANCE.md) and its `bin/claudex-next` shim were removed in August 2026. Paths under `server/` in port notes refer to that implementation. The migration oracle (`npm run oracle:replay`) still checks its wire fixtures against the Kotlin gateway.

### The cache-replay experiment

A July 2026 A/B run on the Node proxy compared two Claude Code sessions with only replay toggled. Cache effects depended on the workload. Thinner reasoning summaries led to a temporary default of off. An October comparison found that with replay off, only 26% of earlier tool steps reached the model with their reasoning, versus about 90% in Codex. Replay has defaulted to **on** since October 23; see [Reasoning](#reasoning) for current behavior.

## Why you might not want splice

Reasons to walk away:

- **One tested Claude Code version per release.** The launch handshake checks the daemon's version. Doctor and the status line report when Claude Code is newer than the version tested with that release.
- **No shared subscription logins.** Team server mode serves API-key or self-hosted providers, not a person's plan login. See [Team server mode](team-server-mode.md) to enable sign-in, budgets, the usage ledger and per-person metrics.
- **A JVM daemon.** Java 21 is a hard dependency. The daemon's heap may grow to 75% of the memory it may use (the machine's RAM, or a lower container or unit limit), capped at 16 GiB, and G1 is tuned to keep committed memory close to the live data. It never shrinks below 1.5 GiB on a machine with about 22 GiB of memory or more (512 MiB on a smaller one), because G1 has to collect a smaller heap every few seconds. The JVM options live in one place, `SPLICE_JVM_OPTS` in the `splice-launch` launcher, which every daemon start runs through; set that variable to override them. Other `splice` commands run with at most a 4 GiB heap (`SPLICE_CLI_JVM_OPTS`).
- **A one-person project.** The release gates are strict: every release is checksummed, provenance-attested, and installed hermetically in CI before it ships. One person maintains the project.

## Troubleshooting

### `splice doctor`

```bash
splice doctor                                        # human checkup with a fix under every failing check
splice doctor --live                                 # also sends a small streamed tool-use probe to each local runtime
splice doctor --json --with-logs --out report.json   # a shareable report
splice check-config                                  # boot findings, without starting the daemon
splice check-config --fix                            # an interactive session that fixes them
```

`splice doctor` checks prerequisites, the installation, tools, configuration, the daemon, auth, accounts and runtime errors, then prints the exact fix under every failing check. It exits 1 when any check fails; warnings do not change the exit. `splice doctor --json` writes the same findings as a report you can share: versions, the topology's shape (never a credential, an account id or a working directory), every check with its fix, and the last perf rows; `--with-logs` appends the last 500 daemon lines through the same redaction, `--out FILE` writes it. Nothing is uploaded. `splice check-config` exits 3 when boot would be refused. Every check and what its failure means is listed on [`splice doctor`](interpretability-and-observability.md#splice-doctor).

<img src="../assets/doctor.svg" alt="splice doctor output: every failing check prints its fix" width="760">

When a session's Claude Code is newer than the version this Splice release was tested with, doctor, `splice status` and the status line say so once; equal or older is silent.

### Sessions and performance

`splice sessions` lists the Claude Code sessions on the machine with the head that launched each one and whether it is live, stale or gone, plus the `SendMessage` line that reaches it. `splice perf --window 24h` shows, per head, how long turns wait before the first byte and how long they stream, the failure share by outcome, retries, cache hit ratio and peak concurrency. [Performance records](interpretability-and-observability.md#performance-records) lists every field of a perf row; the [performance operator guide](../observability/README.md) covers machine-readable queries, profiles, exporters, objectives and measurement limits.

### Common problems

| Symptom | Cause | Fix |
| --- | --- | --- |
| Launch warns about a missing key; requests fail upstream though `echo $OPENROUTER_API_KEY` shows it | the daemon reads API-key env vars from **its own** environment; you exported the key after it started | store the key with `splice key set NAME` or `<command> login` (re-read per request, no restart), or `splice restart` from a shell that has it |
| `splice restart` still does not see an exported key | a systemd user unit runs the daemon, so the unit's environment applies, not your shell's | use `~/.config/splice/keys.toml` (`splice key set`); `splice doctor` names this state |
| Daemon refuses to boot | Unreadable file, unconfined syntax error, invalid control port, state folder or socket handoff | `splice check-config`, then `splice check-config --fix` |
| A part is off | The daemon started without a broken provider, listener, mod or setting | Read `splice status` for the key and reason. Repair it and run `splice restart`. |
| A `splice.toml` edit seems ignored | only the context windows, `[compaction]` and a few `[daemon]` keys are re-read live; every other key is read at boot | finish pending work, then `splice restart`; `splice doctor` reports the file stale until then |
| A session stops working after `splice rotate-key` | sessions launched before the key helper hold the old turn key | `splice sessions relaunch`, repeated until it reports none left |
| The header says `API Usage Billing` | Claude Code names only Anthropic's plans | nothing to fix: see [the billing word](getting-started.md#the-billing-word-in-claude-codes-header) |
| Restart cut a running turn | the head is a Muse head, a local runtime with `slot_affinity`, or the daemon runs outside the systemd unit or on macOS | Claude Code resends it; pass `--wait` to wait for compactions first |
| Doctor names a head every run | its `wireTap` is on | remove `wireTap` from that head's overrides ([Opt-in capture](disk-and-privacy.md#opt-in-capture)) |
| Claude Desktop shows an old model list | Desktop reads its configuration only at launch | quit Desktop completely and reopen it; `splice desktop` says when it is needed |

Keys in `~/.config/splice/keys.toml` sidestep the whole environment-variable class: the store is re-read per request, so a `claude-openrouter login` or `splice key set` lands on the next request, no restart required. Step-by-step playbooks for failed or hanging turns, the wrong model answering, 401 and 403, rate-limit holds, compaction loops, a port in use, undelivered peer messages and missing MCP servers are on [Troubleshooting playbooks](interpretability-and-observability.md#troubleshooting-playbooks).

### Logs and records

| What | Where or how |
| --- | --- |
| Daemon log | `~/.splice/logs/daemon.log` (and `.1`); `splice logs [--provider <key>] [--tail N] [--follow]` |
| JVM boot output and boot crashes | `~/.splice/logs/daemon-boot.log` |
| A head's full request/response trace | `splice trace <head> [--last N] [--session S] [--turn ID] [--json]` |
| What Splice sent upstream, in memory | `splice wire <head>` with `wireTap` set on that head |
| Per-turn timings, tokens and outcomes | `~/.splice/state/<key>-perf.jsonl`; `splice perf` |
| Health without a key | `curl -s http://127.0.0.1:3096/health` |

Every file Splice keeps, and who can read it, is listed in [Disk and privacy](disk-and-privacy.md).

## Related pages

- [Interpretability, observability and diagnostics](interpretability-and-observability.md)
- [Getting started](getting-started.md)
- [Upgrading to 0.7.0](upgrading-to-0.7.0.md)
- [Providers and accounts](providers-and-accounts.md)
- [Door and launchers](door-and-launchers.md)
- [Configuration reference](configuration-reference.md)
- [CLI reference](cli-reference.md)
- [Disk and privacy](disk-and-privacy.md)
- [Console and sessions](console-and-sessions.md)
