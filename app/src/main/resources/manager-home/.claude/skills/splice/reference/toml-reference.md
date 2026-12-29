Last read: 2026-10-15 against splice 0.4.0, then the feat/v0.4.0 branch (merged to main 2026-10-31); retired knobs corrected 2026-11-09 and the [share] and [remote] tables added 2026-11-10; the rest was not re-read

# splice.toml reference

Every table and field a manager needs, with its type, default, effect and when it applies. Built from the
schema classes; where `splice.example.toml` or another doc disagrees, the code wins and the row says so.
How to edit the file safely is `operations.md`, section 3. Recipes that use these fields are in
`heads-and-backends.md`. The annotated example ships in the repo at `app/src/main/resources/splice.example.toml`.

Source: core/src/main/kotlin/splice/core/topology/Topology.kt, TopologySchema.kt, HeadConfig.kt, QuirksConfig.kt,
ModelDiscoveryConfig.kt, ChatEffortVocabularyConfig.kt; core/src/main/kotlin/splice/core/model/ModelCatalog.kt
(ModelEntry, ExtraWindow, WindowRule) and TokenCost.kt (TomlRates); core/src/main/kotlin/splice/core/config/Knob.kt.

## 1. How the file is read

- **Where.** `SPLICE_CONFIG` if set, else `$XDG_CONFIG_HOME/splice/splice.toml`, else
  `~/.config/splice/splice.toml`. An absent file is written as a starter at first boot, mode 0600.
- **When.** Once, at boot. Any provider, head or knob edit applies at the next `splice restart`.
- **Live keys.** The running daemon re-reads these when the file changes, with no restart: every context
  window (a model row's `context_window`, `extra_windows`, `window_rules`, `default_context_window`, a head's
  `context_window`), the `[compaction]` tables, and `[daemon]` `mcp_share`, `update_channel`, `auto_update`.
- **Strings, numbers, booleans.** Strings are quoted, integers bare, booleans `true`/`false` unquoted. Values
  under `[defaults]`, `[providers.<key>.overrides]` and `[heads.<key>.overrides]` are always quoted strings, even numbers.
- **Code Mode controls** belong in `[providers.<key>.overrides]` for the gateway's route to that provider, or in
  `[heads.<key>.overrides]` for one command, and require a restart. A command does not inherit the provider's:
  `codeModeDefaultExecYieldTimeMs = "30000"`, `codeModeToolDescriptionFirst = "true"`,
  `codeModeShowCellOverhead = "false"`, and `codeModeUnifiedImageBudget = "false"` are the defaults.
  Optional `codeModeToolInputSchemaMaxBytes = "16000"` raises the declaration budget above the bundled minimum.
  Exec pragmas override the ordinary observation budget; yielding never cancels the script.
- **Inline or table form.** `quirks = { a = true }` and `[providers.x.quirks]` are the same table. TOML forbids
  adding a sub-table (such as `tool_surface`) to an inline table, so use the table form then.

A live edit the daemon cannot apply (the file no longer parses, a head's new declaration fails, a local runtime
refuses the window) keeps the windows already in force and says why in the daemon log.

Source: integrations/topology/src/main/kotlin/splice/topology/TopologyLoader.kt (lines 226-290);
Topology.kt (withoutLiveKeys, lines 99-108); app/src/main/kotlin/splice/app/daemon/TopologyWindows.kt (header,
lines 1-23); splice.example.toml (lines 3-7, 74-75).
docs/wiki/architecture-and-troubleshooting.md "Long-session reliability" says every other key is read only at boot; the code also reads `mcp_share`,
`update_channel`, `auto_update` and `[compaction]` live. web-console.md section 2.3 (line 96) names only a
model's `context_window` as live. The example's lines 500-501 say a window edit reaches running sessions after
`splice restart`, against its own lines 5-6. The list above is the code's.

### Boot is fail-closed

`splice check-config` reports all findings without starting or contacting the daemon. Exit 0 means a clean or
absent file, or warnings only. Exit 3 means one or more findings. A `splice: off:` line names what is off;
a bullet names a problem preventing startup. Check `splice status` for the running daemon's list.
`splice check-config --fix` offers repairs after a backup. `splice restart` asks before disabling more parts;
a script gets exit 4 and can use `--leave-out-broken`. The check can ask a local runtime what
it serves. `SPLICE_CONFIG=<path> splice check-config` checks a candidate file at another path.

| finding | message (start) |
|---|---|
| a field the schema does not declare | `is not a splice.toml setting; remove the line` |
| a value of the wrong type | `expects <type>: <fix>` |
| a line the parser cannot read | `the parser cannot read this line; ...` |
| a table header written twice | `table X (line N) is defined twice ...` |
| `models =` twice in one table, or `models` as plain strings | `duplicate models key in X` / `must be an array of inline tables` |
| a head's `provider` not declared | `the provider this head names is not declared under [providers]` |
| an auth kind its dialect cannot carry | `head 'K' has incompatible auth kind ...` |
| a head port outside 1-65535 | `port P is outside 1-65535; use a port in that range` |
| two heads, or a head and the control plane, on one port | `port P is shared by A, B; give each its own port` |
| head `context_window` 0 or less | `head context_window must be positive` |
| empty `discovery_prefix` | `discovery prefix is the picker namespace and is never empty` |
| a tier written twice in `model_slots` | `model_slots in X (line N) model_slots contains duplicate tiers ...` |
| a knob name the daemon does not know, a value it cannot coerce, or a per-head-only knob in `[defaults]` | under `defaults.<k>` or `heads.<h>.overrides.<k>` |
| a standing prompt with both text and file, an unreadable file, a relative project root, a bad strip pattern | under `heads.<k>.system_prompt*` or `projects.<root>` |
| `[compaction]` with both keys, a blank or repeated model, a repeated project, an unreadable file | under `compaction` |
| `update_channel` other than `stable` or `beta` | `must be "stable" or "beta"` |
| `client` auth with `Authorization` or `x-api-key` in `extra_headers`; `code_mode` on the wrong shape; empty `code_mode_models`; `code_mode_memory_mb` not positive; the retired `compact_effort`; a `model_slots` unknown tier, blank id, one id on two tiers, or slots in both styles | these refuse inside the decoder, so unless a type or unknown-key finding shows, the file reports only `the file cannot be decoded and the parser's text is withheld ...`. Look at the last edit |
| a local runtime that is up refusing a row (unlisted, window too large, no tools) | the runtime's own words |

