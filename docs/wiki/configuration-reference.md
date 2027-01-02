[README](../../README.md) · [Wiki Home](README.md)

# Configuration Reference

Use `splice.toml` to choose what splice serves and how it runs. Find the file your daemon reads, then look up the table or knob you want to change.

[File and precedence](#locations-and-precedence) · [Live changes](#which-changes-take-effect-live) · [Provider schema](#providers-models-and-prices) · [Standing prompts](#standing-system-prompts) · [Server mode](#server-mode) · [Serving knobs](#serving-knobs-in-defaults-and-override-tables) · [Environment](#environment-variables)

## Locations and precedence

- **One user topology file.** A nonempty `SPLICE_CONFIG` selects a file directly (a leading `~/` is expanded); otherwise splice reads `$XDG_CONFIG_HOME/splice/splice.toml` when `XDG_CONFIG_HOME` is nonempty, else `~/.config/splice/splice.toml`. An empty `SPLICE_CONFIG` or `XDG_CONFIG_HOME` counts as unset. When the file is absent, the daemon writes a starter file (owner-only, never over an existing file) holding `[daemon] control_port = 3096`, `show_reasoning = "text"`, `summary = "detailed"`, `replay_reasoning = true` and `[defaults] historyRetentionDays = "35"`, with no provider. There is no automatic per-project `splice.toml` merge: `[projects."<root>"]` in the one file carries project prompt layers, and `[[compaction.project]]` carries project compaction rules. Claude Code's own settings and MCP declarations are separate client files, not layers of splice's TOML.
- **Home.** A nonblank `HOME` wins over the JVM's `user.home`; the launcher passes its resolved home as `-Duser.home`. A `~/` in a path setting expands against that home.
- **State directory.** A usable `[daemon] state_dir` wins, then `SPLICE_STATE_DIR`, then `CLAUDEX_STATE_DIR`, then `~/.splice/state`. A blank or unparseable `state_dir` falls through to the next source (`splice doctor` names the dropped value). With no explicit choice, splice adopts the pre-0.4 `~/.claude-codex/state` in place when it is the only state directory on disk, or when both exist and only the old one holds the management key. The state directory's parent is the splice root for root-relative files such as `launch-profiles/`. The downloaded price table is `<state>/published-rates.tsv`.
- **Launch target.** `splice target --json` prints the state directory and control port the selected configuration resolves to, for example `{"stateDir":"/home/you/.splice/state","controlPort":3096}`. It follows the same order as the daemon (the port by [Knob precedence](#knob-precedence), the state directory as above). It only reads: it writes no starter file, finds no running service, offers no repair and does not stop or start anything. An unreadable configuration exits with the configuration-refused status and prints no target. `splice target --lines` is a private two-line form (port, then absolute path) for the launcher shell.
- **Launcher shortcut.** A launch normally asks the installed Splice (`ensure-launch`) which service to use and whether it must be started or replaced. After a launch succeeds on the default installation, Splice leaves an owner-only `launch-target` file in the state directory: the serving process, its port and two digests of the config files (no configuration text). The next launch skips that step only when every selector above is unset (`SPLICE_CONFIG`, `XDG_CONFIG_HOME`, `SPLICE_STATE_DIR`, `CLAUDEX_STATE_DIR`, the port aliases, `SPLICE_JAR`, `SPLICE_SHARE_DIR` and `SPLICE_SUPERVISOR_UNIT`), neither the config nor the saved settings changed, and the same process answers with the installed version. Any difference, or a missing or unreadable file, falls back to the full step, so deleting `launch-target` is always safe. If the file cannot be read, the full step can use the remembered port only to find the running daemon of this version with a readable management key. It warns and names `splice check-config --fix`. The remembered port never decides to stop or replace a service. See [One installation across the CLI, launcher and Console](../specs/platform-journeys.md#warm-discovery-and-fallback).
- **API-key store.** `keys.toml` (owner-only) sits beside the selected configuration file, even if you gave it another name. An empty selector does not select the working directory. If an older version stored a key there, Splice does not import it automatically. Use `splice key set NAME` to enter it for the intended configuration. For an `api-key` provider, the key is read from its environment variable first, then the provider's `auth.file`, then `keys.toml`. OAuth logins use the provider's `auth.file` or the kind's default file, never `keys.toml`.
- **Serving knobs** follow the order in [Knob precedence](#knob-precedence). Standing prompts, providers, heads and server settings are not knobs: they come from `splice.toml` alone.

Sources: `integrations/topology/src/main/kotlin/splice/topology/{TopologyLoader,TopologyStatePaths}.kt`, `integrations/storage/src/main/kotlin/splice/storage/config/{InstallPaths,StatePaths,ConfigService,KeyStore}.kt`, `core/src/main/kotlin/splice/core/config/UserHome.kt`, `features/lifecycle/src/main/kotlin/splice/lifecycle/start/{LaunchTarget,WarmLaunch}.kt`, `app/src/main/kotlin/splice/app/cli/TargetCommand.kt`, [ApiKeyAuthProvider.kt](../../integrations/upstream/src/main/kotlin/splice/upstream/credentials/ApiKeyAuthProvider.kt).

### Knob precedence

The daemon resolves every serving knob from these layers, lowest first. A later layer wins. The names in parentheses are the `scope` values `GET /api/config` reports.

1. **Built-in default** (`default`): the value in the [knob table](#serving-knobs-in-defaults-and-override-tables).
2. **`splice.toml` global layer** (`toml`), built once at daemon start in this order, later entries winning: `[defaults]` (where `perf_collection_enabled` is read as `perfCollectionEnabled`), then `[telemetry.operator]`, then the explicit `[daemon]` fields `control_port`, `show_reasoning`, `summary`, `effort`, `replay_reasoning` and `mirror_reasoning`, then the six legacy knobs (`port`, `pinnedModel`, `chatgptApiBase`, `grokPort`, `grokModel`, `xaiApiBase`) seeded from the one ChatGPT sign-in head or the one Grok sign-in head when exactly one of that kind is declared. Head-only knobs are dropped from this layer.
3. **Saved settings** (`file`): `<state>/config.json`, re-read whenever its modification time or size changes. Head-only knobs are dropped.
4. **Environment** (`env`): for each knob, the first nonempty variable among its aliases, read once when the daemon process starts.
5. **Runtime PATCH** (`runtime`): values set by `PATCH /api/config` without `?head=`, held in memory. Each PATCH is also saved to `<state>/config.json`, so after a restart the value sits at layer 3, below the environment.
6. **Route layer** (`head`): for a provider the gateway serves, `[providers.<id>.overrides]` plus any knob every head on that provider sets to the same value where the provider sets none; for a legacy head, its provider's shared settings and serving bounds with the head's own `[heads.<key>.overrides]` over them. A daemon-wide knob is dropped from this layer, except that a provider (not a head) may set the four serving bounds `upstreamTimeoutMs`, `firstByteTimeoutMs`, `streamIdleMs` and `stallReanchorMs`. This layer exists only for the route being served: the global view has none.

After the merge, splice applies the bounds in [Normalization and bounds](#normalization-and-bounds). Effort set by a turn or by Claude Code's effort selection still beats the `effort` knob, which is only a fallback; provider and dialect clamps then apply. Compaction keeps the session's model and effort.

Sources: [ConfigService.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/ConfigService.kt), [ConfigSnapshotCache.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/ConfigSnapshotCache.kt), [TopologyKnobLayer.kt](../../core/src/main/kotlin/splice/core/topology/TopologyKnobLayer.kt), [HeadOverrideLayer.kt](../../core/src/main/kotlin/splice/core/config/HeadOverrideLayer.kt), [HeadFallbacks.kt](../../core/src/main/kotlin/splice/core/topology/gateway/HeadFallbacks.kt), [KnobKind.kt](../../core/src/main/kotlin/splice/core/config/KnobKind.kt).

### Reading the configuration answer

`GET /api/config` (management key required) returns the effective knob values:

| Field | What it holds |
|---|---|
| `effective` | Every knob's merged, normalized value for the view asked for. |
| `layers` | The raw layers: `defaults`, `toml`, `perHead` (one entry per head or `providers.<id>` layer that carries overrides), `file`, `env`, `runtime`. |
| `knobs` | One entry per knob, below. |
| `paths` | `config` (the `splice.toml` path), `state` and `logs`, as the daemon resolved them. |

Add `?head=<key>` to fold that head's route layer into `effective` and `knobs`; `?head=providers.<id>` shows the gateway's view of a provider. An unknown key returns the global view. Each entry in `knobs` has:

| Field | What it tells you |
|---|---|
| `value` | Effective value. |
| `scope` | Winning layer: `default`, `toml`, `file`, `env`, `runtime` or `head`. `head` includes values inherited from the provider. |
| `env_names` | Present when `scope` is `env`: the knob's aliases, in the order they are read. |
| `disposition` | `live`: the running daemon applies a change at its next read. `restart`: a restart is needed. |
| `kind` | `string`, `number` or `bool`. |
| `per_command` | Whether one head or provider may hold its own value (false for daemon-wide knobs). |
| `words` | For word-valued knobs, the accepted words. |
| `editable`, `read_only`, `read_only_reason` | Whether the global settings control can change the knob. `read_only` is `pinned` (`mirrorReasoning`) or `per_command` (head-only knobs). |

`PATCH /api/config` takes a JSON object of knob keys to scalar values; `null` removes the runtime value. It answers `applied`, `rejected` (key to reason: unknown key, head-only knob, invalid value, or a non-scalar), `restart_required` (the applied keys that need a restart) and `persisted` (`"state/config.json"`, or `null` with `not_persisted` saying why the save failed; the change still applies until the next restart).

`PATCH /api/config?head=<key>` sets, changes or clears (`null`) one head's own values by editing `splice.toml` through the same writer the console uses: comments are kept, the file is backed up first, and the write is refused with findings when the daemon would ignore a value. A knob that a provider carries lands in `[providers.<id>.overrides]`, where the gateway and every head on that provider read it; a display or trace knob lands in `[heads.<key>.overrides]`. The answer adds `provider` (`key`, the `knobs` it took and the `commands` that read them) and `persisted: "splice.toml"`. It refuses daemon-wide knobs, `mirrorReasoning`, and a legacy knob on a head it does not govern. The running daemon's route layer follows the write at once, so a live knob acts on the next request.

`mirrorReasoning` is pinned false on every layer: a PATCH that sets it answers `false` under `applied`, and writing `true` in TOML or `CLAUDEX_MIRROR_REASONING=1` has no effect.

Sources: `features/configuration/src/main/kotlin/splice/configuration/knobs/{ConfigRoutes,KnobViews,HeadOverrideWrite,HeadOverrideLanding,LegacyKnobScope}.kt`, [ConfigurationMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConfigurationMount.kt).

## Which changes take effect live

Most of `splice.toml` is read once when the daemon starts. A running daemon picks up the changes below without a restart; everything else needs `splice restart`.

| What changes | How to make it | When it applies |
|---|---|---|
| A knob marked `live` in the [knob table](#serving-knobs-in-defaults-and-override-tables) (33 knobs) | The console's settings, `PATCH /api/config`, or an edit of `<state>/config.json` | At the knob's next read: per admission, per request, per turn or per sweep, depending on the knob. |
| A knob a head or provider holds | `PATCH /api/config?head=<key>` | Writes `splice.toml` and updates the running route layer; live knobs act on the next request. |
| A knob marked `restart` | Any of the above | Saved, but only read again at the next daemon start. `restart_required` names it. |
| `[defaults]`, `[daemon]` knob fields, `[telemetry.operator]`, `[providers.<id>.overrides]` or `[heads.<key>.overrides]`, edited by hand | Edit `splice.toml` | Next daemon start. The running daemon does not re-read the knob tables. |
| Context windows: `[[providers.<id>.models]] context_window`, `extra_windows`, `window_rules`, `default_context_window`, and `[heads.<key>] context_window` | Edit `splice.toml` (by hand or with `PUT /api/topology`) | The daemon re-reads the file the next time it looks at a catalog, `/health` or the staleness check, which it also does every few seconds on its own, and applies the new windows to the running heads and to the providers the gateway serves. The model catalog is then published again, so the door's lists, `/api/models`, `model-catalog.json` and Claude Desktop's model list carry them (Desktop reads its list at launch). A local runtime's new windows wait until the runtime accepts them. |
| `[compaction]` and its rules and files | Edit `splice.toml` (by hand or with `PUT /api/topology`) | Next compaction. A rule that cannot be read leaves the last good rules in place and is logged. |
| `[daemon] mcp_share` | Edit `splice.toml` | New MCP connections. |
| `[daemon] update_channel`, `auto_update` | Edit `splice.toml` | The updater's next check. |
| `[daemon] refresh_prices` | Edit `splice.toml` | The next hourly price check. The staleness check does not treat it as a live key, so `/health` still reports the file as changed. |
| A mode switched on or off | `PUT /api/modes/<name>` with `{on?, heads?}` (true or false sets a key, `null` clears it), or the console's **Splice Mods** | Every session's next request; the switch is written to `[modes.<name>]` in `splice.toml`. |
| Which of a provider's models the gateway serves (`latest`, `all` or `none`, with single models switched on or off) | `PATCH /api/gateway/models` or the console's Gateway page. This is not a `splice.toml` key: it is kept in `<state>/gateway-models.json` (see [Which models the gateway serves](#which-models-the-gateway-serves)) | At once: the door's model list reads it on every request, and splice republishes Claude Desktop's list. |
| `[server]` written from the console | `POST /api/server/configure`, or the console's Server page | The keys are written to `splice.toml` at once and, unless the request says `start: false`, team server mode starts in the running daemon (or the answer says a restart is needed). See [Server mode](#server-mode). |

The file's digest rides `/health` (`topologyStale` says whether the running daemon still matches the file). An edit that touches only the live keys above leaves the daemon current; any other edit marks it stale until a restart. `PUT /api/topology` answers `restart_required: false` only when the write moved nothing but context windows, `[compaction]`, `mcp_share`, `update_channel` or `auto_update`. A changed window or rule that does not parse, or that validation refuses, does not replace the last good value. Provider-level `context_window`, `served_window` and the `contextWindowOverride` knob are not among the live keys.

Sources: [Topology.kt](../../core/src/main/kotlin/splice/core/topology/Topology.kt) (`withoutWindows`, `withoutLiveKeys`), [TopologyWindows.kt](../../app/src/main/kotlin/splice/app/daemon/TopologyWindows.kt), [LifecycleWiring.kt](../../app/src/main/kotlin/splice/app/LifecycleWiring.kt), [TopologyRoutes.kt](../../features/configuration/src/main/kotlin/splice/configuration/topology/TopologyRoutes.kt), [Knob.kt](../../core/src/main/kotlin/splice/core/config/Knob.kt).

## Check configuration

```bash
splice check-config
splice check-config --fix
```

A line starting `splice: off:` means that Splice starts without that part. For example, if a provider's
`ca_file` is missing, no request goes to that provider. Its neighbors can still answer. An unknown key in
`[server]` keeps the entire listener closed: the key might restrict who may connect. A broken
switch does not turn anything on. Splice retains saved conversations and logins while anything is off.

`splice status`, `splice doctor` and the console name what is off. Fix the file, then run `splice restart`.
If a restart would switch off an additional part, you can fix it first, restart without it, or cancel.
A script gets exit 4 without stopping the daemon. Use `splice restart --leave-out-broken` to proceed.

- `splice check-boot` is the installer's isolated boot check. It reads the same boot findings, writes a sanitized copy of the topology to a fresh temporary directory (provider dialects, models, windows and head rules kept; credentials, header secrets, prompts, telemetry and listeners dropped, with fresh loopback ports and scratch state), starts a test daemon there, and exits **0** only after its own `/health` is ready for that process and version. It exits **3** when `splice.toml` refuses boot and **1** when the candidate exits or never becomes healthy, printing a bounded, redacted tail of its boot output. `install.sh` (and therefore `release local`) runs it before taking the lock or replacing any live file, refusing to install on 3 or 1 and ignoring 2 from jars that predate the verb.
- `splice check-config` reads the selected configuration without writing a missing file, writing config, starting the daemon, or opening a fix session. It runs the boot preflight: structure and schema, capabilities and modes, topology checks, and validation of any local runtime that is up. It returns **0** when the file is absent or acceptable (printing advisory warnings) and **3** when the file is unreadable or has any finding, including a part that would be left out, listing every finding at once. Passing does not promise that a later bind or startup step succeeds.
- `--fix` off a terminal says a terminal is required and only checks. On a terminal it offers corrections for each finding, then for advisory warnings; it never chooses a change for you. Depending on the finding it can move compatible head settings to the provider, open the file in `VISUAL` (else `EDITOR`), remove or replace an assignment, clear a saved setting, skip or quit. An environment finding must be cleared where the variable is exported; splice rewrites no shell or service environment. The file is backed up before the first edit and saved settings before their first clear, under the state directory's `config-backups/`. It rechecks after edits and returns the final check's status, so leaving only warnings returns 0. Moving a head's standing prompt moves its text, file and mode together.
- An unreadable file, an error that cannot be confined to one part, or an unusable control port or state folder stops startup. Otherwise Splice starts without the affected parts and tells you which. It never changes the file at startup. Retired knobs set in the environment or in `<state>/config.json` are **warnings**: splice ignores them, and the daemon clears saved ones at start after copying the file to `config-backups/`. Retired settings in `splice.toml` are left out and reported. Legacy head settings the gateway can already serve are warnings offered for explicit relocation; an upgrade does not rewrite them.

Sources: `app/src/main/kotlin/splice/app/cli/{ConfigPreflight,ConfigFixOffer,ConfigFixSession,FixOffers,MoveFix,BootCanary,CanaryRunner,CanaryScratch,CanaryPorts,SelfCanaryChild,CanaryBootLog}.kt`; `core/src/main/kotlin/splice/core/topology/CanaryTopology.kt`; `integrations/topology/src/main/kotlin/splice/topology/{TopologyToml,TopologyLoader,ConfigFindings,RetiredSettings,SavedSettingsPrune,toml/TomlMove}.kt`.

## Schema at a glance

See the full [example splice.toml](../../app/src/main/resources/splice.example.toml) for provider and model examples. **Unset** means omit the field (TOML has no null). **Required** means it has no default.

| Table | What it holds | Section |
|---|---|---|
| `[daemon]` | Control port, state directory, reasoning display, MCP hosting, updates, prices, alerts | [Daemon](#daemon) |
| `[defaults]` | Global serving knobs | [Serving knobs](#serving-knobs-in-defaults-and-override-tables) |
| `[telemetry.operator]` | splice's own Prometheus and OTLP export | [Operator telemetry](#operator-telemetry-and-local-budget-data) |
| `[providers.<id>]` | Upstreams, auth, models, prices, quirks, discovery, pools, provider knobs | [Providers](#providers-models-and-prices) |
| `[heads.<key>]`, `[claude]` | Legacy per-command listeners and Claude folder sharing | [Legacy heads](#legacy-heads-and-claude-sharing) |
| `[door]`, `[launch]`, `[harnesses.<id>]`, `[remote.<command>]`, `[join.<name>]` | Door commands, terminal launch profiles, local harnesses, remote commands, joined gateways | [Door, launch profiles, harnesses and remote commands](#door-launch-profiles-local-harnesses-and-remote-commands) |
| `[projects."<root>"]` | Project standing prompts | [Standing system prompts](#standing-system-prompts) |
| `[compaction]` | Compaction instructions | [Compaction instructions](#compaction-instructions) |
| `[desktop]` | Claude Desktop Code-tab windows | [Desktop Code tab windows](#desktop-code-tab-windows) |
| `[modes.<name>]`, `[capabilities.<name>]`, `[mods]`, `[[mods.jar]]` | Mode switches, capability workers, external mode archives | [Modes and capabilities](#modes-and-capabilities) |
| `[server]` and its subtables | Team server mode | [Server mode](#server-mode) |

`capabilities`, `modes`, `mods` and `desktop` are read apart from the main schema and attached to it; the console's topology editor (`GET`/`PUT /api/topology`) covers the main schema only. There is no root `pricing`, `budgets`, `prompts`, `mcp`, `accounts` or `extensions` table: prices live on model rows and heads, team budgets in `[server.budgets]`, prompts in the prompt fields, MCP settings in `[daemon]` and the MCP knobs, and account pools in splice's state (see [Account pools](providers-and-accounts.md#account-pools)). The test `TopologyFieldsManifestTest` keeps `core/src/test/resources/topology-fields.tsv`, the list of every field the main schema parses.

For example, set the control port and a shared concurrency limit as follows. If the tables already exist, add or replace the keys within them instead of repeating the table headers.

```toml
[daemon]
control_port = 3096

[defaults]
maxInflight = "12"
```

## Daemon

`[daemon]` ([Topology.kt](../../core/src/main/kotlin/splice/core/topology/Topology.kt), `DaemonConfig`). Every key is optional; the default is what an absent key means.

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `control_port` | integer | 3096 | Loopback control, console and local gateway listener; the `controlPort` knob. `SPLICE_CONTROL_PORT`, saved settings and PATCH can override it. |
| `state_dir` | string | see [state directory](#locations-and-precedence) | Root of the daemon's state, lock and history; `~/` expands. Wins over the state-path variables when usable. Restart. |
| `show_reasoning` | string | `text` | `text`, `thinking` or `off`; the `showReasoning` knob. |
| `summary` | string | `detailed` | `detailed`, `concise`, `auto` or `none`; the `summary` knob. |
| `effort` | string | unset | `none`, `minimal`, `low`, `medium`, `high`, `xhigh` or `max`; the `effort` knob, a fallback below each turn's own effort. |
| `replay_reasoning` | bool | true | Replay earlier reasoning to providers that support it; the `replayReasoning` knob. |
| `mirror_reasoning` | bool | false, pinned | Accepted and ignored: splice never copies reasoning summaries into the transcript. |
| `mcp_hosting` | bool | true | Host eligible MCP servers in the daemon. Restart. |
| `mcp_hosting_exclude` | string array | empty | MCP server names never hosted. Restart. |
| `mcp_share` | bool | true | New connections share one instance of each eligible MCP server instead of one per session. Live. |
| `update_channel` | string | `stable` | `stable` or `beta` (beta includes prereleases). Live. |
| `auto_update` | bool | false | Let the daemon install a newer release on its channel. Live. |
| `refresh_prices` | bool | true | Fetch the published price table once an hour; false keeps the bundled or last-fetched table. Live. |
| `alert_command` | string array | unset | Program and arguments the daemon runs, without a shell, for alerts that cannot wait for the console (such as the last account that can serve a session nearing its limit); the alert text arrives on standard input. Only settable in the file: no route or console page writes it. |
| `reserved_peer_names` | string array | empty | Peer names no peer may register, beside the built-in ones. Each must be a valid peer name. Read at boot. |
| `antigravity` | bool | true | At boot, ask the installed `agy` for its models so Claude Desktop offers them; false never runs `agy`. Read at boot. |
| `client_scripts` | bool | true | Claude Code sessions on this door [run GPT's scripts themselves](#gpt-scripts-in-claude-code-sessions). Restart. |

The `mcp*Ms` host limits and the other serving knobs are not `[daemon]` keys; set them by their camelCase names under `[defaults]`. Retired `[daemon]` spellings (`fold_reasoning_models`, `fold_max_continue`, `fold_marker_text`, `fold_max_tier`) are config errors.

### GPT scripts in Claude Code sessions

Claude Code sessions on this machine's door run GPT's scripts themselves, in Claude Desktop's Code tab and in a terminal. This is on by default. To turn it off:

```toml
[daemon]
client_scripts = false
```

GPT models in [Code Mode](#provider-wire-quirks) work by writing scripts that call Claude Code's tools. Elsewhere, and with the setting off, splice parks a script each time it calls a tool and resumes it on the session's next request. A session on the door gets each script as one tool call, `mcp__splice-scripts__run`, and a small Claude Code mod that splice loads into the session runs the script's tool calls beside it. splice still runs the script itself. Nothing is parked between requests, so a script no longer ends early because its session moved on, and a script with many calls in a row finishes sooner.

- The script tool itself needs no approval. Each call a script makes meets the session's permissions, hooks and prompts as a direct call does.
- Claude Code holds back most MCP tools' schemas until its own `ToolSearch` finds them. When a script finds such tools, with `ToolSearch` or `tool_search`, the session runs one `ToolSearch` call that loads them.
- GPT calls the drawing tools from visual, visualize, tableapp and templateapp directly so Desktop can open the MCP App. A script would receive only the server’s reply and leave the drawing out of the chat.
- GPT loads a skill with a call of its own, outside its scripts, because Claude Code gives a skill's instructions to the model and not to a script.
- A terminal shows a script as its steps, each as it runs, with the lines an edit changed. The expanded view (`ctrl+o`, or `verbose`) adds the script.
- Every model in the session sees the tool listed. Only splice fills it in, and a model that calls it is told it ran nothing.
- Stopping the call stops the script and the command it is running. If splice restarts while a script runs, the model is told which part may have happened, and the script is not run again.
- In a terminal it applies to sessions splice's launcher starts (`claude` on the door, `claude-splice`), while a provider here runs Code Mode. A Claude Code pointed at splice by hand, a session on another machine's door, one started with `--bare` or `--safe-mode`, and agents that are not given the script tool keep the parked way. So does a conversation that already holds a parked script, until it is compacted.

Restart the daemon after changing it. New sessions follow it, and running ones stay as they started.

## Providers, models and prices

`[providers.<id>]` ([Topology.kt](../../core/src/main/kotlin/splice/core/topology/Topology.kt), `ProviderConfig`); validation in `CustomProviderChecks.kt`, `UpstreamConfig.kt` and `gateway/GatewayMoveChecks.kt` beside it. A provider is served by the gateway on the door with no head; see [Models without a head](providers-and-accounts.md#models-without-a-head).

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `dialect` | string | required | `openai-responses`, `openai-chat` or `anthropic-passthrough`. |
| `base_url` | string | `""` | Upstream base URL. Required unless `upstreams` lists servers, in which case it reads as the first upstream's URL. |
| `auth` | table | required | Credential scheme, below. |
| `quirks` | table | the provider's profile | Wire overrides; see [Provider wire quirks](#provider-wire-quirks). |
| `extra_headers` | map of string | empty | Static headers on every upstream request, model listing included. A forwarded client value wins; an `Authorization` or `x-api-key` entry is refused on `client` auth. |
| `forward_headers` | string array | empty | Header names passed through from the client, matched case-insensitively; credential and connection headers are refused. |
| `send_version` | bool | false | Add `Via: 1.1 splice (splice/<version>)` and splice's client version header to upstream requests. |
| `model_stamp` | bool | false | The provider's servers stamp each answer with the digest of the weights that gave it, so a call may name its weights; see [server mode](../specs/server-mode.md#named-weights). `openai-chat` only, and not with `slot_affinity`. |
| `models` | array of tables | empty | Authored model rows; the catalog also includes discovered models. |
| `extra_windows` | array of tables | empty | Windows for specific model IDs, without adding picker rows. |
| `window_rules` | array of tables | empty | Windows by model ID prefix. |
| `default_context_window` | integer, tokens | 0 (auto) | Fallback window. With 0 and no override, the catalog takes the first selected row's window, else 200,000. |
| `local` | bool | auto | Marks a user-managed local runtime. Unset, an `openai-chat` provider on a loopback `base_url` is local. |
| `models_url` | string | the dialect's roster URL | Where splice lists the provider's models (`<base>/v1/models` for `anthropic-passthrough`, `<base>/models` otherwise). |
| `discovery` | table | no filters | Which discovered models join the catalog, below. |
| `upstreams` | array of tables | empty | A health-checked pool of servers in place of one `base_url`; see [Pooled upstreams](#pooled-upstreams). |
| `health_seconds` | integer | 5 | Seconds between each upstream's `/health` check; at least 1. |
| `hourly_usd` | number | unset | Hourly rental cost metered while the host is up; without it the provider is priced by token alone. |
| `picker` | bool | unset | For a local provider: `true` lists every model its endpoint lists beside the declared ones. Without it a local endpoint's list supplies windows for declared models and adds no rows. It does not show or hide a provider. A head's own `picker` wins. |
| `ca_file` | string | unset | Extra PEM trust bundle for this provider (turns and server-mode checks), beside Java's roots and the OS store. Relative to the config directory; `~/` expands. |
| `error_messages` | string | `filtered` | `whole` shows the provider's own error text; `filtered` keeps splice's filter. |
| `served_window` | table | unset | Where the provider reports the window it serves, read at daemon start: string `url` and dotted JSON field path `field`, both required when the table is present. |
| `pinned_model` | string | unset (first declared row, else first discovered row) | Starting row for the provider on the gateway; `"@first"` uses the first usable live row. |
| `model_slots` | map of string | empty | Claude tier (`opus`, `sonnet`, `haiku`, `fable`) to model ID or `"@first"`; multiple tiers may use one model. |
| `context_window` | integer, tokens | unset | Window the gateway serves this provider at, and the window its heads inherit. Restart. |
| `system_prompt`, `system_prompt_file`, `system_prompt_mode` | string, string, string | unset | The provider's standing prompt; see [Standing system prompts](#standing-system-prompts). |
| `system_prompt_strip`, `system_prompt_strip_file` | string, string | unset | A strip pattern list applied before the provider's standing prompt, for the gateway and every head on it that sets none; see [Standing system prompts](#standing-system-prompts). |
| `overrides` | map of string | empty | The provider's serving knobs, read by the gateway and inherited by its heads; see the [knob table](#serving-knobs-in-defaults-and-override-tables). |

`[providers.<id>.auth]` (an inline table is fine; `TopologySchema.kt`, `AuthKind.kt`):

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `kind` | string | required | `api-key`, `command`, `client` (forward the client's own login), `chatgpt-oauth`, `grok-oauth`, `kimi-oauth` or `muse-oauth`. |
| `file` | string | the kind's default below; otherwise unset | Credential file. For `api-key`, a file holding the key, read after the environment variable. |
| `env` | string | derived | API key variable. Unset, the name is the serving key uppercased plus `_API_KEY`: the provider key on the gateway (`[providers.openrouter]` reads `OPENROUTER_API_KEY`), the head key on a legacy head. Set it when the key contains `-`, which no shell can export, or when a head and the gateway should share one variable. |
| `credential_command` | string | unset; required for `command` | Shell command printing one token line, or JSON with `token` and an optional RFC 3339 `expires_at`. Only with `command`. |
| `login_command` | string | unset | Interactive sign-in command. Only with `command`. |

Default OAuth files: `~/.config/splice/auth/codex.json`, `grok.json`, `kimi.json` and `muse.json` for the four sign-in kinds respectively, under the resolved home, never the vendor CLIs' own files.

`[providers.<id>.discovery]` (`ModelDiscoveryConfig.kt`): `include` (string array, empty for no allowlist) and `exclude` (string array, empty) are full-ID patterns with `*` wildcards; exclude wins, and `exclude = ["*"]` turns discovery off. They govern discovered rows, never authored ones. `family` (string, unset) overrides the provider family shown in the console, such as a remote runtime reached through a loopback tunnel; otherwise splice infers it from the auth kind, provider key and local-runtime settings.

Local model discovery is off unless explicitly enabled. Set `discovery.local = true` to query the local model list. When `discovery.local` is unset, only an explicit `picker = true` on the effective head or provider enables it; `discovery.local = false` keeps it off even then. This is separate from the provider-level `local` classification.

`"@first"` is valid only in provider or head `pinned_model` and `model_slots`, and requires enabled discovery. It uses the first usable current published ID after discovery filters and any head allowlist. If there is no such ID, that default or tier is unavailable, not a literal model named `@first`; a declared row or stale publication cannot satisfy it. See [the provider example](providers-and-accounts.md#follow-a-providers-live-model).

`[[providers.<id>.models]]` ([ModelCatalog.kt](../../core/src/main/kotlin/splice/core/model/ModelCatalog.kt)):

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `id` | string | required | Model ID as the picker selects it, with an optional tier suffix such as `[1m]`. |
| `label` | string | `""` | Display name; blank falls back to the provider's or the ID. |
| `description` | string | `""` | Display description; blank falls back. |
| `context_window` | integer, tokens | required | The row's window, used for compaction sizing. Live. |
| `rates` | table | unset | The row's price card, below. |
| `client_model` | string | unset | Read so an older file still loads; Claude Code shows and uses the row's own name. Must start with `claude-`, one row per name. |
| `compaction_reserve_tokens` | integer | unset | Overrides the calibrated compaction reserve; nonnegative. |
| `max_output_tokens` | integer | unset | Positive cap on output tokens requested upstream; otherwise the client's requested limit. |

`[[providers.<id>.extra_windows]]`: `id` (string, required), `context_window` (integer, required; the compaction target) and `max_context_window` (positive integer, unset; the backend's real ceiling, else the discovered one, else the target). `[[providers.<id>.window_rules]]`: `prefix` (string, required, matched against model IDs) and `context_window` (integer, required).

**Rate cards** ([TokenCost.kt](../../core/src/main/kotlin/splice/core/model/TokenCost.kt)): a model row's `rates` and each value of `[heads.<key>.rates]` use the same flat card, in USD per million tokens. A head's card wins for its model, then the row's authored card, then a rate the provider's model list publishes, then the published price table splice ships. A model with none is unpriced; native Claude cost is used where the client supplies it.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `input` | number | required | Uncached input. |
| `cache_read` | number | required | Cached input read. |
| `output` | number | required | Generated output. |
| `cache_write` | number | unset | Cache write. |
| `cache_write_1h` | number | unset | One-hour cache write. |
| `long_context_over_input_tokens` | integer | unset | Input size above which the long-context prices apply; requires the next three. |
| `long_context_input`, `long_context_cache_read`, `long_context_output` | number | unset | Long-context prices. |
| `long_context_cache_write`, `long_context_cache_write_1h` | number | unset | Optional long-context cache writes. |
| `fast_input`, `fast_cache_read`, `fast_output`, `fast_cache_write` | number | unset | Fast-tier prices; input, read and output go together, write is optional. |
| `ultrafast_input`, `ultrafast_cache_read`, `ultrafast_output`, `ultrafast_cache_write` | number | unset | Ultrafast-tier prices, same rule. |

Account pools (more than one sign-in for one provider) are not declared in `splice.toml`: each login is added with `splice login` or on the console's Accounts page and kept in splice's state. See [Account pools](providers-and-accounts.md#account-pools).

### Pooled upstreams

`[[providers.<id>.upstreams]]` lists several servers that run the same model behind one provider ([UpstreamConfig.kt](../../core/src/main/kotlin/splice/core/topology/UpstreamConfig.kt)). Each entry takes a required `name` (a letter or digit, then up to 63 letters, digits, `.`, `_` or `-`; unique within the provider) and a required `url` (the server's API root, an `http` or `https` URL with a host), and an optional `health_path` (a path starting with `/`, asked in place of `/health`). Rules checked at boot:

- Pools are for `openai-chat` providers only.
- Leave `base_url` out, or set it to the first upstream's URL.
- Each server is asked `GET /health` beside its API root (`http://host:8080/v1` is checked at `http://host:8080/health`) every `health_seconds`. A turn goes to a healthy server with the fewest turns in flight. A [`[server.probe]`](#server-mode) of kind `completion` replaces the health check for team servers.

`[server.upstreams.<provider>]` can supply this list from a file, a URL or a command and re-read it without a restart; a provider that has one may leave out both `base_url` and `[[providers.<id>.upstreams]]`. See [Server mode](#server-mode) for its keys and [Upstream addresses that change while the server runs](team-server-mode.md#upstream-addresses-that-change-while-the-server-runs). `GET /api/server/upstreams` lists each upstream's provider, name, URL, health and turns in flight. See [Several model servers behind one provider](team-server-mode.md#several-model-servers-behind-one-provider).

```toml
[providers.vllm]
dialect = "openai-chat"
auth = { kind = "api-key", env = "VLLM_API_KEY" }
health_seconds = 10

[[providers.vllm.upstreams]]
name = "gpu-a"
url = "http://gpu-a.example.com:8080/v1"

[[providers.vllm.upstreams]]
name = "gpu-b"
url = "http://gpu-b.example.com:8080/v1"
```

### Headers for a gateway in front of a provider

Point `base_url` at your team's gateway and set the headers it expects. This example uses an Anthropic-format endpoint:

```toml
[providers.acme]
dialect = "anthropic-passthrough"
base_url = "https://llm-gateway.acme.example"
auth = { kind = "api-key", env = "ACME_GATEWAY_KEY" }
extra_headers = { "x-acme-team" = "platform" }
forward_headers = ["x-acme-user", "x-acme-cost-center"]
send_version = true
```

- **Fixed headers:** `extra_headers` applies to upstream requests, including model listing. It takes precedence over a generated header of the same name except the login credential header.
- **Headers from the client:** `forward_headers` permits the named headers to pass through unchanged. In Claude Code, set `ANTHROPIC_CUSTOM_HEADERS` to one `Name: Value` per line. A forwarded value takes precedence over the fixed value of that header. Login and connection headers such as `Authorization`, `x-api-key`, `Cookie`, `Host` and `Content-Length` are refused during validation. If a value contains a splice key or a key issued by a [team server](team-server-mode.md), splice drops that header and logs its name.
- **Gateway version:** `send_version = true` adds `Via: 1.1 splice (splice/<version>)` to upstream requests and leaves the caller's `User-Agent` unchanged. The default is off.

If your gateway requires a minimum splice version, have it check `Via` and return a short JSON error such as `{"error":{"message":"Upgrade splice before using this gateway: run splice upgrade"}}`. Splice's provider-error preview quotes up to 160 characters.

### Provider serving knobs

A provider's `overrides` table controls the direct gateway route, even without a head. Legacy commands inherit shared settings, serving bounds, trace settings and display defaults. Command overrides take precedence where allowed. Set `wireTap` and the five Code Mode controls separately for each route. When a command and its provider have the same key, the gateway keeps that command's trace settings wherever the provider has not set its own. Values are quoted strings, as under `[defaults]`:

```toml
[providers.openrouter]
dialect = "openai-chat"
base_url = "https://openrouter.ai/api/v1"
auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }

[providers.openrouter.overrides]
maxInflight = "24"
streamIdleMs = "120000"
trace = "false"  # stop capture for the gateway and commands without an explicit override
```

### Which models the gateway serves

A provider can discover far more models than you want in a picker. The gateway has a serving mode for each provider that decides which of its models `GET /door/v1/models` and Claude Desktop's picker list. The mode is **not a `splice.toml` key**. It is runtime state, kept in `<state>/gateway-models.json` (0600; `~/.splice/state/gateway-models.json` on a new install; see [What splice keeps on your disk](disk-and-privacy.md#what-splice-keeps-on-your-disk)) and changed from the console's [Gateway page](console-and-sessions.md#gateway) or the route below. A change made there applies to the gateway's lists at once, with no daemon restart; Claude Desktop shows it after you quit and reopen it. The daemon reads the file only when it starts, so do not edit it by hand while the daemon runs.

| Mode | The provider's picker lists |
|---|---|
| `latest` (the default for a provider with no entry) | The newest model of each model family. Splice groups the provider's model IDs by family, ignoring version numbers, date stamps and tags such as `preview`, `beta` and `experimental`, but keeping variants such as `-mini` or `-codex` apart. It prefers the version the provider dates latest, or the higher version when the provider does not date them all, then a stable model over a preview, then an undated alias over a dated snapshot. It also always keeps the models you configured: every tier in the provider's `model_slots`, its `pinned_model`, and, on a provider that does not sign in with an account login (an API key, a custom endpoint or a local runtime), every model you declared in `[[providers.<id>.models]]`. |
| `all` | Every discovered model. |
| `none` | None. |

`enabled_ids` adds single models to `latest`, and `disabled_ids` hides single models from `latest` or `all` and wins over `enabled_ids`. New models the provider offers still join by the mode's rule.

The filter changes what pickers list, not what runs. A request that names a model the list hides still reaches it, so a session or script that is already using an older model keeps working. A tier suffix such as `[1m]` is ignored when matching IDs.

`PATCH /api/gateway/models` (management key; the answer is never cached) takes one of three bodies:

```json
{"provider": "codex", "mode": "latest", "enabled_ids": ["gpt-6.1"], "disabled_ids": ["gpt-6.2-codex"]}
```

```json
{"providers": {"claude": {"mode": "all"}, "codex": {"mode": "latest"}}}
```

```json
{"preset": "all", "provider_keys": ["claude", "codex"]}
```

- `provider` with `mode` sets one provider; `providers` sets several at once. Each request replaces that provider's mode and both lists, which are optional and stored trimmed, without tier suffixes, de-duplicated and sorted. An unknown `mode`, or a list that is not all strings, answers 400. A `custom` request or entry from splice 0.7.2 or older becomes `latest` with its models added, or `none` when its `enabled_ids` is empty; a `custom` request without `enabled_ids` answers 400.
- `preset` takes `all` or `latest` and applies it to the providers named in `provider_keys`, or, without `provider_keys`, to every provider the gateway knows: the ones it serves, the Desktop-only ones and the ones currently left out (signed out, for example). `{"preset": "latest"}` with no `provider_keys` clears every entry, which is the default. `none` is not a preset (400).
- Setting a provider to `latest` with neither list removes its entry from the file, so `latest` is what any provider without an entry gets.

The answer is the page's overview with `"applied": true` (200), or `{"error": "..."}` (400 for a body splice cannot use, 500 when the file could not be saved, 503 before the daemon's providers are up). `GET /api/gateway` returns that overview: the door's address, the totals of discovered and served models, the terminal and Desktop starting models, the reasoning defaults, and for each provider its `mode`, `total_count`, `served_count` and each model with `served` and `is_latest` flags.

`PATCH /api/gateway/defaults` sets the starting models and four reasoning defaults from the same page. Its fields are `terminal_starting_model` and `desktop_starting_model` (a model ID, or `null` to reset), `effort` (a level, or `null` to clear), `reasoning_summary`, `show_reasoning`, `replay_reasoning` and `mirror_reasoning`. The reasoning fields are the `effort`, `summary`, `showReasoning`, `replayReasoning` and `mirrorReasoning` [knobs](#serving-knobs-in-defaults-and-override-tables), written the way `PATCH /api/config` writes them, so the answer lists any that `restart_required` and any `rejected` (400). `mirrorReasoning` stays false whatever it is sent. The two starting models are kept in splice's records for the terminal's `claude-lane.json` and Desktop's `desktop.json`, not in `splice.toml`.

## Legacy heads and Claude sharing

`[heads.<key>]` ([HeadConfig.kt](../../core/src/main/kotlin/splice/core/topology/HeadConfig.kt), `HeadModels.kt`, `TopologySchema.kt`). Custom heads still work but are deprecated: the gateway serves providers on the door without them (see [Retire custom heads](door-and-launchers.md#clear-old-commands)). The schema requires a port per head and assigns none; the example file uses 3099 for `claudex` and 3100 for `claude-grok`.

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `provider` | string | required | Key of a provider in `[providers]`. |
| `port` | integer | required | Unique loopback TCP port, 1 to 65535, not the control port. |
| `discovery_prefix` | string | required | Prefix of this head's model selectors. |
| `pinned_model` | string | `""` | Starting model. Required for a real head except on a provider using `client` auth, where it changes the starting model, not the roster. |
| `models` | array of tables | unset | Ordered head-local allowlist. Each row: `id` (string, required; a declared or discovered model) and `slot` (string, unset; a legacy tier binding that cannot be combined with `model_slots`). |
| `model_slots` | map of string | empty | Tier bindings without changing the roster; same four tiers as provider, using allowed rows. Both this map and `pinned_model` accept `"@first"` with discovery enabled. Prefer provider bindings for gateway service. |
| `context_window` | integer, tokens | unset | The head's client window. Live. |
| `overrides` | map of string | empty | The head's own knob values as strings. |
| `claude` | table | member defaults | Wrapper settings, below. |
| `system_prompt`, `system_prompt_file`, `system_prompt_mode` | string, string, string | unset | The head's standing prompt; see [Standing system prompts](#standing-system-prompts). |
| `system_prompt_strip`, `system_prompt_strip_file` | string, string | unset (the provider's) | The head's strip pattern list, applied before its standing prompt; see [Standing system prompts](#standing-system-prompts). |
| `rates` | map of rate cards | unset | Head-only price cards by model row ID. |
| `picker` | bool | unset | The head's own override of the provider's `picker`. |

`[heads.<key>.claude]`: `command` (string, unset means the head key) is the wrapper command; `config_dir` (string, unset means `~/.claude-<head>`) is the head's Claude folder; `isolate` (string array, empty) opts named shared items out for this head; `readable` (table, unset) gives a readable alternate selector with `prefix` (string, required) and `strip` (string, `""`, a leading text removed from the model ID). `[claude] share` (string array) defaults to `["settings","mcps","skills","hooks","agents","commands","plugins","claude_md","sessions","projects"]`, the sharing policy for every wrapper. Sources also [HeadConfigDirs.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/HeadConfigDirs.kt).

<a id="door-launch-profiles-local-harnesses-and-lan-sharing"></a>

## Door, launch profiles, local harnesses and remote commands

**Terminal-only Claude Code plugin (opt-in).** For a local integration that should run beside the terminal
dialog but never register with Desktop, link `~/.claude/splice-terminal-plugin` to a trusted plugin
directory. Splice passes its resolved path as one `--plugin-dir` on ordinary gateway terminal launches
using the default Claude folder. Removing the link opts out on the next launch. Existing plugins and
permission rules are unchanged. Background workers, alternate config roots, filtered profiles,
`--bare`, `--safe-mode`, `--desktop`, `--print` (`-p`) and `--setting-sources` launches do not inherit the link.

- `[door]` ([DoorConfig.kt](../../core/src/main/kotlin/splice/core/topology/DoorConfig.kt)): `commands` and `selector_aliases`, both empty maps by default. `[door.commands.<name>]` takes `provider` (string, `""`, a provider key), `head` (string, `""`, an older spelling naming a head whose provider is used) and `models` (string, `head` or `door`, from an older file: still accepted, and changes nothing). The provider must resolve, must not use `client` auth, and the command must not collide with a head's command or plain `claude`. `[door.selector_aliases]` maps an old selector prefix ending in `--` to a provider key, so a selector issued under a removed head's custom prefix keeps working; it cannot take another provider's canonical prefix.
- `[launch.profiles.<name>]` ([LaunchProfileConfig.kt](../../core/src/main/kotlin/splice/core/topology/LaunchProfileConfig.kt)), used by `splice launch claude --profile <name>`; `profiles` is empty by default:
  - `dir` (string, unset means `<splice root>/launch-profiles/<name>`): the isolated Claude folder, rebuilt on launch. Must be absolute after `~/` expansion and must not contain or sit inside the vanilla Claude or Gemini folders.
  - `claude_json` (string, unset): read-only `.claude.json` seed for the profile. Use an absolute path or `~/…` outside splice profile folders, isolated head folders and `~/.gemini`. Unset, splice uses `$CLAUDE_CONFIG_DIR/.claude.json` from the launching shell when that path is eligible, else `~/.claude.json`. A missing file seeds nothing; an unreadable or invalid file, or a Claude credentials file, stops the launch.
  - `keep_hooks` (string, `own`): `own` keeps the settings' own hooks, `all` also keeps kept plugins' hooks, `none` keeps neither.
  - `drop_hooks` (string array, empty): drop hooks by event name or by a substring of the hook command.
  - `keep_plugins` (string array, empty): plugins to load, by name or `name@marketplace`.
  - `drop_blocks` (string array, empty): named blocks removed from the copied `CLAUDE.md`; see [filtered launch profiles](door-and-launchers.md#filtered-launch-profiles) for the markers.
  - `drop_names` (string array, empty): skills, agents and commands omitted by name prefix.
- `[harnesses.<id>]` ([HarnessCatalog.kt](../../core/src/main/kotlin/splice/core/harness/HarnessCatalog.kt)): `name` (string, required nonblank), `description` (string, `""`), `protocol` (string; only `acp` for local entries), `argv` (string array; an absolute executable then its arguments, run without a shell). The ID starts with a lowercase letter, then lowercase letters, digits or hyphens, and cannot replace a shipped ID.
  - `[harnesses.<id>.peer]` (optional): `protocol` is required when the table is present. `acp` uses the translator inbox; `command` requires `deliver_cmd` (absolute executable and arguments, no shell); `webhook` requires `webhook_url` (`http` to `127.0.0.1`, `[::1]` or `localhost`, with no userinfo or fragment). `auto_subscribe` (bool, false) registers the running harness on `splice desktop acp --harness <id>`. See [Harness peers](peers-and-harnesses.md#harness-peers).
- `[remote.<command>]` ([LanShareConfig.kt](../../core/src/main/kotlin/splice/core/topology/LanShareConfig.kt)): `url` (string, required) is the address of the command on another machine's splice (a [team server](team-server-mode.md), or the door of a machine on an older build that still shares), with optional query `auth` and `models` (a credential and comma-separated model IDs); `window` (integer, unset) pins the remote client window. See [Use one machine's door from another](door-and-launchers.md#use-one-machines-door-from-another).
- `[join.<name>]` ([JoinConfig.kt](../../core/src/main/kotlin/splice/core/topology/JoinConfig.kt)): `url` (string, required) is the address of a gateway on another of your machines, the server alone. `splice join` writes it; the key is never in this file. The name is 1 to 63 of `a-z`, `0-9` or `-`. A start leaves out a table whose address or name is malformed, whose name a provider has, or whose address an earlier table joined, and `splice check-config` names it. See [Join another machine's gateway](cli-reference.md#join-another-machines-gateway).
- `[share]` is no longer a setting: share mode is removed. `check-config` reports it and a start leaves it out; remove the table. An enabled one is reported as a part that is off, with what replaces it ([a device key](team-server-mode.md#a-key-for-your-own-other-machine)).

## Provider wire quirks

`[providers.<id>.quirks]` keys are read at boot and depend on the provider and dialect. Unless stated otherwise the default is **unset**, which keeps the provider's profile. Sources: [QuirksConfig.kt](../../core/src/main/kotlin/splice/core/topology/QuirksConfig.kt), `SummaryDelivery.kt`, `ChatEffortVocabularyConfig.kt`; applied in [QuirksOverlay.kt](../../app/src/main/kotlin/splice/app/provider/QuirksOverlay.kt) and [UpstreamFactory.kt](../../app/src/main/kotlin/splice/app/head/UpstreamFactory.kt).

| Key | TOML type | Meaning or effective default |
|---|---|---|
| `store` | bool | Responses `store` value (generic false). |
| `account_id_header` | bool | Send the ChatGPT account ID header (on for ChatGPT sign-in). |
| `responses_profile` | string | API-key Responses only. Choose `openai` or `xai` for request format, reasoning effort and session headers, independently of caching. If omitted, provider IDs `xai` and `grok` use xAI. For compatibility, so does any table with `cache_key = "session-id"`; all other API-key tables use OpenAI. |
| `cache_key` | string | Responses prompt-cache strategy: `first-message-hash`, `session-id` or `off` (omit the key). Unset or unrecognized values keep the profile default. For a custom OpenAI-compatible API keyed by session, set `responses_profile = "openai"` alongside `cache_key = "session-id"`. |
| `effort_ceiling` | string | Accepted and ignored; the provider and model ceiling decides. |
| `summary_field` | bool | Send the Responses reasoning summary field. |
| `compact_effort` | string | Retired; setting it fails validation. Compaction keeps the session's effort. |
| `tool_choice` | bool | Forward Responses tool choice. |
| `reasoning_cache` | bool | Cache the Responses reasoning envelope across tool rounds (on in the Codex profile, off for Grok). |
| `parallel_tool_calls` | bool | Responses-lite `parallel_tool_calls` value (default false). |
| `websocket` | bool | Use Responses WebSockets; ships off. |
| `websocket_prefill` | bool | With Code Mode WebSockets, prefill the first prefix before generation. Does not turn WebSockets on. |
| `summary_delivery` | string | `sequential_cutoff` or `off`; unset keeps the provider default. |
| `code_mode` | bool | splice's Code Mode bridge on the ChatGPT sign-in Responses shape, where it is on by default; refused on any other shape. |
| `code_mode_workers` | integer | Native Code Mode host budget; positive, default 6. |
| `code_mode_timeout_ms` | integer | Retired; setting it is refused. |
| `code_mode_heap` | integer | Heap reservation per Code Mode cell, MiB; positive, default 512. |
| `code_mode_memory_mb` | integer | Positive reservation budget for all hosts and engines, MiB; default 24,576. It must fit one script: at least twice `code_mode_heap` plus 192, or boot refuses the file. |
| `code_mode_models` | string array | Also run native Code Mode for these upstream IDs (context suffix ignored); must list at least one nonblank ID when present. |
| `zstd_request_body` | bool | Zstd-compress upstream request bodies; off when unset. |
| `reasoning_effort` | bool | Send reasoning fields on Chat Completions; generic default true. `false` also takes the reasoning selector off the provider's models in Claude Desktop, which every model otherwise has. |
| `chat_effort_vocabulary` | table | Explicit Chat effort mapping, below; unset keeps the existing policy. |
| `stream_usage` | bool | Ask Chat Completions streams for usage. Unset, on for local, `command`-auth and Grok sign-in Chat profiles; off for generic hosted Chat. |
| `replay_reasoning` | bool | Replay earlier assistant `reasoning_content` in translated Chat requests. Unset retains the local default (on) or the non-local dialect default. Set explicitly to opt in or out independently of discovery. |
| `slot_affinity` | bool | Pin a llama-server conversation to a slot with `id_slot`; off when unset. |
| `tool_surface` | table | Responses-lite deferred tool surface, below; unset keeps the provider's policy. |
| `mfjs` | bool | Rewrite tool schemas to the Moonshot schema subset. |
| `block_allowlist` | string array | Drop content blocks whose type is not listed; the neutral profile forwards all. |
| `strip_cache_control` | bool | Remove cache control markers from the Messages payload. |
| `synthesize_signatures` | bool | Generate a missing thinking-block signature for providers that need one. |
| `map_thinking_adaptive` | bool | Map thinking to Kimi's adaptive setting and effort. |
| `strip_sampling_params` | bool | Drop temperature, top-p and top-k from Messages passthrough requests, and temperature and top-p from Chat Completions requests, for a provider that refuses them. |
| `reanchor_prefill` | bool | Allow stall recovery by re-sending the saved answer as an assistant prefill; off unless the profile sets it. |
| `tool_name_cap` | integer | Shorten wire tool names to this length; Muse Responses default 64; no cap in the neutral profile. |
| `forward_client_identity` | bool | Retired LAN relay field; accepted, false, not acted on. |

`[providers.<id>.quirks.chat_effort_vocabulary]`: `default` (string, required; upstream value when the client sends no effort), `levels` (map of string, required; client effort to upstream effort), `model_pattern` (string, unset; a regex limiting which models it applies to). `[providers.<id>.quirks.tool_surface]`: `enabled` (bool, true), `defer_prefixes` (string array, `["mcp__"]`), `defer` (string array, empty; exact tool names also deferred; leave `Skill` out with Code Mode, whose scripts cannot call it), `eager` (string array, empty; tools kept eager), `min_deferred` (integer, 8; fewest deferred tools before search is offered), `search_limit` (integer, 8; most tools a search returns), `search_rounds` (integer, 3; most search rounds). The daemon-wide `toolSurface = "off"` turns deferral off whatever this table says.

## Standing system prompts

Standing system text is **not a knob**. Every prompt table takes `system_prompt` (string, unset: inline text), `system_prompt_file` (string, unset: a file instead) and `system_prompt_mode` (string, unset meaning `append`; `append`, `replace` or `strip`).

| Layer | Table | Relative `system_prompt_file` resolves against |
|---|---|---|
| 1. Serving provider or head | `[providers.<id>]` for the gateway; `[heads.<key>]` for a legacy head | The directory holding `splice.toml` |
| 2. Project | `[projects."<root>"]` | The project root |
| 3. Project and head | `[projects."<root>".heads.<key>]`, where `<key>` is the head key, or the provider key for the gateway | The project root |

The layers apply in that order. `<root>` is quoted and absolute after `~/` expansion; a session uses the deepest configured root that contains its working directory, and a session whose directory is unknown gets layer 1 only. A leading `~/` in a file path expands. Setting both text and file, an unreadable file, or a relative root is a boot finding: every file is read when the daemon starts, not per turn.

- `append` adds the text after the client's system blocks without moving their cache markers.
- `replace` drops the client's system field and every earlier layer; later appends still follow.
- `strip` treats the text as one regex per line (blank lines and comments ignored) and removes each matching blank-line-separated paragraph (or, when a pattern is prefixed with `line:`, each matching line inside a paragraph) at that point in the stack, keeping other system content and cache markers. A strip layer with no valid pattern is refused. splice ships no strip list.

`[daemon]` can set `system_prompt_strip` (inline) or `system_prompt_strip_file` (a file, never both) for rules that apply across every route, and a provider or head can also set `system_prompt_strip` or `system_prompt_strip_file` for provider- or head-specific rules: `[daemon]`'s strip rides first, then the provider or head strip, in front of layer 1 whatever layer 1 is. That is how universal strip rules live once while a provider table strips only what is specific to its models and still appends text, its own or the shipped prompt, which one `system_prompt_mode` cannot say. A head that sets neither key takes its provider's pair; a later `replace` drops earlier strips with everything else. The same load errors apply as to a strip layer.

Empty inline text turns a layer off, including a dialect's shipped prompt: with no setting, the `openai-responses` adapter adds its bundled prompt. A head's own text or file replaces its provider's prompt as a unit. For gateway service set the prompt on the provider; until you move it, the gateway uses a head's prompt when every head on that provider agrees on one.

Standing prompts reach the main thread and its subagents. Replacing the system field replaces a subagent's own instructions in that field; stripping removes only the matched paragraphs. Claude Code's auxiliary requests (titles, tool-call labels, probes) and its auto-mode review skip both the standing prompt layers and team-slot instructions. `splice doctor` names replace and strip settings (the strip keys included) and warns when a strip layer has no patterns. Sources: `core/src/main/kotlin/splice/core/prompt/{HeadSystemPrompt,SystemPromptLayers}.kt`, `core/src/main/kotlin/splice/core/topology/{HeadConfig,TopologySchema}.kt`, `core/src/main/kotlin/splice/core/topology/gateway/{GatewayProviderRoute,HeadFallbacks}.kt`, [HeadServerFactory.kt](../../app/src/main/kotlin/splice/app/head/HeadServerFactory.kt), [TurnPrompts.kt](../../features/turns/src/main/kotlin/splice/head/turn/TurnPrompts.kt).

## Compaction instructions

Compaction uses a separate table ([CompactionScope.kt](../../core/src/main/kotlin/splice/core/compaction/CompactionScope.kt), `CompactionInstructions.kt`):

| TOML table | Key | Type / default | Meaning |
|---|---|---|---|
| `[compaction]` | `instructions` / `file` | string / unset each | Global compaction instructions, inline or file (not both). |
| `[compaction]` | `model` / `project` | array of tables / empty each | More specific model and project rules. |
| `[[compaction.model]]` | `model` | required string | Nonblank upstream model ID; unique per model. |
| `[[compaction.model]]` | `instructions` / `file` | string / unset each | Model-specific compaction instructions. |
| `[[compaction.project]]` | `path` | required string | Project root, with longest matching path within the tier winning. |
| `[[compaction.project]]` | `model` | string / unset | Restrict this project rule to a particular upstream model; unique by path and model together. |
| `[[compaction.project]]` | `instructions` / `file` | string / unset each | Project-specific or project-model-specific instructions. |

Most to least specific: project+model, project, model, global, then the client's own instructions. Explicit empty text opts out; no instruction source leaves the client's bytes alone. Relative paths resolve against the config directory; home paths expand. The tables and the files they name are live.

The chosen text goes after Claude Code's summarizer prompt, on compaction requests only. Earlier bytes stay in place for cache reuse.

| Dialect | Where the instructions go |
|---|---|
| `anthropic-passthrough` | A text block at the end of the last user message. A plain-string message becomes a block array. |
| `openai-responses` | A user item after the input. |
| `openai-chat` | Appended to the trailing user message. |

An invalid rule is left out. An unreadable file produces a warning and disables that rule’s custom text. If a configured file becomes unreadable later, splice logs the problem and disables that rule's custom text. `GET /api/compact` shows instruction provenance without the text. `GET /api/compaction/instructions?head=<key>` lists scope, source and length for the head's rules, not their text.

```toml
[compaction]
instructions = "Keep exact file paths, commands, and error messages."

[[compaction.model]]
model = "gpt-6-sol"
instructions = "Keep file paths and the remaining work."

[[compaction.project]]
path = "~/work/api"
instructions = "Keep failing test names and their error messages."
```

## Desktop Code tab windows

`[desktop]` takes two positive integer token counts. Set them only if the windows your Desktop installation gives its Code tab differ from these defaults. `code_window_1m` must be at least `code_window`.

```toml
[desktop]
code_window = 200000
code_window_1m = 1000000
```

The daemon reads this table at startup. Restart it and reopen Desktop after changing either value. See [how the Code tab compacts](claude-desktop.md#code-tab-context-windows).

### The door's Claude Code folder

`code_config_dir` names the Claude Code config folder of Code sessions that run on the door. It takes an absolute path or one that starts with `~/`.

```toml
[desktop]
code_config_dir = "~/.claude-door"
```

Set it when Desktop inherits a `CLAUDE_CONFIG_DIR` that is not meant for door sessions, such as an organization's managed folder whose hooks, plugins and limits were written for its own provider. When it is set, the launcher splice lays (`desktop-launch`) exports `CLAUDE_CONFIG_DIR` as this folder for a launch on the door, and leaves every other launch with the folder it was started with. splice reads the setting each time it lays the launcher, at the daemon's start and on `splice launch claude-desktop`, so it stays through every rewrite. Claude Code creates the folder on first use.

Desktop's own readers are not moved: it still looks for earlier Claude Code sessions to import under the folder it inherited.

### The seatd group of Desktop seats

`code_launcher` chooses how Desktop starts Code sessions. The default `"managed"` keeps seatd, Gemini and live switching available. `"native"` requests direct Claude Code through the gateway. `"auto"` lets Splice pick a direct launch on compatible installations. A custom Code folder or seat group requires the managed launcher. See [Desktop launcher selection](claude-desktop.md#choosing-how-desktop-starts-code).

`seat_group` names the seatd group that Desktop Code sessions start their seats in. Unset, the launcher passes no group and seatd places each seat as it always has.

```toml
[desktop]
seat_group = "agents"
```

Set it on a machine that caps CPU and memory per seatd group, so Desktop's sessions run under the same caps as the group's other seats. Give the group its caps with seatd (`seatd group-set agents --cpu-quota 400% --memory-max 32G`). A group seatd has no caps for still works: seatd makes it, without caps. The name must be one seatd accepts, lower-case letters, digits and `_` in runs joined by single dashes, at most 64 characters; the daemon refuses to start on any other, since seatd would start the session without a seat.

splice reads the setting each time it lays the launcher. Run `splice desktop on` (or restart the daemon) to lay it again; new Code sessions take the group, and sessions already running stay where they started. `splice desktop wrapper --check` reports a launcher that does not carry the group splice.toml names.

### MCP servers kept out of Desktop

Claude Desktop's chats and projects are given every MCP server of yours that splice knows, and each mcp mode offered to Desktop. `mcp_exclude` names those to leave out:

```toml
[desktop]
mcp_exclude = ["name"]
```

The server stays in Claude Code, `agy` and Codex. splice reads the setting each time it updates Desktop's file: at the daemon's start, or at once with `splice mcp sync --to claude`. Then quit and reopen Desktop. An entry you wrote in `claude_desktop_config.json` yourself is not touched. See [how Desktop gets splice's servers](mcp-hub-and-sync.md#claude-desktop-gets-splices-servers-through-a-stdio-bridge).

## Modes and capabilities

`[modes.<name>]` ([ModeSetting.kt](../../core/src/main/kotlin/splice/core/mode/ModeSetting.kt)) takes:

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `on` | bool | unset (the manifest's default) | The mode for every head. |
| `heads` | table of provider = bool | empty | Per-provider switch; wins over `on` for that provider's sessions. Every key names a provider `splice.toml` declares, or a head an older file still holds. |
| `server_routes` | bool | false | On a team server, let key holders reach the mode at `/server/mod/<name>/...`. Refused for a mode named like one of the listener's own paths or a served command. |
| `server_admin_only` | bool | false | Keep those routes to the server's admins. |
| `timeout_s` | integer | 60 | How long one call of one of the mode's tools may take, 1–3600 seconds. Past it the model reads a result that says the tool did not answer, and the turn goes on. |
| `max_result_bytes` | integer | 262144 (256 KiB) | The largest result of one of the mode's tools, 1024–16777216 bytes. A larger one is cut there and its last line says so. |
| `max_rounds` | integer | unset (no cap) | The rounds of one request in which splice answers tools, 1–10000. It caps the whole request, not this mode's tools alone: a round counts whichever tool splice answered in it, and where more than one tool the request carries sets a cap, the smallest applies. At the cap the model's next calls are not run, it is told to answer with what it has, and the turn ends with that answer. |

The mode's manifest has the last word on where it may run (`[heads] only` and `off`, `[callers] off`). Within those limits, `heads.<head>` wins, then `on`, then the manifest's own default: its `on`, or on for a caller its `on_for` names. Only modes in the loaded catalog (built in or from `[[mods.jar]]`) may be named. The shipped manifests set `ccdsession` on, `visual` on for Claude Desktop's own sessions only (`on_for = ["desktop"]`), and `gather`, `tableapp`, `template` and `templateapp` off. See [Turning a mode on and off](modes-and-extensions.md#turning-a-mode-on-and-off) and [team mode routes](team-server-mode.md#mode-routes).

The console calls modes **Splice Mods**: Settings, **Splice Mods** lists them by display name (`gather` is "Context Gatherer"), keeps the two copy-me examples, `template` and `templateapp`, in a separate **Starter Templates** group, and has an **Enable all Splice Mods** switch that turns every eligible mod on or off in one step (`PUT /api/modes/<name>` with `on`, clearing per-head overrides), skipping the starter templates and any mod that is blocked. `GET /api/modes` returns the same rows, with `display_name`, `is_template` and, for a mode loaded from `[[mods.jar]]`, `external: true`. A hook-only mode shows `"lifecycle_only": true` there.

**`gather`** is the shipped request-lifecycle-only mode: a mode with no tools and no UI, whose manifest declares `kind = "door"`, `tools = []`, `on = false` and one `[hooks.session_start]` table (`timeout_s = 5`, `on_failure = "open"`) under `[hooks] order = 10`. Switch it on like any mode, with `[modes.gather] on = true` or `heads`:

```toml
[modes.gather]
on = true
```

On a session's first turn it reads the session's working folder and adds a short orientation brief to the first user message. It adds no setting of its own: its limits are fixed in the code (a 6 KiB brief, a 1.5 s scan, and the 5 s hook limit above). What it reads, sends and keeps is listed in [Disk and privacy](disk-and-privacy.md#the-gather-mod); what it does for the model is in [Modes that ship](modes-and-extensions.md#modes-that-ship). `GET /api/modes/gather/last[?session=<id>]` (management key) returns the last gather's metadata: the session, project, `brief_bytes`, `files_scanned`, `matched_files`, `manifests_found`, `docs_found`, `elapsed_ms` and `outcome` (`added` or `pass`). With no record it answers `{"last": null}`; for a session id with no record, 404.

A mode manifest (`mode.toml`; see [modes/README.md](../../modes/README.md)) changed with `gather`: `tools` is optional, and a mode that declares `[hooks]` or routes may omit it or leave it `[]`. A `door` mode with no tools may omit `server` too, which then defaults to the mode's name. The loader refuses a mode with no tools, no hooks and no routes, and an `mcp` mode with neither a tool nor a resource. A `door` mode with no tools is never offered to the model as tools, so it adds no MCP server entry to a launch or to Claude Desktop's configuration.

### Mods

`[mods]` and `[[mods.jar]]` load external mode archives ([ModsToml.kt](../../core/src/main/kotlin/splice/core/topology/mods/ModsToml.kt), [ModArtifacts.kt](../../features/modes/src/main/kotlin/splice/modeshost/ModArtifacts.kt)). Values must be nonempty quoted strings.

| Key | Meaning |
|---|---|
| `[mods] dir` | Directory for local archives; default `mods` beside `splice.toml`. A relative directory must not resolve through a symbolic link; the directory must exist, must not be a symlink and must not be world-writable. |
| `[[mods.jar]] name` | Required, unique across entries. |
| `[[mods.jar]] path` | A local JAR. Relative paths resolve inside `dir` and may not escape it. |
| `[[mods.jar]] url` | An `http` or `https` URL with a host and no embedded credentials. Downloaded once and cached as `<state>/mod-<sha256>.jar`. |
| `[[mods.jar]] sha256` | Required: the 64-hex-digit SHA-256 the archive must match. |

Each entry takes exactly one of `path` or `url`. An archive larger than 32 MiB or with a different hash is a boot finding. No other key is accepted under `[mods]`. A declaration looks like this (shown as text because the hash is a placeholder):

```text
[[mods.jar]]
name = "notes"
url = "https://releases.example.com/notes-mode-1.0.jar"
sha256 = "<64 hex digits>"
```

TypeScript mods installed with `splice mod install` live under `<state>/mods/` and are not declared in `splice.toml`. A launch can suppress them with `SPLICE_MODS_OFF` (see [Environment variables](#environment-variables)). See [Install an external mode](modes-and-extensions.md#install-an-external-mode) and [Mods](disk-and-privacy.md#mods).

### Capabilities

`[capabilities.<name>]` declares splice-run work around a model turn. Names use lowercase letters, digits and hyphens. Sources: `core/src/main/kotlin/splice/core/capability/{Capability,CapabilityDeclarations,CapabilityRule,CapabilityCalling,CapabilityWorkerCheck,CapabilityCallCheck,CapabilityColors}.kt`. See [Capabilities](modes-and-extensions.md#capabilities).

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `heads` | string array | empty (off everywhere) | Which declared heads run this capability. |
| `call` | string | `rule` | Run automatically by `rule`, offer to the model as `agent`, or `both`. Model-callable capabilities require the `anthropic-passthrough` dialect and a `tool` table. |
| `tool` | table | unset | For `agent`/`both` only: required `name` (string, 1–64 letters, digits, underscores or hyphens), `description` (nonblank string), `input` (table holding a JSON Schema). |
| `when` | table | member defaults | Selection rule, below. |
| `place` | string | `first-user-message` | Where automatic result text goes; `none` only with `may = "refuse"`. Do not set it for agent-only calls. |
| `may` | string | `add` | `add`, `refuse` or `add-or-refuse`. |
| `message` | string | unset | Status text while working; otherwise the built-in worker's own message, else the capability name. |
| `color` | string | `cyan` | Status text color: `black`, `red`, `green`, `yellow`, `blue`, `magenta`, `cyan`, `white` or `gray`. |
| `timeout_s` | integer | 60; 180 for the built-in `context-getter` | Worker timeout, 1–3600 seconds. |
| `on_failure` | string | `open` | `open` lets the turn go on after a worker failure; `closed` does not. |
| `max_result_bytes` | integer | 262144 (256 KiB) | For `agent`/`both` only: the largest result the model reads, 1024–16777216 bytes. A larger one is cut there and its last line says so. |
| `max_rounds` | integer | unset (no cap) | For `agent`/`both` only: the rounds of one request in which splice answers tools, 1–10000. It caps the whole request, not this capability's tool alone: a round counts whichever tool splice answered in it, and where more than one tool the request carries sets a cap, the smallest applies. At the cap the model's next calls are not run, it is told to answer with what it has, and the turn ends with that answer. |
| `send` | string array | empty | Fields passed to the worker: `first_user_message`, `folder`, `model`, `head`. |
| `worker` | table | required | Worker definition, below. |

`[capabilities.<name>.when]`: `turn` (`first` default, or `any`; not for agent-only calls; an automatic `any` cannot place text on the first message), `thread` (`main` default, `subagent` or `any`), `mode` (`interactive` default, `print` or `any`), `models` (nonempty string array of model IDs when present; unset means every model). `[capabilities.<name>.worker]` requires string `kind`: `http` requires `url` and takes optional `auth_env` (the variable holding a bearer token); `mcp` requires `server` and `tool`; `builtin` requires `name` (the shipped `context-getter`) and takes optional `model`.

## Server mode

`[server]` turns this machine into a team's front door. It is off without `listen`, and there is no implicit server port. Omitting `signin`, `telemetry`, `forward_auth` or `state` leaves that feature off; omitting `probe` keeps the health check. Every rule below is a boot finding. Sources: [ServerConfig.kt](../../core/src/main/kotlin/splice/core/topology/ServerConfig.kt), `ServerLedgerConfig.kt`, `ServerIdentityConfig.kt`, `ServerKeyFormat.kt`, `ServerChecks.kt`, `ServerLedgerChecks.kt`, `identity/ServerIdentityChecks.kt`, `routing/ServerRoutingChecks.kt`, `availability/ServerAvailabilityChecks.kt`, `metering/ServerMeteringChecks.kt`. For setup and examples see [Team Server Mode](team-server-mode.md#configure-a-server).

The console's Server page can write the core keys for you: `POST /api/server/configure` (management key) takes `listen`, `commands` and, optionally, `admins`, `tls_cert`, `tls_key` and `drain_seconds`, checks them against the same `[server]` boot rules, and writes them to `splice.toml` through the topology writer (comments kept, a backup made, other keys untouched). A rule it would break answers 400 with `findings`. Unless the body says `"start": false`, it then starts team server mode in the running daemon (a server already running drains and is bound again with the new keys), or answers `restart_required` when the daemon cannot start it live. The page also reads `GET /api/server/status` and starts and stops the server with `POST /api/server/start` and `POST /api/server/stop`. No new `[server]` key came with the page. See [The console's Server page](team-server-mode.md#the-consoles-server-page).

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `listen` | string | `""` | `host:port` to listen on: a name, an IPv4 address, or `[IPv6]`. Port 1 to 65535. |
| `commands` | string array | empty | Commands served to key holders, by a head's command or key, or by a provider key. A head-free `openai-chat` provider can serve native OpenAI routes. At least one; none may be `server`, and none may sign in with a personal plan login. |
| `tls_cert`, `tls_key` | string | unset | PEM certificate chain and unencrypted PKCS#8 private key, both or neither; relative to the config directory. |
| `trusted_proxies` | string array | empty | Addresses or CIDR prefixes whose `X-Forwarded-For` names the client. |
| `admins` | string array | empty | Admin owner IDs (emails or explicitly named [plain IDs](team-server-mode.md#owners-without-an-email)). |
| `admin_cidrs` | string array | empty (unrestricted) | Addresses or prefixes allowed to use admin privilege. |
| `keepalive_seconds` | integer | 0 | SSE keepalive interval on a silent streamed turn; 0 sends none. |
| `stream_idle_seconds` | integer | 0 | End a streamed answer that falls silent this long after its last word, with an error event; 0 never does. |
| `drain_seconds` | integer | 0 | At stop, refuse ordinary keyed requests with 503 and `Retry-After`, answer `/health` `draining`, and give answers in flight up to this many seconds. During an ordinary drain, [forward-auth checks](team-server-mode.md#forward-auth-for-your-dashboards) remain available while the listener serves; browser sign-in does not. 0 to `drain_max_seconds`. |
| `drain_max_seconds` | integer | 900 | Upper bound for `drain_seconds`, 1 to 3600. |
| `aliases` | map of string | empty | `[server.aliases]`: a quoted one-segment path such as `"/v1"` to a served head (key or command), a [native head-free provider](team-server-mode.md#use-a-provider-without-a-head), or `"door"`. An alias may not be `/server`, `/health`, a dot segment, a served name, or written twice. |
| `key_prefix` | string | `spk_` | Prefix of newly minted keys: a letter first, `_` last, at most 24 ASCII letters, digits, `-` and `_`. Stored keys keep working when it changes. |
| `metrics_prefix` | string | `splice_server_` | Literal prefix of every server Prometheus series: letters, digits, `_` or `:`, not starting with `__`. |
| `limits`, `reference`, `teams`, `export`, `budgets`, `client`, `signin`, `telemetry`, `forward_auth`, `backup` | table | as below | Server controls. |
| `state` | table | unset | External upstream state signal. |
| `probe` | table | health check | Pooled upstream readiness check. |
| `upstreams` | map of tables | empty | `[server.upstreams.<provider>]`: a source that supplies an `openai-chat` provider's servers and is re-read without a restart. |
| `cost_meters` | map of tables | empty | Named external hourly cost meters. |

Keys imported from another gateway keep their own prefix (4 to 64 ASCII letters, digits, `_` and `-`); import is an admin API call, not a setting. See [Key format and import](team-server-mode.md#key-format-and-import).

| TOML table | Key | Type / default | Meaning |
|---|---|---|---|
| `[server.limits]` | `inflight_per_person` | integer / 0 | Turns one person may have in flight. |
| `[server.limits]` | `rpm_per_person` | integer / 0 | Turns one person may start per minute. |
| `[server.limits]` | `tpm_per_person` | integer / 0 | Tokens (input and output) of one person's turns that ended in the last minute, past which the next turn waits. |
| `[server.limits]` | `inflight_total` | integer / 0 | The whole server's turns in flight. |
| `[server.limits]` | `inflight_per_upstream` | integer / 0 | Turns in flight per server of a pooled provider. |
| `[server.limits]` | `busy_status`, `busy_retry_after`, `busy_message` | 429 or 503 / 429; integer / 5; string / `""` | The answer to a turn past `inflight_total` or `inflight_per_upstream`: status, `Retry-After` seconds, and text (blank uses splice's). |
| `[server.state]` | `file`, `url`, `command` | string; string; string array / unset | Exactly one source: a file path, an `http(s)` URL, or a command and its arguments. The state reads `up`, `starting`, `off` or `off until <RFC 3339>`, as text or JSON. |
| `[server.state]` | `every_seconds` | integer / 5 | Polling interval, at least 1. |
| `[server.state]` | `message_starting`, `message_off` | strings / `Upstream is starting; retry shortly.`, `Upstream is off until {until}.` | Refusal text unless the source supplies its own. |
| `[server.state]` | `retry_after_starting` | integer / 30 | `Retry-After` while starting, or while off with no future end time. |
| `[server.probe]` | `kind`, `model` | string / `health`; string / unset | `health` checks `/health`; `completion` sends a minimal request for `model`, which is then required. |
| `[server.probe]` | `timeout_seconds`, `every_seconds` | integers / 30, 60 | Completion probe timeout and interval, each at least 1. A health probe keeps the provider's `health_seconds`. |
| `[server.probe]` | `at_start` | bool / true | With a completion probe, hold each pool member out until it first passes. |
| `[server.probe]` | `single_url` | string array / empty | `openai-chat` providers on one `base_url` to probe like a one-server pool; each takes no turn until its probe passes. |
| `[server.upstreams.<provider>]` | `file`, `url`, `command` | string; string; string array / unset | Exactly one source of the provider's servers as JSON (`name`, `url`, optional `health_path`): a file path (relative to `splice.toml`'s folder), an `http(s)` URL, or a command and its arguments. The provider must be declared and speak `openai-chat`. See [the operator guide](team-server-mode.md#upstream-addresses-that-change-while-the-server-runs). |
| `[server.upstreams.<provider>]` | `every_seconds` | integer / 5 | How often the source is re-read, at least 1. |
| `[server.reference]` | `input_usd_per_mtok`, `cached_usd_per_mtok`, `output_usd_per_mtok` | numbers / unset each | A hosted model's prices per million tokens, shown beside each report's cost. 0 or more. |
| `[server.teams]` | `by_domain` | map of string / empty | Quoted email domain to team, for a person with no team of their own. |
| `[server.budgets]` | `person_daily_usd` | number / unset | Default daily USD budget per person, more than 0. |
| `[server.budgets]` | `action` | string / `block` | `block` refuses the next turn at the budget; `warn` serves it. |
| `[server.client]` | `minimum` | string / unset | Oldest splice version a laptop may run, such as `"0.7.0"`; unset admits any. |
| `[server.client]` | `version_header` | string / `""` (reads `x-splice-client`) | Header the laptop's version is read from; an HTTP token. |
| `[server.client]` | `outdated_status`, `outdated_message` | 200, 400 or 426 / 200; string / `""` | How an outdated laptop's turn is answered: 200 says it in the conversation, 400 or 426 refuses. `{version}` and `{minimum}` fill in. |
| `[server.client]` | `checkin` | bool / false | Accept `POST /server/client/checkin` version reports. |
| `[server.client]` | `download_url` | string / unset | `http(s)` release base URL advertised by `GET /server/profile` and `GET /server/install`. See [Client distribution](team-server-mode.md#client-distribution). |
| `[server.signin]` | `issuer` | string / `""` | OIDC issuer URL; must be `https` unless it is loopback. |
| `[server.signin]` | `client_id` | string / `""` | The OIDC client ID, required. |
| `[server.signin]` | `client_secret_env` | string / unset | Name of the variable holding the client secret, never the secret. |
| `[server.signin]` | `domains` | string array / empty | Email domains admitted; at least one. |
| `[server.signin]` | `key_days` | integer / 30 | Lifetime of a key minted by sign-in, at least 1. |
| `[server.signin]` | `rate_per_minute` | integer / 20 | Sign-ins per client address per minute; 0 removes the cap. |
| `[server.signin]` | `hosted_domain` | string / unset | Require this exact `hd` claim; a domain without `@`. |
| `[server.forward_auth]` | `allow` | string array / empty | Emails or `@domain` admitted besides admins. |
| `[server.forward_auth]` | `browser_origin` | string / unset | `https` origin (no path, query or fragment) serving the app and browser sign-in; requires `[server.signin]`. Unset keeps key-only checks. |
| `[server.forward_auth]` | `session_seconds` | integer / 3600 | Browser session lifetime, 1 to 86400. |
| `[server.forward_auth]` | `record_key_use` | boolean / true | Set false to verify header or legacy-cookie keys without updating last use or rotating older keys. Does not affect signed browser sessions or turns. |
| `[server.forward_auth]` | `email_header` | string / `X-Auth-Request-Email` | Identity response header; must start with `X-` or `Remote-` and not with `X-Splice-`, `X-Accel-` or `X-Forwarded-`. |
| `[server.forward_auth]` | `role_header` | string / unset | Optional role response header, same rule, distinct from `email_header`. |
| `[server.forward_auth]` | `client_id`, `client_secret_env` | strings / unset | A separate browser OAuth client at the same issuer; requires `browser_origin`. |
| `[server.telemetry]` | `forward_to` | string / `""` | The operator's OTLP/HTTP collector base (an `http(s)` URL); signals are posted under `/v1/logs`, `/v1/metrics` and `/v1/traces`. |
| `[server.telemetry.identity_attributes]` | `person`, `email`, `team` | strings / `splice.person`, `user.email`, `splice.team` | Resource attribute names stamped with the authenticated person, email and team; three different nonblank keys. |
| `[server.telemetry]` | `lane_attributes` | map of tables / empty | Up to 8 opt-in `X-Splice-Lane-*` headers, for authenticated OTLP trace/log resource attributes only. |
| `[server.telemetry.lane_attributes.<header>]` | `attribute`, `values` | string; string array / required when mapped | One non-reserved target key and 1–32 allowed labels. See [lane limits and example](team-server-mode.md#group-traces-and-logs-by-lane). |
| `[server.cost_meters.<name>]` | `hourly_usd` | number / required | Finite nonnegative hourly cost. |
| `[server.cost_meters.<name>]` | `poll_seconds` | integer / 60 | Positive check interval. |
| `[server.cost_meters.<name>]` | `file`, `url`, `argv` | string, string, string array / unset each | Exactly one source: a file, an `http(s)` URL without credentials or fragment, or an argv starting with an absolute executable. |

`[server.export]` and `[server.backup]` take the same fields: `to` (string, `""` turns it off; `file:///dir` or `s3://bucket/prefix`), `endpoint` (string, unset; the region's S3 endpoint), `region` (string, unset; S3 default `us-east-1`), `path_style` (bool, false), `access_key_env` and `secret_key_env` (strings; names of the S3 credential variables, required for an `s3://` target), and `every` (string, `1h`; a whole number and `s`, `m`, `h`, `d` or `w`). Export copies the usage ledger; backup snapshots durable server state (`keys.json`, `people.json`, `budgets.json`, `ledger.jsonl`, `audit.jsonl`, `delegated-turns.jsonl`, `cost-meters.jsonl`) and restores it on a fresh disk. With a backup configured, boot refuses to start on empty local state when it cannot read the destination. See [Durable state snapshots](team-server-mode.md#durable-state-snapshots).

Service-key grants are per-key state, created through the [admin JSON issuance API](team-server-mode.md#let-a-service-act-for-specific-owners), not through TOML. The [key-status and revocation read routes](team-server-mode.md#check-key-status-and-watch-revocations) use the existing admin and CIDR policy. Do not put issued keys in `splice.toml`.

Zero means uncapped in `[server.limits]`. These are team limits, separate from the local console's budgets and from the serving knobs. A cost meter charges only while its source says the host is active: a file (relative to the config directory) containing `true`, an HTTP URL answering 2xx, or a program exiting 0 (run without a shell or inherited environment). A meter name uses letters, digits, `_` or `-`, starts with a letter or digit, and cannot be a provider key. See [MeterSignals.kt](../../features/server/src/main/kotlin/splice/server/ledger/MeterSignals.kt) and [External hourly cost meters](team-server-mode.md#external-hourly-cost-meters).

### Server listener: draining and socket activation

`drain_seconds` also lengthens the daemon's own stop: with a positive value, the stop deadline grows by `drain_seconds` plus a five-second listener close margin, and a handover lets in-flight team turns finish for up to the larger of 15 minutes and `drain_seconds`. The daemon's own stop can then take up to 55 seconds plus `drain_seconds` plus 5, with 2 seconds of halt grace, while the unit splice lays allows 75 seconds (`TimeoutStopSec=75`); if a stop under systemd must wait out a long drain, raise `TimeoutStopSec` in a `splice.service` drop-in as [Team Server Mode](team-server-mode.md#pool-limits-draining-and-stalled-streams) shows.

Under socket activation the daemon matches each inherited socket by its `LISTEN_FDNAMES` name, never by position: `control` for the control port, `head-<key>` for each legacy head, and `server` for `[server] listen`. The hand-off counts only when `LISTEN_PID` is the daemon's own PID. Boot is refused when `control` is missing, a name is passed twice, or `LISTEN_FDS` and `LISTEN_FDNAMES` disagree; a name that `splice.toml` no longer has is left with the manager, and a listener with no socket binds its own port. Only `server` may be a non-loopback address. `splice restart` lays `splice-control.socket`, one `splice-head-<key>.socket` per head and, when `listen` is an IP literal (such as `0.0.0.0:3443` or `[::]:3443`), `splice-server.socket`. `splice listeners` prints the inventory a socket manager needs. Sources: [InheritedSockets.kt](../../core/src/main/kotlin/splice/core/listen/InheritedSockets.kt), [SocketHandoff.kt](../../app/src/main/kotlin/splice/app/SocketHandoff.kt), [ListenerSockets.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/units/ListenerSockets.kt), [DaemonRun.kt](../../app/src/main/kotlin/splice/app/DaemonRun.kt). See [Pool limits, draining and stalled streams](team-server-mode.md#pool-limits-draining-and-stalled-streams).

## Operator telemetry and local budget data

`[telemetry]` holds only `[telemetry.operator]`: splice's own metrics, traces and logs export, separate from relaying client telemetry under `[server.telemetry]`. Each key sets the matching restart-only knob (`telemetryPrometheusEnabled`, `telemetryOtlpEndpoint`, `telemetryOtlpProtocol`, `telemetryOtlpHeaders`, `telemetryOtlpSignals`) and wins over the same knob in `[defaults]`.

| Key | TOML type | Default | Meaning |
|---|---|---|---|
| `prometheus_enabled` | bool | false | Expose the local Prometheus scrape. |
| `otlp_endpoint` | string | `""` | OTLP `http(s)` URL without credentials, query or fragment, up to 2048 characters; empty turns export off. With `grpc`, no path. |
| `otlp_protocol` | string | `http/protobuf` | `http/protobuf` or `grpc`. |
| `otlp_headers` | string | `{}` | A string holding a JSON object of header strings: at most 16 headers, each value at most 4096 printable ASCII characters. Not a TOML table. |
| `otlp_signals` | string | `""` | Comma-separated subset of `metrics`, `traces`, `logs`; empty exports none. |

Sources: `core/src/main/kotlin/splice/core/topology/telemetry/{OperatorTelemetryConfig,OperatorTelemetryRules}.kt`, `core/src/main/kotlin/splice/core/perf/export/PerfExportValidation.kt`, [TelemetryKnobValue.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/TelemetryKnobValue.kt). See [OTLP telemetry](interpretability-and-observability.md#otlp-telemetry) and [Prometheus metrics](interpretability-and-observability.md#prometheus-metrics).

Local console budgets are not in `splice.toml`: they live in `<state>/budgets.json` and are read and written with `GET` and `PUT /api/budgets`. A budget created without an action takes `budgetDefaultAction`, not `[server.budgets] action`. See [Daily budgets](console-and-sessions.md#daily-budgets). Source: `features/usage/src/main/kotlin/splice/usage/budgets/{BudgetStore,BudgetRoutes}.kt`.

## Serving knobs in defaults and override tables

Knobs use camelCase keys with **quoted string values** in `[defaults]`, `[providers.<id>.overrides]` and `[heads.<key>.overrides]`, for example `maxInflight = "12"`. The Type column is the coerced type: `int` is a whole number; `bool` accepts `1`, `true`, `yes`, `on` or `0`, `false`, `no`, `off` in any case, and refuses anything else by name; a word-valued text knob accepts only its listed words, in any case. An unknown key or an invalid value is ignored with a log line and a `splice doctor` row, and the knob keeps its default. Env aliases are listed in the order they are read; a dash means none. **Apply** is the knob's `disposition` (see [Which changes take effect live](#which-changes-take-effect-live)). Sources: `core/src/main/kotlin/splice/core/config/{Knob,KnobDefault,KnobKind,KnobWords,ConfigCoercion,SpliceConfig}.kt`.

Scope codes:

- **B**: global, and settable per provider or head. For gateway service set it on the provider; a value only a legacy head sets is a warning offering the move.
- **G**: daemon-wide only. A provider or head value is ignored with a finding; a per-head PATCH refuses it.
- **S**: daemon-wide, but a provider (not a head) may set it as a serving bound; heads on that provider inherit it.
- **H**: set in `[providers.<id>.overrides]` for the gateway or `[heads.<key>.overrides]` for a command. Only `trace` is inherited. No global layer, environment variable or global PATCH.
- **L**: global, provider or command. The two trace limits and both display settings (`projectsFolders` and `statuslineGitRoots`) inherit the provider's value unless overridden. A per-head PATCH stays in the head's table.
- The six legacy knobs `port`, `chatgptApiBase`, `pinnedModel`, `grokPort`, `grokModel` and `xaiApiBase` govern a head only when it is the single head of its sign-in kind (ChatGPT or Grok). Otherwise set each head's own `port`, `pinned_model` and provider `base_url`.

| Key | Type | Built-in default | Apply | Scope | Env | Meaning |
|---|---|---|---|---|---|---|
| `port` | int | 3099 | restart | B | `CODEX_PROXY_PORT` | Legacy ChatGPT sign-in head port. |
| `chatgptApiBase` | text | `https://chatgpt.com/backend-api/codex` | restart | B | `CHATGPT_API_BASE` | Legacy ChatGPT sign-in base URL. |
| `pinnedModel` | text | `gpt-6-sol` | restart | B | `CLAUDEX_PINNED_MODEL`, `CLAUDEX_MODEL` | Legacy ChatGPT sign-in head model. |
| `effort` | text | unset | restart | B | `CLAUDEX_REASONING_EFFORT`, `CODEX_REASONING_EFFORT` | Default effort: `none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`. Part of the prompt-cache key, so it is never varied by turn type. |
| `verbosity` | text | unset | restart | B | — | Responses `text.verbosity`: `low`, `medium`, `high`. Unset keeps the profile (low on ChatGPT lite turns, omitted elsewhere). |
| `summary` | text | `detailed` | live | B | `CLAUDEX_REASONING_SUMMARY`, `CODEX_REASONING_SUMMARY` | Reasoning summary request: `detailed`, `concise`, `auto`, `none`. |
| `showReasoning` | text | `text` | live | B | `CLAUDEX_SHOW_REASONING`, `CODEX_SHOW_REASONING` | Where reasoning shows: `text`, `thinking`, `off`. |
| `replayReasoning` | bool | true | live | B | `CLAUDEX_REPLAY_REASONING`, `CODEX_REPLAY_REASONING` | Include earlier reasoning in the input where supported. |
| `codeModeDefaultExecYieldTimeMs` | int | 30000 | restart | H | — | Default foreground Code Mode exec observation window; a pragma can override. |
| `codeModeToolDescriptionFirst` | bool | true | restart | H | — | Put tool instructions before namespace guidance. |
| `codeModeShowCellOverhead` | bool | false | restart | H | — | Include handler, host and overhead timings in native tool output. |
| `codeModeToolInputSchemaMaxBytes` | int | unset | restart | H | — | Larger tool declaration byte budget; the bundled minimum still holds. |
| `codeModeUnifiedImageBudget` | bool | false | restart | H | — | Hide legacy image-detail guidance for a model that takes original-size images. |
| `mirrorReasoning` | bool | false | restart | B | `CLAUDEX_MIRROR_REASONING` | Pinned false whatever is set. |
| `progressLine` | bool | true | live | B | `CLAUDEX_PROGRESS_LINE`, `SPLICE_PROGRESS_LINE` | Show elapsed progress while a turn is silent; separate from keepalives. |
| `leaveOutUnknownFields` | bool | true | live | B | — | Run a turn without the request fields splice does not know, and name them. `false` refuses such a turn. See [Request fields splice does not know](#request-fields-splice-does-not-know). |
| `toolSurface` | text | `auto` | restart | B | `CLAUDEX_TOOL_SURFACE` | `off` turns deferred tool search off everywhere; any other value reads as `auto` and honors each provider's policy. |
| `quotaPoll` | text | `auto` | restart | B | `CLAUDEX_QUOTA_POLL` | `auto` polls eligible subscription usage; `off` stops every poller. |
| `quotaPollIntervalMs` | int | 300000 | live | B | `SPLICE_QUOTA_POLL_INTERVAL_MS` | Subscription usage poll interval, milliseconds. |
| `maxInflight` | int | 12 | live | B | `CLAUDEX_MAX_INFLIGHT` | Concurrent turns per serving lane; 0, `unlimited`, `off`, `none` or empty mean unlimited. |
| `maxQueued` | int | 512 | live | B | `CLAUDEX_MAX_QUEUED` | Admission queue limit; same unlimited words. |
| `sessionWake` | text | `list` | live | G | — | Sessions a plan limit stopped. On every value but `off`, one goes on by itself when an account is added, a minute after the reset its provider stated to splice, and when a wait that a splice restart cut is over. `on` also wakes it when another login has room, when another session is answered on the same model, and at a reset that only its own conversation states; `list` writes those down instead. Neither happens in the last eleven minutes before the session's own reset. Two sessions are woken a minute, once per stop. `off` wakes nobody. Where splice has no login to ask, a session that was refused again holds the others on its model back for about half an hour. A stop whose limit was over more than a day ago is only written down. What `on` adds needs `transcriptView`. Set it in the console (**Settings → Usage alerts**): a release from before this setting refuses a `splice.toml` that names it, so `splice upgrade --rollback` stops until the line is gone. |
| `transcriptView` | bool | true | live | G | — | Let the console read the redacted transcript Claude Code already wrote. |
| `keepTranscriptCopies` | bool | true | live | G | — | Keep a copy of a conversation before moving it. |
| `transcriptCopyDays` | int | 30 | live | G | — | Days transcript copies are kept, at least 1. |
| `keepCompactionSummaries` | bool | true | live | B | — | Keep final compaction answers for Claude Code's retry. |
| `keepCodeModeWork` | bool | true | live | B | — | Keep the Code Mode journal on disk rather than in memory only. |
| `upstreamTimeoutMs` | int | 1800000 | restart | S | `CLAUDEX_UPSTREAM_TIMEOUT_MS` | Longest an upstream read waits without progress, milliseconds. |
| `firstByteTimeoutMs` | int | 90000 | live | S | `CLAUDEX_FIRST_BYTE_TIMEOUT_MS` | Silence before the watchdog probes for a first byte; a probe, not a socket timeout. |
| `wsIdleCloseMs` | int | 600000 | restart | B | `SPLICE_WS_IDLE_CLOSE_MS` | Close an idle Responses WebSocket after this long. |
| `wsMaxAgeMs` | int | 2100000 | restart | B | `SPLICE_WS_MAX_AGE_MS` | Retire an idle Responses WebSocket older than this. |
| `streamIdleMs` | int | 90000 | live | S | `CLAUDEX_STREAM_IDLE_MS` | Mid-stream silence before the watchdog asks whether the path is alive; a live path is held. |
| `stallReanchorMs` | int | 20000 | live | S | `CLAUDEX_STALL_REANCHOR_MS` | Silence after visible output before prefill recovery, on providers with `reanchor_prefill`. |
| `authCacheMs` | int | 60000 | restart | B | `CLAUDEX_AUTH_CACHE_MS` | How long a sign-in credential snapshot is reused. |
| `debug` | bool | false | restart | G | `CLAUDEX_DEBUG`, `CODEX_PROXY_DEBUG` | Verbose logging. |
| `contextWindowOverride` | int | unset | restart | B | `CODEX_MODEL_CONTEXT_WINDOW` | Positive client window override in tokens; other values are ignored. |
| `grokPort` | int | 3100 | restart | B | `GROK_PROXY_PORT` | Legacy Grok sign-in head port. |
| `grokModel` | text | `grok-4.7` | restart | B | `CLAUDE_GROK_MODEL`, `CLAUDE_GROK_PINNED_MODEL` | Legacy Grok sign-in head model. |
| `xaiApiBase` | text | `https://api.x.ai/v1` | restart | B | `XAI_API_BASE` | Legacy Grok sign-in base URL. |
| `controlPort` | int | 3096 | restart | G | `SPLICE_CONTROL_PORT`, `CONTROL_PROXY_PORT` | Loopback control listener port; `[daemon] control_port` in TOML. |
| `usageWarnPct` | int | 80 | live | B | `SPLICE_USAGE_WARN_PCT` | Plan usage percent for the soft warning, 0 to 100. |
| `usageWarnTokens5h` | int | 0 | live | B | `SPLICE_USAGE_WARN_TOKENS_5H` | Five-hour token count for the soft warning; 0 turns it off. |
| `mcpIdleTimeoutMs` | int | 1800000 | live | G | `SPLICE_MCP_IDLE_TIMEOUT_MS` | Idle time before a hosted MCP process with no open stream is closed. |
| `mcpMaxServers` | int | 32 | live | G | `SPLICE_MCP_MAX_SERVERS` | Most hosted MCP processes. |
| `mcpRequestTimeoutMs` | int | 1800000 | live | G | `SPLICE_MCP_REQUEST_TIMEOUT_MS` | Hosted MCP request timeout. |
| `mcpInitializeTimeoutMs` | int | 60000 | live | G | `SPLICE_MCP_INITIALIZE_TIMEOUT_MS` | Hosted MCP handshake timeout. |
| `maxRequestBytes` | int | 33554432 | live | B | `SPLICE_MAX_REQUEST_BYTES` | Largest request body the gateway decodes; larger gets 413. |
| `requestReadTimeoutMs` | int | 30000 | live | B | `SPLICE_REQUEST_READ_TIMEOUT_MS` | Time limit for reading a request body. |
| `ingressReadIdleMs` | int | 30000 | live | G | `SPLICE_INGRESS_READ_IDLE_MS` | How long the control listener lets a request body sit silent; each chunk resets it. |
| `materializationHeapBytes` | int | 0 | live | G | `SPLICE_MATERIALIZATION_HEAP_BYTES` | Shared heap budget for decoding and translating requests; 0 derives it from the maximum heap less a resident reserve. |
| `statuslineGitRoots` | text | `""` | live | L | `CLAUDEX_STATUSLINE_GIT_ROOTS` | Extra colon-separated absolute roots where the statusline may look up a Git branch (beyond `$HOME` and `/tmp`). |
| `projectsFolders` | text | `""` | live | L | `SPLICE_PROJECTS_FOLDERS` | Colon-separated absolute parent folders used to label a session's project; relative entries are refused. Not the standing prompt tables. |
| `supervisorUnit` | text | `splice.service` | restart | G | `SPLICE_SUPERVISOR_UNIT` | systemd user unit that supervises the daemon. |
| `mcpSlice` | text | `app-mcp.slice` | restart | G | `SPLICE_MCP_SLICE` | systemd slice hosted MCP processes run in. |
| `activityRetentionDays` | int | 90 | live | G | `SPLICE_ACTIVITY_RETENTION_DAYS` | UTC days of message edges kept, at least 1. Activity labels keep two days regardless. |
| `messageEdges` | bool | true | live | G | `SPLICE_MESSAGE_EDGES` | Store new SendMessage metadata; off leaves existing files to retention. |
| `activityStoreHeads` | text | `*` | restart | G | `SPLICE_ACTIVITY_STORE_HEADS` | Activity labels: `*` for every head, empty for none, or comma-separated head keys. |
| `wireTap` | int | 0 | restart | H | — | How many recent upstream request bodies the head keeps in memory for `splice wire`; 0 off. |
| `trace` | bool | true | restart | H | — | Save full traces for this head; false opts out. |
| `traceRetentionDays` | int | 7 | restart | L | `SPLICE_TRACE_RETENTION_DAYS` | UTC days of trace files kept, at least 1, when set explicitly; unset follows the history window. |
| `traceMaxBodyChars` | int | 16777216 | restart | L | `SPLICE_TRACE_MAX_BODY_CHARS` | Longest body a trace record keeps whole, in characters. |
| `budgetDefaultAction` | text | `warn` | live | G | `SPLICE_BUDGET_DEFAULT_ACTION` | Action for a local budget created without one: `warn` or `block`. |
| `perfArchiveRetentionDays` | int | 90 | restart | G | `SPLICE_PERF_ARCHIVE_RETENTION_DAYS` | Superseded by `historyRetentionDays`; read only when that is unset. |
| `historyRetentionDays` | text | unset (the starter file writes `"35"`) | live | G | `SPLICE_HISTORY_RETENTION_DAYS` | Days of request records and hourly totals kept, or `forever`. Other words are refused. Unset uses the larger of `perfArchiveRetentionDays` and 35. |
| `perfCollectionEnabled` | bool | true | restart | G | — | Save local performance measurements. |
| `telemetryPrometheusEnabled` | bool | false | restart | G | — | Local Prometheus scrape; `[telemetry.operator] prometheus_enabled`. |
| `telemetryOtlpEndpoint` | text | `""` | restart | G | — | OTLP endpoint; `otlp_endpoint`. |
| `telemetryOtlpProtocol` | text | `http/protobuf` | restart | G | — | `http/protobuf` or `grpc`; `otlp_protocol`. |
| `telemetryOtlpHeaders` | text | `{}` | restart | G | — | OTLP headers as a JSON object string; `otlp_headers`. |
| `telemetryOtlpSignals` | text | `""` | restart | G | — | OTLP signal list; `otlp_signals`. |

These 70 rows are every entry of `knobsByKey`. `GET /api/config` shows each one's effective value and source.

### Request fields splice does not know

A newer Claude Code can send a request field this splice has never read. On a provider whose requests splice translates (`openai-responses` and `openai-chat`), the turn runs without it. On `openai-responses` the same goes for four hints whose value splice does not know: `cache_control`, `tools.cache_control`, `reasoning.context`, and `service_tier` where the provider has tiers. A provider that takes Claude's own requests (`anthropic-passthrough`) gets every field as it was sent, so nothing is left out there.

Splice says which of these it left out:

- The session reads one line about each field, before the first answer sent without it.
- `splice doctor` warns with the field and how many turns ran without it since splice started, on the gateway and on every `[heads.<key>]` of the provider. The provider's panel on the console's Providers page shows the same, and `GET /api/gateway` lists them in `left_out_fields`.
- `daemon.log` names each field once.

To refuse such turns instead, turn off **Leave out unknown request fields** in the console (**Settings → Sessions**), which applies to the next request on every provider that sets no value of its own. For one provider, set it in `splice.toml` and run `splice restart`:

```toml
[providers.openai]
dialect = "openai-responses"
base_url = "https://api.openai.com/v1"
auth = { kind = "api-key", env = "OPENAI_API_KEY" }

[providers.openai.overrides]
leaveOutUnknownFields = "false"
```

A `[heads.<key>.overrides]` value beats its provider's on that head. A refused turn answers HTTP 400 with `x-should-retry: false`. Its message names every such field and the one place to turn the setting on: the `splice.toml` table that decides it for that provider or head, or the console when it is off for all.

The setting covers top-level request fields and those four hints only. Whatever it says:

- An unknown field inside `output_config` or a tool definition is dropped without a word.
- `openai-responses` refuses a control splice knows and cannot carry, such as `top_k`.
- `openai-chat` ignores such a control without a word: `top_k`, `service_tier`, `speed`, `container`, `inference_geo`, `user_profile_id` and `workspace_id`.
- Both drop `context_management` and `diagnostics` without a word. Claude Code sends them with ordinary turns, and they do not change what a translated provider answers.

Sources: [SourceFields.kt](../../core/src/main/kotlin/splice/core/parse/SourceFields.kt), [ResponsesLeftOut.kt](../../integrations/dialects/openai-responses/src/main/kotlin/splice/dialect/responses/admission/ResponsesLeftOut.kt), [LeftOutFields.kt](../../features/turns/src/main/kotlin/splice/head/admission/LeftOutFields.kt).

### Normalization and bounds

After the layers merge, splice adjusts these values. The adjusted value is what `effective` shows.

| Knob | Rule |
|---|---|
| `port`, `grokPort`, `controlPort` | A value of 0 or less falls back to the default; values above 65535 become 65535. |
| `chatgptApiBase`, `xaiApiBase` | Trailing `/` removed. |
| `maxInflight`, `maxQueued` | At least 0 (0 is unlimited). |
| `upstreamTimeoutMs` | At least 30000. |
| `firstByteTimeoutMs` | At least 10000. |
| `streamIdleMs` | At least 30000 (250 when `CODEX_PROXY_TEST=1`). |
| `authCacheMs` | At least 5000. |
| `wsIdleCloseMs` | At least 1000. |
| `wsMaxAgeMs` | 1000 to 3540000. |
| `quotaPollIntervalMs` | At least 30000. |
| `mcpIdleTimeoutMs`, `mcpRequestTimeoutMs`, `mcpInitializeTimeoutMs` | At least 1000. |
| `mcpMaxServers`, `maxRequestBytes`, `requestReadTimeoutMs`, `ingressReadIdleMs` | At least 1 (`maxRequestBytes` at most 2147483647). |
| `materializationHeapBytes` | 0 stays automatic; any other value is raised to at least the heap one `maxRequestBytes` request needs. |
| `usageWarnPct` | 0 to 100. |
| `usageWarnTokens5h` | At least 0. |
| `contextWindowOverride` | Only a positive value counts. |
| `summary` | Lowercased; empty means `detailed`. |
| `toolSurface` | Anything but `off` reads as `auto`. |
| `mirrorReasoning` | Always false. |
| `telemetryOtlp*` | An endpoint that is not a valid `http(s)` URL, a protocol other than the two, malformed headers or an unknown signal is refused. A PATCH that would pair `grpc` with an endpoint path is refused. |

**Retired, not usable:** `upstreamRetries`, `retryBackoffBaseMs`, `retryBackoffCapMs`, `retryBackoffJitterPct`, `foldReasoningModels`, `foldMaxContinue`, `foldMarkerText`, `foldMaxTier`, `codexAuthPath` and `grokAuthPath`. In `splice.toml` they are config errors. Their environment variables (`CLAUDEX_UPSTREAM_RETRIES`, `SPLICE_RETRY_BACKOFF_BASE_MS`, `SPLICE_RETRY_BACKOFF_CAP_MS`, `SPLICE_RETRY_BACKOFF_JITTER_PCT`, `CLAUDEX_FOLD_REASONING_MODELS`, `CLAUDEX_FOLD_MAX_CONTINUE`, `CLAUDEX_FOLD_MARKER_TEXT`, `CLAUDEX_FOLD_MAX_TIER`, `CODEX_AUTH_PATH`, `GROK_AUTH_PATH`) and saved values are ignored with a warning. Use provider `auth.file` for credential paths. `SPLICE_WIRE_TAP` and `SPLICE_TRACE` are not aliases: `wireTap` and `trace` are set per route. Source: [RetiredKnob.kt](../../core/src/main/kotlin/splice/core/config/RetiredKnob.kt), [RetiredSettings.kt](../../integrations/topology/src/main/kotlin/splice/topology/RetiredSettings.kt).

## Environment variables

The knob aliases, including older `CLAUDEX_*` and `CODEX_*` spellings, are listed per knob [above](#serving-knobs-in-defaults-and-override-tables). Variable names you choose yourself (`auth.env`, a capability worker's `auth_env`, `[server.signin] client_secret_env`, `[server.forward_auth] client_secret_env`, and the export and backup key variables) are read by the names you give. The rest:

| Variable(s) | Meaning | Source |
|---|---|---|
| `SPLICE_CONFIG`, `XDG_CONFIG_HOME`, `HOME` | Which `splice.toml` and home are used; see [Locations and precedence](#locations-and-precedence). `XDG_CONFIG_HOME` also locates Claude Desktop's MCP configuration on Linux. | [ConfigPaths](../../integrations/storage/src/main/kotlin/splice/storage/config/InstallPaths.kt), `UserHome.kt` |
| `SPLICE_STATE_DIR`, `CLAUDEX_STATE_DIR` | State directory, below a usable `[daemon] state_dir`. | `StatePaths.kt` |
| `SPLICE_SEATD` | `yes` installs seatd, `no` skips its download. Overrides the remembered choice for the installer, setup and `desktop on`. | `SetupSeatd.kt` |
| `SPLICE_BIN_DIR`, `SPLICE_SHARE_DIR` | Install destinations; defaults `~/.local/bin` and `~/.local/share/splice`. | `install.sh`, `InstallPaths.kt` |
| `XDG_DATA_HOME` | Parent of splice's systemd user units (`$XDG_DATA_HOME/systemd/user`) and the Linux side-by-side launcher; default `~/.local/share`. | `InstallWiring.kt`, `SpliceUnits.kt`, `SideBySideLaunchers.kt` |
| `SPLICE_JAR`, `SPLICE_SHIM` | Installer: a prebuilt jar and its paired launcher. The launcher also reads `SPLICE_JAR` (default `<share>/splice.jar`). | `install.sh`, `splice-launch` |
| `SPLICE_JAVA`, `JAVA_HOME`, `SPLICE_NO_JAVA_DOWNLOAD` | The Java splice runs on (`SPLICE_JAVA` first); `SPLICE_NO_JAVA_DOWNLOAD=1` stops the installer downloading Java 21. | `install.sh`, `splice-launch` |
| `SPLICE_VERSION`, `SPLICE_RELEASE_BASE_URL`, `SPLICE_DOWNLOAD_STALL_S` | Installer: pin a release, override the release asset base, transfer stall limit in seconds (default 60). `splice upgrade` also reads the base override. | `install.sh`, `features/lifecycle/.../upgrade/{UpgradeCommand,UpgradeChecks}.kt` |
| `SPLICE_NONINTERACTIVE` | Installer: `1` disables prompts. | `install.sh` |
| `SPLICE_BOOT_ARCHIVE` | File the isolated boot check writes the build's class archive to; set by `install.sh` and `splice upgrade`. The launcher passes `splice.jsa` beside the jar to java, so later starts are faster. | `BootCanary.kt` |
| `SPLICE_UPGRADE_JAVA` | Java used to probe a candidate release during upgrade; default the running JVM. | `UpgradeCommand.kt` |
| `SPLICE_HEAD` | Launcher: the command name, default the name it was invoked as. | `splice-launch` |
| `SPLICE_JVM_OPTS`, `SPLICE_CLI_JVM_OPTS` | Daemon and CLI JVM options, replacing the launcher's defaults (an empty `SPLICE_CLI_JVM_OPTS` lifts the CLI heap cap). | `splice-launch` |
| `SPLICE_UNIT_WAIT_SECONDS` | How long the launcher waits for the supervised daemon to answer `/health` after a unit start or restart; default 30. | `splice-launch` |
| `SPLICE_HANDOVER` | `off` disables daemon generation handover under socket activation. | `splice-launch` |
| `SPLICE_CONTAINER_RELEASES` | Opt in to the [Linux container socket owner](team-server-mode.md#roll-a-linux-compose-service). Absolute directory of immutable release subdirectories, each with readable regular `splice.jar` and `splice.toml`, and a regular `selected` file containing a release ID. Do not use symlinks. The worker loads its selected TOML, not the owner's ambient `SPLICE_CONFIG`. Keep the effective state directory and named listen endpoints fixed across selections. | [splice-launch](../../app/src/main/dist/bin/splice-launch) |
| `SPLICE_CONTAINER_RUN`, `SPLICE_CONTAINER_TICKET`, `SPLICE_CONTAINER_PREDECESSOR`, `SPLICE_CONTAINER_RECOVERY` | Set by the socket owner, never by an operator: private status directory, worker generation, predecessor generation, and last-ready recovery mode. The generation is not a PID. | [ContainerWorker.kt](../../app/src/main/kotlin/splice/app/daemon/ContainerWorker.kt) |
| `SPLICE_MODS_OFF` | At launch: `1` turns every installed mod off for the session, or a comma-separated list of mod names. | `splice-launch`, `LaunchLabels.kt` |
| `SPLICE_NO_HOLD` | At launch: `1`, `true` or `yes` opts the session out of splice's long holds (its client timeout drops the hold budget and persistent retry is off). | `splice-launch`, `LaunchClientTimers.kt`, `NoHoldFlag.kt` |
| `SPLICE_LABEL_<KEY>` | At launch: a session label for mods, `<KEY>` uppercase letters, digits and `_` (1–32, starting with a letter), value up to 256 UTF-8 bytes; at most 16 labels. | `splice-launch`, `LaunchLabels.kt` |
| `CLAUDEX_DANGEROUSLY_SKIP_PERMISSIONS` | `1` asks the launcher for the client's skip-permissions mode. | `splice-launch` |
| `MAX_THINKING_TOKENS` | A nonempty value you set is kept over a launch recipe's default. | `splice-launch` |
| `ANTHROPIC_CUSTOM_HEADERS`, `NO_PROXY`, `no_proxy` | Client headers and proxy exclusions for a launch; splice strips inherited splice headers and merges its own. | `splice-launch`, `LaunchAmbient.kt` |
| `TMUX`, `TMUX_PANE`, `SPLICE_LOGIN_ORIGIN` | Launcher: the tmux pane a sign-in is shown in, and whether a login came from a hook. | `splice-launch` |
| `SPLICE_LAUNCH_FUNCTIONS_ONLY` | Launcher internal: load its functions without running. | `splice-launch` |
| `LISTEN_PID`, `LISTEN_FDS`, `LISTEN_FDNAMES` | Socket activation; see [Server listener: draining and socket activation](#server-listener-draining-and-socket-activation). Set by systemd, not by you. | `InheritedSockets.kt` |
| `SPLICE_GENERATIONS`, `SPLICE_SUCCEEDS`, `INVOCATION_ID`, `SYSTEMD_EXEC_PID`, `JAVA_TOOL_OPTIONS` | Daemon generation handover and supervisor inputs; `JAVA_TOOL_OPTIONS` is carried to a detached successor. | `splice-launch`, `Succession.kt`, `DaemonSuccessor.kt`, `DrainingRestartAdapter.kt` |
| `SPLICE_CONSOLE_DIR` | An absolute folder of console assets served instead of the packaged ones (development). | `ConsoleMount.kt` |
| `SPLICE_BUN` | The Bun executable for `splice mod install` and mod runs, checked after the install record and before `PATH` and `~/.bun/bin/bun`. | `ModBun.kt` |
| `SPLICE_PEER_KEY_FILE`, `SPLICE_PEER_NAME`, `XDG_RUNTIME_DIR` | The bound peer key file and name for `splice peer`, and the peer helper's runtime socket root. | `PeerCall.kt`, `PeersWiring.kt` |
| `SPLICE_CURRENT_WORK`, `SEATD_SEAT_TOKEN` | Opt in with `SPLICE_CURRENT_WORK=1` in a seat-bound peer MCP process. The seat credential is inherited from seatd, never configured by hand. See [current work](peers-and-harnesses.md#current-work). | `FleetCurrentWork.kt` |
| `SPLICE_PEER_HARNESS_PROGRAMS` | Extra comma-separated harness program names a peer registration recognizes as its owner (plain shells ignored). | `PeerRegistrationBody.kt` |
| `CLAUDE_ENV_FILE` | The file `splice peer attach` appends its exports to in a Claude Code hook. | `PeerAttachVerb.kt` |
| `CODEX_THREAD_ID`, `CODEX_SESSION_ID`, `CODEX_HOME` | Native Codex thread for peer hooks (after an explicit ID, before hook input) and the Codex home; `CODEX_THREAD_ID` also names the peer when `--as` is absent. Native MCP refresh falls back to `CODEX_HOME` for an [installed service's](mcp-hub-and-sync.md#install-name) Codex home when its registration names none. | `PeerCodexCommand.kt`, `McpServiceRegistration.kt`, `McpServiceRegistry.kt` |
| `APPDATA` | Windows Claude Desktop MCP configuration root. | `McpHarnessDiscovery.kt` |
| `ANTHROPIC_BASE_URL`, `ANTHROPIC_BEDROCK_MANTLE_BASE_URL`, `CLAUDE_CODE_HOST_AUTH_ENV_VAR`, `CLAUDE_CODE_USE_MANTLE` | Desktop launch: recognize the gateway or Mantle wiring and the named credential variable. | `DesktopLaunchEnv.kt`, `splice-launch` |
| `CLAUDE_CONFIG_DIR`, `CLAUDE_CODE_ENTRYPOINT`, `CLAUDE_CODE_HOST_SESSION_ID`, `CLAUDE_SPLICE_DESKTOP`, `SPLICE_DESKTOP_ESCAPED` | Client launch inputs: Claude folder, caller and host session, the side-by-side Desktop marker, and an internal privilege hand-off marker. | `DesktopLaunchEnv.kt`, `PrivilegeEscape.kt`, `SideBySideDesktop.kt` |
| `SPLICE_FOREGROUND_OWNER`, `SPLICE_MCP_HUB`, `SPLICE_MCP_CONTROL_PORT`, `SPLICE_LAUNCH_PROFILE` | Set by splice in what it launches (launch ownership, the native MCP front, the launch profile name); not settings. | `LaunchEnvironment.kt`, `McpFrontEnv.kt`, `ClaudeSeatLauncher.kt` |
| `SPLICE_MOD_NAME`, `SPLICE_MOD_ROOT`, `SPLICE_MOD_DATA` | Set by splice for a mod's process. | `ModChildEnv.kt` |
| `PATH`, `SHELL`, `DISPLAY`, `WAYLAND_DISPLAY`, `DBUS_SESSION_BUS_ADDRESS` | Executable lookup, the doctor's login-shell lookup, graphical-session detection, service-manager reachability. | `DoctorPathCheck.kt`, `ConsoleAccountsOpen.kt`, `PrivilegeEscape.kt`, `splice-launch` |
| `TERM`, `NO_COLOR`, `COLORTERM`, `VISUAL`, `EDITOR`, `SSL_CERT_FILE` | CLI color, the fix session's editor, an extra OS trust bundle. | `CliPalette.kt`, `ConfigFixOffer.kt`, `TrustRoots.kt` |
| `SPLICE_CONFIG_DIR`, `SPLICE_HOME` | Repository-only Desktop sandbox tooling; not daemon selectors. | `tools/desktop-sandbox/lib/{runtime,paths}.ts` |
| `CODEX_PROXY_TEST=1` | Test only: lowers the `streamIdleMs` floor from 30 s to 250 ms. | `ConfigCoercion.kt`, `ConfigService.kt` |

### Test homes and loopback-only endpoint overrides

A test home isolates local files. It does not change the endpoint rule: splice accepts these endpoint overrides only for loopback hosts and logs a refused variable once before using the built-in address.

Codex `CODEX_OAUTH_ISSUER`, `CODEX_OAUTH_AUTHORIZE_URL`, `CODEX_OAUTH_TOKEN_URL`; Grok `GROK_OAUTH_ISSUER`, `GROK_OAUTH_AUTHORIZE_URL`, `GROK_OAUTH_TOKEN_URL`; Kimi `KIMI_OAUTH_HOST`; Muse `MUSE_OAUTH_DEVICE_AUTHORIZATION_URL`, `MUSE_OAUTH_TOKEN_URL`, `MUSE_OAUTH_KEY_URL`; native Claude account and usage `CLAUDE_OAUTH_PROFILE_URL`, `CLAUDE_OAUTH_USAGE_URL`. Only `localhost`, `127.0.0.1` and IPv6 loopback are accepted; other hosts and invalid URLs are ignored in favor of the built-in endpoint. `KIMI_OAUTH_HOST` also accepts Kimi's own two auth hosts, written exactly as `https://auth.kimi.ai` (the default, the international sign-in page) or `https://auth.kimi.com` (the page for mainland China): either picks the page a Kimi sign-in opens and leaves the token URL, `auth.kimi.com`, where it is. The client IDs `CODEX_OAUTH_CLIENT_ID`, `GROK_OAUTH_CLIENT_ID` and Codex's `CODEX_OAUTH_ORIGINATOR` are plain reads, not URL overrides. Sources: [LoopbackOverride.kt](../../core/src/main/kotlin/splice/core/util/LoopbackOverride.kt), `integrations/providers/{codex,grok,kimi,muse}/src/main` (`CodexOAuthEndpoints.kt`, `GrokAuthDescribe.kt`, `KimiOAuth.kt`, `MuseOAuth.kt`), [ClaudeCredentialProfiles.kt](../../features/auth/src/main/kotlin/splice/auth/claude/ClaudeCredentialProfiles.kt), `features/usage/src/main/kotlin/splice/usage/quota/{QuotaProbes,ClaudeUsageProbe}.kt`.

## Related pages

- [CLI & Control Plane API Reference](cli-reference.md)
- [Getting Started](getting-started.md)
- [Upgrading to v0.7.0](upgrading-to-0.7.0.md)
- [Providers and Accounts](providers-and-accounts.md)
- [Door and Launchers](door-and-launchers.md)
- [Claude Desktop](claude-desktop.md)
- [MCP Hub and Sync](mcp-hub-and-sync.md)
- [Modes and Extensions](modes-and-extensions.md)
- [Team Server Mode](team-server-mode.md)
- [Interpretability and Observability](interpretability-and-observability.md)
- [Disk and Privacy](disk-and-privacy.md)
