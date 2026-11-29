[README](../../README.md) · [Wiki Home](README.md)

# The Door, Launchers & Terminal Profiles

Use `splice launch claude` to run Claude Code on the Splice gateway alongside your usual `claude`, or move plain `claude` onto the gateway with `splice claude door`. Pick a model with `/model` without changing your Claude Code tools, permissions, terminal, hooks, skills, agents, commands, or CLAUDE.md.

## How the door works

splice runs as one JVM process, the daemon (`splice daemon`; `splice start` starts it through its service unit when one is installed). That one process holds the control plane, the console, every provider and every head. It listens on:

| Listener | Address | Configured by | What it serves |
| --- | --- | --- | --- |
| Control port | `127.0.0.1:3096` | `control_port` under `[daemon]`; the `SPLICE_CONTROL_PORT` variable wins over it | The control API (`/api/...`), the console, and the **door** at `/door` (the older `/desktop` path reaches the same routes). |
| Head listeners (legacy) | `127.0.0.1:<port>` for each head | the required `port` on each `[heads.<key>]` | One provider and one model list per head command, such as `claudex` or `claude-grok`. Deprecated: see [Retire custom heads](#retire-custom-heads). |
| Share listener | `0.0.0.0:3097` | `[share]` (`enabled`, `port`), written by `splice share on` | The door only, to your LAN; see [Use one machine's door from another](#use-one-machines-door-from-another). |
| Team server | the `listen` address | `[server]`; off without `listen` | A keyed door for other people; see [Team server mode](team-server-mode.md). |

The control port, head ports, share port and server address share one port space: splice refuses to boot when two of them collide.

The **door** is one listener with one model list for every provider splice serves. A head is a listener per provider, each with its own Claude Code folder and command. With the door, Claude Code talks to one address, and the model id on each request decides the provider:

1. A selector (`claude-<provider>--<model id>`, an older head prefix such as `claude-codex--`, or a prefix of your own from `[door.selector_aliases]`) runs on the provider it names. From then on, that session is on that provider. The prefixes are listed in [Models without a head](providers-and-accounts.md#models-without-a-head).
2. A Claude model id or tier (`claude-opus-5-5`, `opus`) runs where a provider serves that exact model. Otherwise it runs on the session's provider if that provider maps the tier with `model_slots`. A named Claude model that no provider serves or maps is refused by name. Haiku is the exception: Claude Code uses it for side calls such as titles, so it runs on the session's provider. Claude Code's own `anthropic.<model>` tier calls also always run, on the session's provider or the starting model.
3. Any other id is refused with HTTP 400, naming the model and pointing you to `splice claude` for the list it serves. Nothing is sent upstream.

Before a request leaves, splice strips a trailing window hint such as `[1m]` from the model id (see [Model ids, suffixes and the context window](#model-ids-suffixes-and-the-context-window)).

## `claude` on splice's door

The **door** is the gateway on the local control port (default `http://127.0.0.1:3096/door`). The selector on each turn tells splice which model and provider to use; you don't need a separate head for each provider. The terminal uses its own gateway key in splice's state folder. Claude Desktop has a separate key: `splice desktop off` or `splice desktop rotate-key` does not interrupt the terminal.

| Command | What it does |
| --- | --- |
| `splice claude` or `splice claude --json` | Show the lane, door address, starting model and why it was chosen, the model picker, and omitted providers or heads with reasons. `splice status` and `splice doctor` also show the lane. |
| `splice claude door [--model <selector>]` | Link plain `claude` to splice if needed and put new sessions on the gateway. An explicit starting selector must be served by the door. |
| `splice claude head` | Return new `claude` sessions to the configured head whose command is `claude`, if there is one. Clears the saved door model and removes splice's own `/login` file. Existing door sessions keep running. |
| `splice claude check [--json]` | Check whether plain `claude` on the gateway is the one way Claude Code starts through splice, and whether those launches see one model list. Exits 0 only when both checks pass. |

The selected lane and starting model are saved in `~/.splice/state/claude-lane.json` by default and survive restarts and upgrades. Without an explicit lane, a configured local head or remote command named `claude` takes precedence; otherwise a splice-linked `claude` uses the door. **New in 0.7.0:** `splice setup` no longer wraps plain `claude`; it offers a side-by-side launcher instead. An existing wrap is not removed on upgrade. To unwrap plain `claude` and use Anthropic directly again, turn off **Send the claude command through splice** under **Providers → Anthropic** in the console. Switching to the head lane is not the same as unwrapping.

A launch with `--model` uses that selection for the session. Otherwise plain `claude` on the door uses its saved starting selector if still served. With no valid saved choice, it takes the pinned or first model of the first signed-in provider (Claude accounts added to splice first), then the first served provider if none uses a login. A terminal door turn appears in `/api/perf/turns` with `door: "terminal"`. With no usable provider, the door refuses a turn and points you to `/login`.

### One model list and tier aliases

On the local gateway, Claude Code discovers its list from `GET /door/v1/models`. Local gateway launches, including legacy head commands that use the gateway, don't install a picker list or tier variables. Signed-in providers (including ChatGPT, Grok, Kimi and Muse) offer their models under their provider's model names, with `splice · <provider>` at the end of each description. Sign-ins and sign-outs reach the next listing without a daemon restart. API-backed providers such as OpenRouter and local servers also appear: the picker shows their declared models, or their discovered models when none are declared. A served model need not be in the picker to be selected with `--model`.

What the terminal's `GET /door/v1/models` returns, in Anthropic's model-list shape:

```json
{
  "data": [
    { "type": "model", "id": "claude-codex--gpt-6.2-sol", "display_name": "GPT-6.2 Sol",
      "description": "… · splice · codex", "created_at": "2026-11-19T00:00:00Z" }
  ],
  "has_more": false,
  "first_id": "claude-codex--gpt-6.2-sol",
  "last_id": "claude-codex--gpt-6.2-sol"
}
```

`limit` (1 to 1000, default 1000) and `after_id` page the list. A Claude model is listed by its own id (`claude-opus-5-5`) when the gateway would route that id to the same row; every other model is listed by its selector. Claude Code drops a listed id that names neither `claude` nor `anthropic`, so splice puts `claude-` in front of a selector that lacks both. Claude Desktop's key gets the same models from the same path with Desktop's extra fields (reasoning options, 1M support, family tier); see [Claude Desktop](claude-desktop.md).

Every list (terminal `/model`, Desktop's picker, `splice claude`, `GET /api/models` and the door) reads one catalog. The daemon builds it from each signed-in provider's live model list, fills a missing label, description or reasoning levels from splice's table of known models for that provider's host, and writes it to `model-catalog.json` in the state folder. It is rebuilt at daemon start, and again when a provider's credential or published model list changes: a sign-in, a sign-out, or an API key set or replaced.

An explicit selector picks its provider. A request for a Claude tier (`opus`, `sonnet`, `haiku` or `fable`) can use the session's current provider (the provider of the last selector it named), or the starting model's provider if the session hasn't picked one. Set `model_slots` **on the provider** to choose which model each tier means there. It maps tiers to model IDs, not to selectors, and does not change what's discoverable. One model can fill several tiers; a slot that names a model the provider neither declares nor lists is a configuration finding. On the session's provider, a tier runs the exact Claude model if that provider serves it, else the provider's model for the tier, else its pinned model. An exact Claude model that the gateway serves can still be selected by name; a named Claude model isn't silently replaced with a provider's pin just because the tier is unmapped.

For example, this is the tier map from the sample ChatGPT provider. Add the key inside your existing `[providers.codex]` table rather than declaring the table twice:

```toml
[providers.codex]
model_slots = { opus = "gpt-6-sol", sonnet = "gpt-5.6-terra", haiku = "gpt-6-luna", fable = "gpt-6-astra" }
```

On an older configuration, `splice check-config` warns about head-only tier settings; `splice check-config --fix` offers to move them to the provider. See the [configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing) for door commands and selector aliases, and the [sample topology](../../app/src/main/resources/splice.example.toml) for complete provider definitions.

### Model ids, suffixes and the context window

A model id is a selector: it chooses a row, and splice decides what reaches the provider. A trailing window hint, one bracketed number ending in `k` or `m` (`[1m]`, `[500k]`, any case), is stripped from the id before routing and before the request goes upstream, so `claude-codex--gpt-6.2-sol[1m]` and `claude-codex--gpt-6.2-sol` run the same model. Other brackets, such as `[preview]`, are part of the id. A `[1m]` in the id is the one hint Claude Code itself honours: it makes Claude Code hold a 1,000,000-token window for that session. Other hints only tell picker rows apart. Never spell a row past its real ceiling: `[1m]` on a 500k model lets Claude Code fill a context the provider refuses.

Claude Code decides when to compact from its own window and the token counts each reply reports. splice owns both:

- **The window Claude Code holds.** Every launch on the door sets `CLAUDE_CODE_MAX_CONTEXT_TOKENS` to one window for the terminal's sessions, sets `CLAUDE_CODE_AUTO_COMPACT_WINDOW` to the same value (at least 60,000) and sets `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=85`, so a window or percentage in your own settings never decides when a session compacts. The window is the starting model's context window, fixed the first time it is needed and saved as `window` in `claude-lane.json`; with no provider in the door it is 200,000.
- **The counts it sees.** On each reply splice scales the three input counts (uncached input, cache reads and cache writes) by the client window over the model's declared window, so a model with a 400k window reads as full when it is full, whatever window Claude Code holds. Output tokens are not scaled, and usage records keep the real counts. On ChatGPT rows with a calibrated compaction reserve, the scale aims Claude Code's compaction point at the model's window minus that reserve.

A model's declared window comes from, in order: its `context_window` on `[[providers.<key>.models]]`, then the provider's window rules and default, with a provider-level or head-level `context_window` overriding them. A provider with `served_window` reads it from the provider at daemon start. Window edits apply without a restart. See [Providers, models and prices](configuration-reference.md#providers-models-and-prices).

### Sign-in and speed commands

Plain `claude` on the door uses your usual `~/.claude` settings, MCP servers and history; splice does not set `CLAUDE_CONFIG_DIR`. It adds only its own `~/.claude/commands/login.md` if the file is absent and disables Claude Code's native `/login` and `/logout` for the door launch. Splice's `/login` opens the console's **Accounts** page in your browser, signed in, and its hook stops the turn before the model sees it. The hook also recognizes `/splice:login` when exposed. If you wrote your own `/login`, splice leaves it alone and `splice claude` reports the conflict; run `splice console` to reach Accounts.

Because the file lives in the usual Claude folder, an editor extension or another Claude Code not started by splice may offer the file alongside its native `/login` and resolve either entry to the file. Without the hook, the file gives you two commands: `splice console` for splice's accounts, and `claude auth login` for Claude Code's own Anthropic sign-in. `splice claude head` and `splice uninstall` remove splice's file, not yours.

| Hook or command | What to expect |
| --- | --- |
| `/fast [on\|off]` | On a door session that last ran a ChatGPT model, set Fast speed if the model offers it. Before a ChatGPT turn, or on another provider, leave Claude Code's own `/fast` alone. |
| `/ultrafast [on\|off]` | Set Ultrafast on a ChatGPT model that offers it. Before any model has run, the hook checks the pinned model of the first active ChatGPT provider. If the model doesn't offer the tier, speed stays unchanged. |
| Session start | The startup hook tells splice where the session started, so it can bind the session to a team using the working directory. |

Speed controls are per session: the bare command toggles that speed, `on` selects it, and `off` returns to Standard. The door stages the speed hook when a ChatGPT OAuth provider is in the lineup. A change is made by the hook rather than sent as a model prompt.

## Run Claude Code beside your usual launch

```bash
splice launch claude
```

`splice setup` and `splice setup --update` can link the optional `claude-splice` shortcut. Both forms go straight to the gateway regardless of plain `claude`'s lane, passing remaining arguments to Claude Code. Without a profile they use your usual Claude folder without installing anything in it. Sign-in hooks ride the launch's `--settings` overlay; without splice's `commands/login.md` already present, the unprofiled side-by-side launch leaves Claude Code's own `/login` available. Use `splice login` or `splice console` for splice's logins. For the graphical app, use [Claude (Splice)](claude-desktop.md).

The installed `splice` command is a link to the launch shim, which hands every `splice ...` command to splice's CLI program. `splice launch claude [args...]` therefore goes to the CLI's seat launcher: it reads the options below, and every word it does not know goes to Claude Code. With `seatd` installed the session runs in a seat; without it, the launcher says so and runs Claude Code directly. The optional `claude-splice [args...]` command skips the CLI program: the shim starts Claude Code on the door itself, with no seat and no availability check, and every argument except one `--profile <name>` goes to Claude Code. `splice launch` alone prints the usage and exits 2.

### Seat and availability options

`splice launch claude` takes these options before `--`:

| Option | What it does |
| --- | --- |
| `--name <seat>` | Name the `seatd` seat (letters, digits, `.`, `_`, `-`, up to 64 characters). Without it the seat is named after the working directory plus six random hex characters. |
| `--cwd <dir>`, `--work-dir <dir>` | Start in that directory instead of the current one. |
| `--model <model>` | The starting selector, passed to Claude Code. |
| `--profile <name>` | A [filtered launch profile](#filtered-launch-profiles); an unknown name exits 1. |
| `--detach` | Start the seat in the background and print `seat=<name> peer=<name>(attached\|attaching\|unavailable) workDir=<dir> [model=…] [pid=…] [brief=…]`. |
| `--brief <text>` | An opening prompt. From a peer-bound session it is sent as a [peer message](peers-and-harnesses.md#named-peers) once the new session attaches. |
| `--json` | With `--detach` only: print the launch as one JSON object (`ok`, `seat`, `peer`, `peerAttached`, `workDir`, `model`, `profile`, `pid`, brief fields). |
| `--direct` | Run Claude Code directly, without a seat. Cannot be combined with `--name`, `--detach`, `--brief` or `--json`. |
| `--fail-if-exhausted` | Refuse the launch when the availability check below warns. |

Before it starts anything, the seat launcher reads [live account availability](providers-and-accounts.md#live-account-availability) from the daemon. It checks the `--model` you named, or with none, the door's starting model. When that model is held or its provider is exhausted, it prints one line to stderr and suggests a model that is ready:

```text
splice launch: warning: model 'claude-opus-5-5' (anthropic) is currently exhausted: 0 of 2 logins open · 7d at 100%, resets Dec 1, 9:00 AM CST; available: claude-codex--gpt-6.2-sol; try --model claude-codex--gpt-6.2-sol
```

With no model to check, it warns only when every provider is unavailable. Without `--fail-if-exhausted` the launch goes ahead, and a `--detach --json` launch adds `availabilityWarning` and `availableModels` to its JSON. With `--fail-if-exhausted` the launch exits 1 before any seat or process starts; with `--detach --json` it prints `{"ok":false,"error":"<warning>","availabilityWarning":"<warning>","availableModels":[...]}`. A daemon that doesn't answer within 1.5 seconds skips the check. An option given twice, a missing value or `--json` without `--detach` exits 2. Without `seatd` installed, a plain launch runs Claude Code directly with a notice, and a launch that needs a seat exits 1.

To check without launching, ask `splice accounts`:

```bash
splice accounts --available                         # what can serve right now
splice accounts --available --json | jq -r '.available_models[]'
```

### Filtered launch profiles

Use a profile to start Claude Code with a filtered copy of your settings and tools rather than all your usual customizations. Put a table like this in `splice.toml` and restart splice so it reads the profile:

```toml
[launch.profiles.work]
keep_hooks = "own"
drop_hooks = ["SessionStart", "notify.sh"]
drop_blocks = ["team-notes"]
drop_names = ["team-", "old"]
```

```bash
splice restart
splice launch claude --profile work
```

| Key | Default | What it controls |
| --- | --- | --- |
| `dir` | `~/.splice/launch-profiles/<name>` | Destination Claude folder. An explicit path must be absolute after expanding `~/`; it cannot be the same as, contain, or live inside the usual Claude or Gemini directory, or resolve to another profile's folder. |
| `claude_json` | Shell's `$CLAUDE_CONFIG_DIR/.claude.json` if eligible; otherwise `~/.claude.json` | Read-only source for the profile's `.claude.json` state, including MCP servers and project metadata. See the [configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing) for allowed paths. |
| `keep_hooks` | `"own"` | `"own"` keeps your settings hooks, `"all"` also permits kept plugins' hooks, and `"none"` keeps neither. |
| `drop_hooks` | `[]` | Exact hook event names, or substrings in hook commands. |
| `keep_plugins` | `[]` | Keep installed plugins by name or `name@marketplace`. |
| `drop_blocks` | `[]` | Remove named blocks from the copied `CLAUDE.md`; see marker syntax below. |
| `drop_names` | `[]` | Omit skills, agents and commands whose names start with one of these prefixes. |

Put each `drop_blocks` marker on its own line. For `drop_blocks = ["team-notes"]`, use `<!-- team-notes -->`, `<!-- BEGIN team-notes -->`, or `# BEGIN team-notes` to open a block, and `<!-- /team-notes -->`, `<!-- END team-notes -->`, or `# END team-notes` to close it. XML blocks can open with attributes, such as `<team-notes audience="internal">`, and close only with `</team-notes>`. Matching XML tags can nest; a self-closing tag such as `<team-notes />` removes only its line. Splice keeps an unclosed block and reports it at launch.

Splice removes one `--profile <name>` or `--profile=<name>` before handing arguments to Claude Code; a `--` ends splice option parsing. A missing name, duplicate flag or unknown profile is an error. Before each launch, splice rebuilds its owned profile folder and sets `CLAUDE_CONFIG_DIR` to that folder for the child process. The source override applies only to `.claude.json`: settings and tools still come from `~/.claude`, and the project and session folders still link there so resume works. Splice strips Claude login and model-picker state and rebuilds MCP configuration from the selected source and its registry. It does not rewrite the source or take over a nonempty folder that it doesn't own.

## Retire custom heads

**Custom heads are deprecated and will be removed in a coming release.** Commands such as `claudex`, `claude-grok`, `claude-kimi`, `claude-muse` and other head commands linked by `splice add` still work in this release. Each uses its own Claude folder and prints a warning with the replacement to type. Most run through the same gateway and model list; a head that forwards your own Claude login still runs on that login. To replace a head, start `claude` on the gateway and choose its current selector with `/model`, for example `/model claude-codex--gpt-6.2-sol`. Existing selectors keep working.

| Command | Effect |
| --- | --- |
| `splice claude retire <command-or-key>...` | Move the named heads' splice-owned launch links and settings into a dated backup. |
| `splice claude retire --all` | Retire all eligible custom heads; upgrades do not retire them for you. |
| `splice claude restore <command-or-key>...` or `splice claude restore --all` | Restore from the latest matching backup, preserving backed-up files byte for byte. |
| `splice claude check [--json]` | Check the resulting launch paths and picker; neither form changes settings. |

Retirement leaves the head's `splice.toml` entry and provider credentials in place, so its models stay on the gateway. If you retire the head plain `claude` uses, splice puts new `claude` sessions on the gateway.

## Use one machine's door from another

On the machine that holds the logins:

```bash
splice share on        # opens port 3097 to this machine's LAN and prints the add command
splice share status    # prints it again with the door's model count
```

While sharing is on, run the printed command on the other machine, then start Claude Code:

```bash
splice remote add http://devbox.lan:3097
claude
```

That links `claude` on the second machine to the first machine's door with one URL in `[remote.claude]` in the second machine's `splice.toml`. It saves no login, key, token or model list; a launch fetches the current picker rows from the sharing machine. Each turn uses the first machine's credentials; `/model` lists its models and `/login` says where to sign in. Use `--as <command>` to link a different name. `splice remote` lists links and whether their machines answer; `splice remote remove <command>` removes one. An unreachable machine is reported before Claude Code starts. `splice remote set <command> --window <tokens>` pins the context window that command's sessions hold on this machine, and `--window server` gives the choice back to the serving machine; `splice remote refresh <server>` is for [a team server](team-server-mode.md).

The default share port is 3097; use `splice share on --port <port>` to change it. `splice share status` also prints the environment values for Claude Code clients without splice.

A machine shares its door as a whole. `splice remote add` refuses LAN addresses that name a single provider command or ask for a particular login or model list. An older `[remote.<command>]` entry for a per-command share still loads, but its launch tells you to re-add the server's door address. This is separate from [a keyed team server](team-server-mode.md).

The share listener accepts local-network and tailnet clients only: private and link-local sources, IPv6 sources on one of the machine's own /64s, and peers on its tailnet. The request's `Host` must name the machine and requests from a browser page are refused. There is no join, token or certificate: any device on the admitted LAN can run turns, and prompts and replies cross the LAN unencrypted. **Share only on a network you trust.** Close the listener on the sharing machine when you're done:

```bash
splice share off
```

The first sharing build (October 22–24) wrote imported commands as local heads. Splice refuses to boot with these entries and names each one. Use `splice remote add` with the serving machine's door address to replace an old head with a remote door entry of the same name and remove its old key from `keys.toml`. If you imported more than one name, repeat with `--as <command>` for each name.

## What the launcher does

The installed command links invoke [`splice-launch`](../../app/src/main/dist/bin/splice-launch), the shared shell shim. It reads the invoked name, starts the daemon if needed, asks the loopback control plane for a launch recipe, and executes the real Claude Code with that recipe. A gateway launch uses `ANTHROPIC_BASE_URL`, `ANTHROPIC_AUTH_TOKEN` and `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, not a `CLAUDE_CODE_USE_*` provider switch. Splice applies the client timeouts and the context window (see [Model ids, suffixes and the context window](#model-ids-suffixes-and-the-context-window)), and preserves your `NO_PROXY` entries while adding the door's host. Non-secret settings also ride the per-launch overlay, so a stale provider switch, credential, tier or window in the regular settings environment can't redirect the launch. An explicit `--model` and a caller-supplied `statusLine` are kept. The key is never in the overlay.

The shim carries your shell's `ANTHROPIC_CUSTOM_HEADERS` to the client, replacing only splice's own launch headers with fresh values; it doesn't send your shell headers with the recipe request. The daemon, not the wrapper, talks to the provider.

## Related pages

- [Getting started](getting-started.md#launch)
- [Providers and accounts](providers-and-accounts.md)
- [Claude Desktop and Antigravity](claude-desktop.md)
- [Configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing)
- [CLI and control plane API reference](cli-reference.md#accounts-launchers-sharing-and-remote-commands)
- [Peers and harnesses](peers-and-harnesses.md): seats, peer messages and the LAN share in context
- [Team server mode](team-server-mode.md): a keyed door for other people
- [Interpretability and observability](interpretability-and-observability.md): perf rows, traces and `splice doctor`
- [Disk and privacy](disk-and-privacy.md#what-splice-keeps-on-your-disk)