Not boot findings: a head's roster (`pinned_model` missing, a pin outside `models`, a `models` id the provider
does not declare and cannot list). Boot goes on and that head alone does not start; the daemon log says why.
Unknown keys are not checked inside map tables (`[defaults]`, `overrides`, `extra_headers`, `rates`,
`model_slots`), but knob names in `[defaults]` and `overrides` are, by the knob row above.

Source: integrations/topology/src/main/kotlin/splice/topology/ConfigFindings.kt; TomlStructurePreflight.kt;
TopologyLoader.kt (lines 85-114); core/src/main/kotlin/splice/core/topology/TopologyWriter.kt (lines 268-407);
core/src/main/kotlin/splice/core/util/SafeFailureText.kt (lines 48-77); app/src/main/kotlin/splice/app/cli/ConfigPreflight.kt;
core/src/main/kotlin/splice/core/config/ConfigService.kt (coerceRejects, lines 220-247); HeadModels.kt.

## 2. Top-level tables

| table | type | what |
|---|---|---|
| `[daemon]` | table | the daemon itself: control port, state dir, reasoning display, MCP, updates |
| `[defaults]` | map of knob name to string | knobs for every head |
| `[claude]` | table | which Claude Code config items every head shares |
| `[compaction]` | table | your text after Claude Code's compaction prompt (live) |
| `[providers.<key>]` | map of provider tables | one upstream each |
| `[door]` | table | the gateway: which provider a door command runs on, and old selector prefixes it still reads (section 6.1) |
| `[launch.profiles.<name>]` | map of profile tables | the Claude folders `splice launch claude --profile <name>` runs in (section 6.2) |
| `[heads.<key>]` | map of head tables | one loopback port each |
| `[projects."<root>"]` | map of project tables | standing prompts by working directory |
| `[capabilities.<name>]` | map of capability tables | work splice runs before a session's first turn goes upstream (section 10) |
| `[share]` | table | LAN share, the server's side: offers this machine's heads on its LAN (below) |
| `[remote.<command>]` | map of tables | LAN share, a node's side: a command that runs on another machine's head (below) |

`[share]` and `[remote.<command>]` are written by `splice share` and `splice remote` (cli.md, "share and remote"), which also
restart a running daemon; the daemon reads them only at its start.

| table and field | type | default | effect |
|---|---|---|---|
| `[share]` `enabled` | bool | false | the share listener opens on this machine's LAN, with no login, token or encryption: any device there can run these heads |
| `[share]` `port` | int | 3097 | the LAN port; `splice share on` refuses one another program holds |
| `[share]` `hostnames` | array of strings | empty | names for this machine beyond its host name and `.lan`, `.local`, `.home` and `.internal`, such as one a router hands out under another domain |
| `[remote.<command>]` `url` | string | none | the door `splice share status` prints on the server, `http://<server>/door`; nothing else is kept, no credential or model copy. An entry from the per-command days still loads and its launch prints the server's door add |

Source: core/src/main/kotlin/splice/core/topology/LanShareConfig.kt; splice.example.toml ("LAN share"); docs/specs/lan-share.md.

## 3. [daemon]

| field | type | default | effect | applies |
|---|---|---|---|---|
| `control_port` | int | absent: the `controlPort` knob, 3096 | the loopback control plane and console port; counted in the port-collision check | restart |
| `state_dir` | string | `~/.splice/state` (or `SPLICE_STATE_DIR`, or an adopted pre-0.4 `~/.claude-codex/state`) | the state folder itself: lock, per-head state, traces, mgmt key. `~/` is home. An unusable value keeps the default and doctor names it | restart |
| `show_reasoning` | string | `"text"` | `"text"`, `"thinking"` or `"off"`: how reasoning streams into Claude Code | restart from TOML; HOT by PATCH |
| `summary` | string | `"detailed"` | `"detailed"`, `"concise"`, `"auto"`, `"none"` | restart; HOT by PATCH |
| `effort` | string | absent (reads as high) | default reasoning effort | restart |
| `replay_reasoning` | bool | true | send earlier turns' reasoning back to the model, as Codex does | restart; HOT by PATCH |
| `mirror_reasoning` | bool | false | locked off; nothing can enable it | n/a |
| `mcp_hosting` | bool | absent reads as true | host eligible stdio MCP servers once in the daemon | restart |
| `mcp_hosting_exclude` | array of strings | empty | servers kept per session | restart |
| `mcp_share` | bool | absent reads as true | one shared copy of each server, or one per session | live |
| `update_channel` | string | absent reads as `"stable"` | `"stable"` or `"beta"` (prereleases too) | live |
| `auto_update` | bool | absent reads as false | install newer releases on the channel by itself | live |
| `refresh_prices` | bool | absent reads as true | fetch splice's price table from the project's main branch on `raw.githubusercontent.com` once an hour (one anonymous request); false keeps the table in the build, or the last one fetched | live |
| `alert_command` | array of strings | empty | a program of the person's own, run with no shell, the message on its standard input and its output discarded. It runs when a command with two or more logins is on the last one that can serve the model its sessions ask for and that login passes 80% of a limit, and when no login can serve it; each is said once, and again only when it returns after half an hour of not applying; a command set for the first time is sent one line saying so. Set only in this file: no route or console page writes it | restart |
| `reserved_peer_names` | array of strings | empty | peer names no peer may register, on top of the built-in `system`, `user`, `operator`, `human`, `assistant`, `claude`, `anthropic`, `splice` and `splice-console` (docs/peers.md); for an inbox or role of your own that a peer must not pose as. An entry that is not a peer name (a lowercase letter, then 1 to 31 of a-z, 0-9 or -) gives a warning | restart |
| `antigravity` | bool | absent reads as true | ask Google's `agy` at boot which models it offers, so Claude Desktop lists Antigravity's models (Chat and the Code tab); false never runs agy and leaves Antigravity out of Desktop's lists; a switch set in the console (Settings, Desktop harnesses) wins over it | restart |

`fold_reasoning_models`, `fold_max_continue`, `fold_marker_text` and `fold_max_tier` were retired in 0.4.0: splice
continues a codex answer its backend cut short on its own, on the models that cut it. Boot reports them and leaves them out.

The `[daemon]` fields are snake_case. The same knobs elsewhere (`[defaults]`, overrides) use the camelCase
knob name: `show_reasoning` here is `showReasoning` there.

Source: Topology.kt (DaemonConfig, lines 111-142); TopologyKnobLayer.kt (lines 27-51);
integrations/topology/src/main/kotlin/splice/topology/TopologyStatePaths.kt (lines 22-44);
core/src/main/kotlin/splice/core/config/StatePaths.kt (lines 144-191); splice.example.toml (lines 13-41).
MCP behaviour: `reliability-mcp-install.md`. Updates and their
install path: `reliability-mcp-install.md`.

## 4. Knobs: [defaults], [providers.<key>.overrides] and [heads.<key>.overrides]

A knob is a named runtime setting. Its value is always a quoted string. Precedence, lowest first: the knob's
default, `[defaults]` and `[daemon]`, the state dir's `config.json`, the environment, a runtime PATCH,
`[providers.<key>.overrides]`, `[heads.<key>.overrides]`. So a value set for one provider or command wins over the
environment and a PATCH of the shared setting. `GET /api/config?head=<key>` names the layer that won. A knob in splice.toml applies at the next restart whatever its marking. HOT means a console change or
PATCH reaches the running daemon at its next use. Env aliases: the example file, lines 934-978.

`upstreamTimeoutMs`, `firstByteTimeoutMs`, `streamIdleMs` and `stallReanchorMs` are each provider's own bounds. Set one
for a provider under `[providers.<key>.overrides]`, or for all of them under `[defaults]`. A command cannot have its own:
boot lists every such key under a head's overrides or saved head settings and leaves those entries out. Slow models use the same bounds: progress
renews the cap, and a live connection is held to the session's client timeout.

| knob | default | HOT | what |
|---|---|---|---|
| `maxInflight` | `12` | yes | concurrent turns per head; the rest queue. 0 = unlimited. Set it to what the upstream account tolerates |
| `maxQueued` | `512` | yes | admission queue cap; 0 = unlimited |
| `upstreamTimeoutMs` | `1800000` | no | no-progress cap; progress renews it and a live path is held |
| `firstByteTimeoutMs` | `90000` | yes | silence before the first frame before the watchdog probes |
| `streamIdleMs` | `90000` | yes | mid-stream silence before the watchdog probes; a live path is held |
| `stallReanchorMs` | `20000` | yes | mid-output silence before a re-anchor; only for a `reanchor_prefill` head; 0 off |
| `progressLine` | `true` | yes | splice's status line on a quiet wire |
| `leaveOutUnknownFields` | `true` | yes | run a turn without the request fields splice does not know, and name them; `"false"` refuses the turn |
| `showReasoning` / `summary` / `replayReasoning` | as `[daemon]` | yes | reasoning display |
| `effort` | none | no | default effort |
| `verbosity` | none | no | `low`, `medium` or `high`: how long a Responses head's answers run, sent as `text.verbosity` on each turn, as Codex's `model_verbosity`. Unset sends what the head always has: `low` on a ChatGPT model that speaks responses-lite, as its backend's list marks it or, with no list, as its name reads, and nothing elsewhere. Best set per head in `[heads.<key>.overrides]`, since a backend or model that does not take it may refuse the request |
| `toolSurface` | `auto` | no | `auto` lets splice arm tool_search per backend |
| `quotaPoll` | `auto` | no | `off` stops every plan-usage poller |
| `quotaPollIntervalMs` | `300000` | yes | plan-usage poll interval |
| `usageWarnPct` | `80` | yes | plan-window percent that warns |
| `usageWarnTokens5h` | `0` | yes | absolute 5-hour token warning; 0 off |
| `budgetDefaultAction` | `warn` | yes | `warn` or `block` for a bare budget row |
| `historyRetentionDays` | none (the starter writes `35`) | yes | days of hourly totals and request records, or `forever` |
| `activityRetentionDays` | `90` | yes | days of message edges kept, at least 2 |
| `messageEdges` | `true` | yes | keep SendMessage edges |
| `activityStoreHeads` | `*` | no | heads that store activity labels: `*`, empty, or `a,b` |
| `sessionWake` | `list` | yes | sessions a plan limit stopped go on by themselves at a new login and at their stated reset. `on` also wakes them once another login has room or other sessions are answered again, `list` only writes those down, `off` wakes nobody. Set it in the console, not here: an older release refuses a file that names it |
| `transcriptView` | `true` | yes | read Claude Code's written conversation for the console |
| `keepTranscriptCopies` / `transcriptCopyDays` | `true` / `30` | yes | copy a transcript before a move rewrites it, and how long |
| `keepCompactionSummaries` | `true` | yes | park a finished compaction answer for a retry |
| `keepCodeModeWork` | `true` | yes | write code mode's journal to disk |
| `projectsFolders` | empty | yes | colon-separated folders that define a session's project |
| `statuslineGitRoots` | empty | yes | extra git roots the status line reads |
| `mcpIdleTimeoutMs` / `mcpMaxServers` | `1800000` / `32` | yes | hosted MCP idle close; most hosted servers |
| `mcpRequestTimeoutMs` / `mcpInitializeTimeoutMs` | `1800000` / `60000` | yes | hosted MCP request and handshake budgets |
| `maxRequestBytes` | `33554432` | yes | largest client request body |
| `requestReadTimeoutMs` / `ingressReadIdleMs` | `30000` / `30000` | yes | client body read limits |
| `materializationHeapBytes` | `0` (JVM max heap minus 384 MiB) | yes | shared decode budget |
| `trace` | `true` | no | per head only: the full request/response trace under `<state>/trace/` |
| `wireTap` | `0` | no | per head only: keep the last N upstream request bodies in memory for `splice wire` |
| `traceRetentionDays` / `traceMaxBodyChars` | `7` / `16777216` | no | trace retention and body cap |
| `authCacheMs` | `60000` | no | how long an OAuth snapshot is reused |
| `debug` | `false` | no | verbose logging |
| `supervisorUnit` / `mcpSlice` | `splice.service` / `app-mcp.slice` | no | optional systemd names |
| `controlPort` | `3096` | no | same as `[daemon] control_port` |
| `contextWindowOverride` | none | no | pins one client window |

`upstreamRetries` and `retryBackoffBaseMs` / `retryBackoffCapMs` / `retryBackoffJitterPct` were retired in 0.4.0: splice
decides how often and how soon a failed request is sent again from what failed. Boot reports them when splice.toml,
an environment variable or a saved setting still sets one.

Legacy single-head knobs (`port`, `pinnedModel`, `chatgptApiBase`, `grokPort`, `grokModel`, `xaiApiBase`) are
seeded from the TOML only when exactly one ChatGPT or Grok head exists. Set the head's own fields instead.
`codexAuthPath` and `grokAuthPath` (and `CODEX_AUTH_PATH`, `GROK_AUTH_PATH`) are retired: the sign-in file is the
provider's `auth.file`, and boot warns about either while it is set.

Source: core/src/main/kotlin/splice/core/config/Knob.kt (defaults and restartRequired, for example lines 191-200,
246-251); TopologyKnobLayer.kt (lines 53-96); splice.example.toml (lines 644-662, 799-932).
`upstreamTimeoutMs` defaults to 1800000 and needs a restart; it is included in the example's knob reference.

## 5. [providers.<key>]

| field | type | default | effect |
|---|---|---|---|
| `dialect` | string, required | none | `openai-responses`, `openai-chat` or `anthropic-passthrough` |
| `base_url` | string, required | none | the upstream root; no trailing `/`. See the path table in `heads-and-backends.md`, section 3 |
| `auth` | table, required | none | section 5.1 |
| `extra_headers` | map of string to string | empty | static headers on every upstream request and the model-list probe. Literal strings; no env interpolation. Never a secret |
| `quirks` | table | all absent | section 5.5 |
| `models` | array of tables | empty | the declared rows, section 5.2 |
| `extra_windows` | array of tables | empty | windows for ids without a row, section 5.3 |
| `window_rules` | array of tables | empty | windows by id prefix |
| `default_context_window` | int | 0 (unset) | the provider's fallback window |
| `local` | bool | absent: true for `openai-chat` on a loopback host | a user-managed runtime: probed at boot, and asked for a model list only where section 5.4 says so |
| `models_url` | string | the dialect's place | where the model list is read: `<base_url>/models` (openai), `<base_url>/v1/models` (passthrough) |
| `discovery` | table | admits every usable published model | section 5.4 |

Everything here applies at restart, except the window fields, which are live.

`extra_headers` by dialect: on `anthropic-passthrough` they apply last and replace any header of the same
name, `Authorization` included. On `openai-chat` and on every `openai-responses` head (ChatGPT, an API key,
Grok, Muse) they ride on every request, the Responses websocket handshake included, but cannot replace the
credential's auth header. A quoted header name (`"anthropic-version" = ...`) and a bare one behave the same.

Source: Topology.kt (ProviderConfig, lines 144-244); LocalProviderRule.kt; PassthroughProvider.kt (lines 99-103);
app/src/main/kotlin/splice/app/provider/ChatArm.kt (lines 120-138); app/src/main/kotlin/splice/app/provider/MuseResponsesArm.kt (line 46);
integrations/upstream/src/main/kotlin/splice/upstream/Provider.kt (ProviderLocations.headersOver) and ResponsesProvider.extraHeaders.

### 5.1 auth

| field | type | effect |
|---|---|---|
| `kind` | string | `api-key`, `chatgpt-oauth`, `grok-oauth`, `kimi-oauth`, `muse-oauth` or `client`. An unregistered kind behaves as `api-key` |
| `env` | string | api-key: the variable name the key is read under. Default `<HEAD KEY>_API_KEY` uppercased, which is not a valid shell name when the head key has a dash, so always set it |
| `file` | string | api-key: a key file (a bare line or `{"api_key": ...}`). OAuth: the credential file; default is splice's own under `~/.config/splice/auth/`. Point it at a vendor app's file only to share that app's login, which then rotates against splice's |

An api-key is looked up per request in this order: the daemon's environment variable `env`, then `file`, then
`keys.toml` under the same name. It is sent as `Authorization: Bearer <key>`. The person stores it with
`splice key set <env>`; no restart is needed. Which kinds fit which dialect: `heads-and-backends.md`, section 3.
Accounts, a second login and pools: `accounts-sessions-console.md`.

Source: TopologySchema.kt (AuthConfig, lines 49-62); AuthKind.kt; integrations/providers/openai/src/main/kotlin/splice/provider/openai/ApiKeyAuthProvider.kt
(lines 106-111); core/src/main/kotlin/splice/core/auth/Credentials.kt (lines 19-22);
features/setup/src/main/kotlin/splice/setup/auth/CliSignIn.kt (lines 44-49, the env name derives from the head key).

### 5.2 Model rows: [[providers.<key>.models]]

| field | type | default | effect |
|---|---|---|---|
| `id` | string, required | none | the upstream id, sent as written. A trailing `[1m]`-style tag is stripped on the wire and kept as a picker hint |
| `context_window` | int, required | none | the window Claude Code compacts at for this row (live). A `[1m]` row declares exactly 1000000 |
| `label` | string | `""` (shows the id) | picker name |
| `description` | string | `""` | picker text |
| `client_model` | string | none | the Claude model Claude Code resolves this row as, through the head's `modelOverrides`. Must start with `claude-`; one row per name |
| `compaction_reserve_tokens` | int, 0 or more | the bundled calibration | tokens held back before compaction |
| `rates` | inline table | none: the provider's listed price, then splice's shipped card for a known vendor | USD per million tokens, section 5.6 |

A declared row always wins its model over a discovered one: its window, label, rates and place.

Source: core/src/main/kotlin/splice/core/model/ModelCatalog.kt (lines 41-81, 371-392); Topology.kt (lines 360-394);
splice.example.toml (lines 428-454).

### 5.3 Windows without a row

```toml
[[providers.kimi.extra_windows]]
id = "k3"                 # an exact id; max_context_window = N optionally names the serve ceiling
context_window = 1000000
[[providers.x.window_rules]]
prefix = "vendor/big-"    # every id starting with this
context_window = 500000
```

A row's window is chosen in this order: the head's `context_window`, the row, a row of the same bare id,
`extra_windows`, `window_rules`, `default_context_window`, then 200000. All live.

Source: Topology.kt (declaredWindowFor, lines 256-265; windowFor, lines 405-413); ModelCatalog.kt (lines 82-102).

### 5.4 discovery

At start and hourly the daemon asks the provider's list endpoint what it serves. Undeclared usable models run on a
head with no `models` allowlist, and the Splice gateway lists them for a head called with a login or one that
declares no models. A local provider is asked only with `discovery = { local = true }`, or with `picker = true` on the
head or the provider and no `local = false`; `exclude = ["*"]` stops it either way. No head writes a model list of its own into a session (the
`/model` every session has is the gateway's, `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY`); custom heads are
deprecated and will be removed in a coming release, and `splice claude retire` retires them.

| field | type | default | effect |
|---|---|---|---|
| `include` | array of globs | empty: all | only matching ids join (`*` matches any run) |
| `exclude` | array of globs | empty | matching ids never join. `["*"]` admits nothing, and a head model no row declares is then refused as a misspelling. The endpoint is still asked |
| `family` | string | derived from auth, key, address | whose machine runs it, for the console (for example `"vast"`) |

Source: ModelDiscoveryConfig.kt; Topology.kt (listsModels, lines 420-424); features/models/src/main/kotlin/splice/models/discovery/ModelDiscovery.kt
(line 46); app/src/main/kotlin/splice/app/provider/ModelRosters.kt (lines 97-140); ProviderFamilyRule.kt.
ModelDiscoveryConfig's comment and the example's line 225 say `exclude = ["*"]` turns discovery off. The
request still goes out; only its result is dropped.

### 5.5 quirks, by dialect

Absent means the provider's base profile. Only the listed dialect reads a quirk.

| quirk | type | default | dialect | effect |
|---|---|---|---|---|
| `store` | bool | false | responses | the Responses `store` field |
| `cache_key` | string | `"first-message-hash"` | responses | prompt-cache key strategy; the example also uses `"session-id"` |
| `summary_field` | bool | true | responses | send `reasoning.summary` |
| `tool_choice` | bool | false | responses | send `tool_choice` |
| `reasoning_cache` | bool | codex on, others off | responses | hold encrypted reasoning across tool round-trips |
| `parallel_tool_calls` | bool | false | responses | the value sent; ChatGPT lite 400s on true |
| `websocket` / `websocket_prefill` | bool | off | responses | Responses WebSocket overlay; ships off |
| `summary_delivery` | string | codex `"sequential_cutoff"` | responses | `"off"` omits the field |
| `account_id_header` | bool | true on `chatgpt-oauth` | responses, ChatGPT | send the account id header, as Codex does; `false` keeps it off |
| `effort_ceiling` | string | `"max"` | none | parsed, but no arm reads it today |
| `zstd_request_body` | bool | false | any | compress request bodies; proven for ChatGPT only, xAI 400s |
| `tool_surface` | table | absent: off | responses | deferred tools: `enabled` (true), `defer_prefixes` (`["mcp__"]`), `defer`, `eager`, `min_deferred` (8), `search_limit` (8, 1-50), `search_rounds` (3, 1-5) |
| `code_mode` and `code_mode_workers` (6), `code_mode_heap` (512), `code_mode_memory_mb` (24576), `code_mode_models` | bool, ints, array | on for `chatgpt-oauth` + responses only | responses | the native JavaScript runner; `code_mode_timeout_ms` is retired and must be removed; use exec/wait `yield_time_ms` instead. See `reliability-mcp-install.md` |
| `reasoning_effort` | bool | true | chat | false omits `reasoning_effort` and `reasoning` (strict vendors) |
| `chat_effort_vocabulary` | table | absent | chat | `default`, `levels` map, optional `model_pattern` regex |
| `stream_usage` | bool | on for local and grok-oauth, else off | chat | ask for a usage frame |
| `slot_affinity` | bool | off | chat, llama-server | keep each conversation on one slot |
| `mfjs` | bool | off | passthrough | rewrite tool schemas to Moonshot's dialect |
| `block_allowlist` | array | absent: all ride | passthrough | content blocks kept; others dropped. `[]` clears a base list |
| `strip_cache_control` | bool | off | passthrough | drop every `cache_control` |
| `synthesize_signatures` | bool | off | passthrough | invent a thinking signature; wrong for a verifying upstream |
| `map_thinking_adaptive` | bool | off | passthrough | map thinking to Kimi's adaptive form |
| `strip_sampling_params` | bool | off | passthrough | drop temperature, top_p, top_k |
| `reanchor_prefill` | bool | off | passthrough | resume a cut stream by prefilling; only after a probe |
| `tool_name_cap` | int | muse 64, else none | passthrough, muse | cap tool name length |
| `compact_effort` | retired | | | left out; remove it |

Source: QuirksConfig.kt; app/src/main/kotlin/splice/app/provider/QuirksOverlay.kt (lines 37-188);
CodexResponsesArm.kt (line 97); app/src/main/kotlin/splice/app/head/UpstreamFactory.kt (line 31);
splice.example.toml (lines 76-176, 284-309, 399-422).

### 5.6 rates

USD per million tokens, on a row (`rates = { ... }`) or on a head (`[heads.<key>.rates]`, keyed by row id, which
wins for the ids it names). Required: `input`, `cache_read`, `output`. Optional: `cache_write`, `cache_write_1h`.
A long-context tier comes as a set: `long_context_over_input_tokens`, `long_context_input`,
`long_context_cache_read`, `long_context_output`, optional `long_context_cache_write` and
`long_context_cache_write_1h`. A card at Fast or Ultrafast (a head signed in with ChatGPT) comes as a set
the same way: `fast_input`, `fast_cache_read`, `fast_output`, optional `fast_cache_write`, and the same with
`ultrafast_`. A turn is priced at the card for the speed it was served at; a speed with no card leaves it unpriced.
No card means "no rate card", never zero. Budgets live in `budgets.json`, not here.

Source: TokenCost.kt (TomlRates, lines 168-212); SpeedRates.kt; HeadConfig.kt (lines 44-54); splice.example.toml (lines 709-713, 731-732).

## 6. [heads.<key>]

| field | type | default | effect |
|---|---|---|---|
| `provider` | string, required | none | a `[providers.<key>]` key |
| `port` | int, required | none | the loopback port; unique across heads and the control plane |
| `discovery_prefix` | string, required, non-empty | none | the picker namespace: Claude Code sees `<prefix><id>` |
| `pinned_model` | string | `""` | the default model; required except on a `client` head |
| `models` | array of `{ id, slot }` | absent: the provider's whole surface | an ordered allowlist of what the head serves, and so of what the Splice gateway lists for it. `slot` is `opus`, `sonnet`, `haiku` or `fable`, one each, one id each: the model the gateway runs for that tier in a session on this head |
| `model_slots` | map of tier to id | empty | tiers without restricting the models. Never with slots inside `models` |
| `context_window` | int, positive | absent | forces one window onto every selected row (live) |
| `overrides` | map of knob to string | empty | knobs for this head only, section 4 |
| `system_prompt` / `system_prompt_file` | string | absent | standing text on every turn of a session (not on Claude Code's side requests, which carry no tools, or its auto-mode review); never both. A relative file is beside splice.toml |
| `system_prompt_mode` | string | `"append"` | `"append"`, `"replace"` or `"strip"` (a list of regex, one paragraph each) |
| `system_prompt_strip` / `system_prompt_strip_file` | string | absent (the provider's) | a strip pattern list applied before the prompt above, so one table can strip and append; never both |
| `rates` | map of id to rates | absent | this head's own cards, section 5.6 |

A tier no row declares is not offered at launch, so Claude Code's built-in requests on it (titling,
`--model haiku`) get a clean 400 before the upstream. Declare a row per tier you want served.

`[heads.<key>.claude]`, the wrapper:

| field | type | default | effect |
|---|---|---|---|
| `command` | string | the head key | the wrapper name `splice install` links |
| `config_dir` | string | `~/.claude-<head key>` | this head's Claude Code config folder |
| `isolate` | array of item names | empty | items this head keeps private, overriding `[claude] share` |

Source: HeadConfig.kt; HeadCatalogStatics.kt; HeadModels.kt; TopologySchema.kt (ClaudeWrapperConfig);
Topology.kt (resolveHeadKeys, line 56); splice.example.toml (lines 491-501, 517-545, 571-592).

### 6.1 [door]

The gateway serves every `[providers.<key>]` itself, with no head: each model is `claude-<provider>--<model id>`. A head
block is not read to serve a turn. These tables name what a person adds to it.

| field | type | default | effect |
|---|---|---|---|
| `[door.commands.<name>]` `provider` | string | none | the provider a wrapper command starts Claude Code on, on its pinned model; an older `head = "<head key>"` is read as that head's provider and never rewritten |
| `[door.commands.<name>]` `models` | `"head"` or `"door"` | `"head"` | the provider's own rows in `/model`, or the door's whole picker |
| `[door.selector_aliases]` | map of prefix to provider key | empty | an old selector prefix read as the provider it stood for: `"claude-ollama--" = "ollama"`. A key ends `--` (after something, `claude-ollama--` or `zeta--`); the provider must be declared and the key may not be another provider's own `claude-<provider>--`. The gateway's own legacy prefixes (`claude-codex--`, `claude-grok--` for `xai`, `claude-kimi--`, `claude-muse--`, `claude-openrouter--`, `claude-fireworks--`, `claude-deepseek--`) need no entry |

Source: DoorConfig.kt; SelectorAliases.kt; docs/specs/door-default.md (decision 10).

### 6.2 [launch.profiles.<name>]

`splice launch claude --profile <name> [args...]` (or `--profile=<name>`, before any `--`; splice takes it out of what
Claude Code is given) starts the side-by-side launch on the door with `CLAUDE_CONFIG_DIR` at the profile's own folder,
rebuilt from your `~/.claude` just before the session starts. `~/.claude` is read and never written. The layers, lowest
first: Claude Code's defaults, your own config, the profile's filters below, splice's door values (its overlay and
environment; a variable the door sets or takes out is dropped from the settings' `env`). A name splice.toml does not
declare refuses the launch and lists the ones it does. Read at the daemon's start. Claude Code's own subcommands
(`mcp`, `plugin`, `doctor`, …) take no `--profile`: the launcher runs them with your arguments exactly as given.

| field | type | default | effect |
|---|---|---|---|
| `dir` | string | `~/.splice/launch-profiles/<name>` | the profile's folder, absolute or `~/…`, read through every link. Boot refuses `~/.claude` or `~/.gemini`, a folder inside either or one holding either, and two profiles that reach one folder; a launch refuses a folder that holds files without splice's `.splice-profile` mark, or whose mark names another profile |
| `claude_json` | string | the launching shell's `$CLAUDE_CONFIG_DIR/.claude.json`, else `~/.claude.json` | the `.claude.json` the profile's own is seeded from (MCP servers, projects, onboarding), absolute or `~/…`, read and never written. Unset, a `CLAUDE_CONFIG_DIR` in the shell that runs `splice launch claude` names it, as Claude Code reads it there, unless that folder is relative, a profile's or a head's. Boot refuses one that is blank, relative, or inside a profile's folder, a head's folder or `~/.gemini`. A file that is missing seeds nothing; one that can't be read or parsed, or that is a Claude credentials file, stops the launch |
| `keep_hooks` | `"own"`, `"all"` or `"none"` | `"own"` | `own`: the hooks in your `settings.json` / `settings.local.json`, and no plugin's; `all`: those and the kept plugins' own; `none`: none |
| `drop_hooks` | array of strings | empty | taken out of the kept hooks: a hook event's name (`"SessionStart"`, `"Stop"`) drops that event's hooks and nothing else; any other word drops every settings hook whose `command` holds it |
| `keep_plugins` | array of strings | empty | the plugins loaded, by `name@marketplace` or by name, among those you enabled and whose install the profile can carry; every other is written disabled. Each kept plugin is installed in the profile as links to your install, without its `hooks/` and manifest `hooks` unless `keep_hooks = "all"` |
| `drop_blocks` | array of strings | empty | blocks taken out of `CLAUDE.md`, with each delimiter alone on its line. `<!-- name -->`, `<!-- BEGIN name -->` and `# BEGIN name` can close with any of `<!-- /name -->`, `<!-- END name -->` and `# END name` for the same name. `<name>` or `<name …>` closes only with `</name>` and can nest by name; `<name/>` or `<name … />` drops one line. A block that never closes is kept and reported at launch. Marker names must fit on one line and contain no `<` or `>` |
| `drop_names` | array of strings | empty | skills, agents and commands whose file names start with one of these get no link in the profile |

The folder holds `settings.json`, `settings.local.json` and `CLAUDE.md` (each removed while yours is absent),
`.claude.json` (what Claude Code writes there is kept; what it lacks is seeded from your `.claude.json`, the one
`claude_json` names, else the one in your shell's `CLAUDE_CONFIG_DIR`, else `~/.claude.json`, without its Claude login; no model list rides in either, neither `availableModels`, `modelPicker`, `modelOverrides`,
`enforceAvailableModels`, the tier variables nor `additionalModelOptionsCache`; `mcpServers` is rebuilt each launch from yours over Splice's MCP registry), `plugins/`, one link per kept
entry in `skills/`, `agents/` and `commands/` (stale links from earlier launches are removed; a file of the profile's
own is kept and said), and `projects` and `sessions` linked to `~/.claude`'s so `--resume` sees every session.

Source: core/src/main/kotlin/splice/core/topology/LaunchProfileConfig.kt (with LaunchProfileChecks);
integrations/claude-code/src/main/kotlin/splice/client/profile/.

## 7. [claude]

| field | type | default | effect |
|---|---|---|---|
| `share` | array of strings | `settings`, `mcps`, `skills`, `hooks`, `agents`, `commands`, `plugins`, `claude_md`, `sessions`, `projects` | items every head shares with `~/.claude`. `CLAUDE.md` and `claude_md` are the same item, so are `mcps` and `mcp` |

`sessions` shares the messaging registry, so sessions on any head can see each other. `projects` shares the
transcript tree, so `-r` on any head can resume a session from another. Sessions and Teams have no other TOML
table; Teams lives in daemon state (`teams.json`). See `accounts-sessions-console.md`.

Source: TopologySchema.kt (lines 72-86); integrations/claude-code/src/main/kotlin/splice/client/ClaudeMaterializeTypes.kt
(lines 17-30); splice.example.toml (lines 502-515).

## 8. [projects."<root>"]

The key is an absolute path or `~/...`; the deepest root holding the session's working directory wins. Fields:
`system_prompt`, `system_prompt_file` (relative to the root), `system_prompt_mode`, and
`[projects."<root>".heads.<key>]` with the same three for one head. Layers apply head, then project, then
project-head. Restart.

```toml
[projects."~/work/api"]
system_prompt_file = ".splice/prompt.md"
[projects."~/work/api".heads.claudex]
system_prompt = "Run the api test suite before you say done."
```

Source: TopologySchema.kt (ProjectConfig, lines 10-29); splice.example.toml (lines 546-569).

## 9. [compaction] (live)

`instructions` or `file`, never both, at the top, then `[[compaction.model]]` (`model`, plus `instructions` or
`file`) and `[[compaction.project]]` (`path`, optional `model`, plus one of the two). The most specific scope
wins and replaces the others; `instructions = ""` opts a scope out. An unreadable file disables that rule's text.

Source: core/src/main/kotlin/splice/core/compaction/CompactionScope.kt (lines 8-28); TopologyWriter.kt (lines 314-329);
splice.example.toml (lines 43-55).

## 10. [capabilities.<name>]

A capability is work an HTTP worker does for a session before its turn goes upstream; its text goes into the
session's first user message. The table's name is the capability's: lowercase letters, digits and `-`. Restart.

| field | type | default | effect |
|---|---|---|---|
| `heads` | array of head keys | empty | the heads it is on for; empty, it is declared and off. Off stops new calls; sessions keep a text already placed |
| `call` | string | `"rule"` | `"rule"`: splice calls it by `when`. `"agent"`: the model calls it through `tool`. `"both"`: either. `"agent"` and `"both"` only on a head whose provider is `anthropic-passthrough` |
| `tool` | inline table | none | with `call = "agent"` or `"both"`, required: `{ name = "...", description = "...", input = { type = "object", ... } }`, the tool the model is offered (`input` is its JSON schema). A finding with `call = "rule"` |
| `when` | inline table | all defaults | `turn` (`"first"` or `"any"`, default `"first"`), `thread` (`"main"`, `"subagent"`, `"any"`, default `"main"`), `mode` (`"interactive"`, `"print"`, `"any"`, default `"interactive"`), `models` (model ids, default every model). A request must meet all of them. With `call = "agent"`, `turn` is a finding: the model calls its tool on any turn it is offered |
| `place` | string | `"first-user-message"` | `"first-user-message"`, or `"none"` for one that only passes or refuses a turn. Not named with `call = "agent"`: the result goes into the tool's result |
| `may` | string | `"add"` | `"add"`, `"refuse"` or `"add-or-refuse"`. `place = "none"` takes only `"refuse"` |
| `message`, `color` | strings | the capability's name, `"cyan"` | what the held turn says while it starts; `color` is a status-line colour name |
| `timeout_s` | int | `60` (the Context Getter's: `180`) | 1 to 3600 |
| `on_failure` | string | `"open"` | `"open"`: a failed or late worker lets the turn go on as today; `"closed"`: the turn is refused, naming the capability |
| `send` | array | empty | the fields the worker gets: `first_user_message`, `folder`, `model`, `head`. Name, session and turn always go |
| `worker` | inline table | required | `{ kind = "http", url = "...", auth_env = "ENV_NAME" }`, where `auth_env` names the variable that holds the worker's key, sent as a bearer; `{ kind = "mcp", server = "...", tool = "..." }`, a tool of a server the MCP hub runs for the session's folder; or `{ kind = "builtin", name = "context-getter", model = "..." }`, the Context Getter (`model` optional) |

```toml
[capabilities.policy]
heads = ["claude"]
call = "rule"
when = { turn = "first", thread = "main", mode = "interactive" }
place = "first-user-message"
may = "add"
timeout_s = 60
on_failure = "open"
send = ["first_user_message", "folder", "model"]
worker = { kind = "http", url = "http://127.0.0.1:9000/check", auth_env = "POLICY_WORKER_KEY" }
```

The worker is posted `{"capability", "session", "turn", "fields"}` and answers 200 with JSON lines: any number of
`{"type": "progress", "message": "..."}`, then one `{"type": "result", "text": "..."}` or one
`{"type": "refusal", "reason": "..."}`. Two capabilities that match one request run one at a time, in file order.
splice never calls one for a side request without tools, for the auto-mode review, or for a session first seen
mid-conversation. A faulty declaration leaves the capability off with every finding listed and no value quoted;
`splice check-config` shows them. `splice status` lists each capability, its heads (`off` when none) and its worker.
The thread records live in `<state>/heads/<head>/capabilities/`.

A capability the model calls is offered as its `tool`, after the client's tools, on every request with tools that its
`when` allows (`turn` aside). The client never sees a call of it: splice holds the turn, posts the worker with the
call's input as the field `input`, and sends the provider the same request with the model's message and the worker's
text as the call's result; the answer streams on as the rest of the same response. A failure the capability fails
open on becomes a result saying so; `on_failure = "closed"`, or a refusal from a worker that may refuse, refuses the
turn. Each call and its result are kept in `<state>/heads/<head>/capabilities/agent-calls/` and put back on the
session's later requests, so the provider sees the conversation it produced. A call made beside the client's own
tool calls runs while the client runs them, and its result goes beside theirs on the next request.

```toml
[capabilities.advisor]
heads = ["claude"]
call = "agent"
tool = { name = "ask_advisor", description = "Ask the advisor whether a plan is sound.", input = { type = "object", properties = { question = { type = "string" } }, required = ["question"] } }
may = "add"
timeout_s = 60
on_failure = "open"
worker = { kind = "http", url = "http://127.0.0.1:9000/advise" }
```

An MCP worker's tool gets the declared fields (and `input`, for the model's call) as its arguments, and the
capability's name and the session and turn ids in `_meta`. A server nothing hosts yet for the session's folder is
started there for the call and stopped when the session ends. Its progress notifications are the held turn's
messages, its text content is the result, and an error result, no text or a server the hub cannot find is a failure
`on_failure` handles. `splice status` shows `mcp <server>/<tool>`.

The Context Getter is the one capability that ships, off until a head is named in `heads`:

```toml
[capabilities.context-getter]
heads = ["claude"]
worker = { kind = "builtin", name = "context-getter" }
```

Its defaults, each of which the table may override: the first main turn of an interactive session, the first user
message, `may = "add"`, `on_failure = "open"`, `timeout_s = 180`, and the message `Exploring files with <model>`. It
runs `claude -p` in the session's folder on the head's small tier (or `worker.model`) at that model's own effort, with
a prompt asking for the files, entry points, build and test commands and instructions that matter for the first
message, and its final result is the text placed. It is not called when the session's folder cannot be found or no
login can serve its model (`capability_skipped` on the turn's row).

Source: core/src/main/kotlin/splice/core/capability/ (Capability.kt, CapabilityDeclarations.kt);
features/harness/src/main/kotlin/splice/harness/; docs/specs/harness.md.

## 11. Where the other topics live

| topic | in splice.toml | the rest |
|---|---|---|
| accounts and logins | `auth.file`; extra accounts are files beside it, with no TOML key | `accounts-sessions-console.md` |
| models and routing | rows, `models`, `model_slots`, `pinned_model`, `client_model`, discovery | `accounts-sessions-console.md` |
| console | no table; the Settings and Providers pages write this file | `accounts-sessions-console.md` |
| MCP | `[daemon] mcp_hosting`, `mcp_hosting_exclude`, `mcp_share`; `mcp*` knobs | `reliability-mcp-install.md` |
| code mode | the `code_mode*` quirks | `reliability-mcp-install.md` |
| usage and cost | `rates`, `usageWarn*`, `quotaPoll*`, `budgetDefaultAction`, `historyRetentionDays` | `accounts-sessions-console.md` |
| retries and timeouts | the retry and timeout knobs, section 4 | `reliability-mcp-install.md` |
| updates | `[daemon] update_channel`, `auto_update` | `reliability-mcp-install.md` |

Source: `docs/wiki/console-and-sessions.md#daily-budgets`, `docs/wiki/providers-and-accounts.md#account-pools`; docs/specs/web-console.md (line 521, Teams in state).
