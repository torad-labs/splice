[README](../../README.md) · [Wiki Home](README.md)

# Claude Desktop & Antigravity

Run a separate **Claude (Splice)** app on splice's gateway with `splice desktop on` (the default), or put your regular installed Desktop's Chat, Cowork and Code tab on splice directly with `splice desktop on --replace-default`. If Google's Antigravity CLI is installed and signed in, you can also pick its Gemini models in Chat and the Code tab.

There are two ways to run Claude Desktop on splice. Both point Desktop at the same local gateway and use the same model list, policy and Desktop key:

| | Isolated **Claude (Splice)** app (default) | Your installed Claude Desktop (`--replace-default`) |
| --- | --- | --- |
| Turn on | `splice desktop on`, then open **Claude (Splice)** from Applications or run `splice launch claude-desktop` (which also does the setup if `on` hasn't run yet) | `splice desktop on --replace-default`, then quit and reopen Desktop |
| Turn off | Quit the Claude (Splice) app, then `splice desktop off` | `splice desktop off`, then quit and reopen Desktop |
| What you see | A second Desktop app beside your usual one, which keeps its claude.ai sign-in | Your usual Desktop opens straight on splice, with no claude.ai sign-in |
| Where its configuration lives | `Claude-3p/configLibrary/` inside the isolated `claude-splice` profile folder | Desktop's own `Claude-3p/configLibrary/` |
| When a managed Desktop configuration decides the provider | `on` refuses | `on --replace-default` refuses too |

## Claude Desktop on splice

Start with at least one model served by splice, then run these commands in a terminal:

```bash
splice desktop on
splice desktop
```

If `seatd` is missing and you have not already answered, `splice desktop on` offers **Install seatd** (Enter), **Go on without seatd** and **Stop**. Without it, ordinary Code sessions run directly, without live switching, the native Gemini launcher, sign-in help or automatic peer attachment. Splice verifies the download against the reviewed SHA-256 checksum in the running Splice version's release before installing it, and links `seatd` and `seat` into `~/.local/bin` only when those names are free or already point into splice's own `seatd` folder. The [seatd release pin](../../tools/release/seatd.json) records the reviewed release version, platform archives and checksums.

A failed download with no existing copy offers **Try again**, **Go on without seatd** or **Stop**. Scripts install by default unless you declined earlier. Set `SPLICE_SEATD=no` to skip or `yes` to install. A failed download that needs your answer exits 4. `--yes` only confirms Desktop configuration.

#### Your own seatd

`seatd` is its own program with its own releases, and you may already run one. splice uses the `seatd` your shell runs: the first `seatd` on your `PATH` or in `~/.local/bin` that has `seatd-pipe` beside it. With one there, splice does not offer to install another, does not replace or relink yours, and its launchers run your `seatd-pipe`. Only when the machine has none does splice offer its own copy, which it keeps in `~/.local/share/splice/seatd` and updates with splice.

`splice doctor` says which one it found and what that program said of itself (`seatd version --json`): `installed (0.3.0)` for splice's copy, `installed (0.3.0, installed outside splice, at <path>)` for yours. When a `seatd` lacks something splice uses, the row is a warning that names what is missing and whose it is to update. So is a `seatd` whose running daemon is still an older build. See [Moving to seatd 0.3.0](getting-started.md#moving-to-seatd-030). A program named `seatd` with no `seatd-pipe` beside it is Linux's seat daemon, not this one, and is passed over.

Once `seatd` is settled, default `on` (without `--replace-default`) asks nothing more: it goes straight to setting up the isolated **Claude (Splice)** gateway profile. Pass `--replace-default` to put your regular installed Claude Desktop (all of it: Chat, Cowork and the Code tab) on splice instead; before doing that, `on --replace-default` (without `--yes`) first says what it costs (conversations stay on this computer, Remote Control and Anthropic's cloud environments aren't offered, and SSH sessions can't reach the local-only gateway) and asks `Put your default Claude Desktop on splice? [y/N]`. Enter means no, and `splice: nothing was changed.` ends the command with exit 1. `--yes` skips only this question; without a terminal and without `--yes`, `on --replace-default` refuses and changes nothing, naming `splice desktop on --replace-default --yes` to go on.

After it enables Desktop, `on` offers to install the [managed Code-tab launcher](#managed-code-tab-launcher) and, if `agy` is on your `PATH`, checks that [Antigravity is ready](#use-gemini-through-antigravity). By default `on` only writes the isolated profile's configuration and doesn't start the app: open **Claude (Splice)** from Applications, or run `splice launch claude-desktop`, when you're ready. There is no claude.ai sign-in in this profile: its conversations are kept on this computer, not in your claude.ai account. With `--replace-default`, `on` instead sets up your regular installed Desktop whole, in third-party (3P) gateway mode, with nothing to paste and no extra app-mode flag — Chat and Cowork move along with the Code tab — then **quit and reopen Claude Desktop**.

| Command | What it does |
| --- | --- |
| `splice desktop on [--model <id>] [--replace-default] [--yes]` | Offer to install `seatd` if missing. By default, set up the isolated **Claude (Splice)** gateway profile with no further question. With `--replace-default`, instead show what putting your regular Desktop on splice costs and ask before applying its 3P configuration; `--yes` skips only that confirmation. An unavailable model or a managed Desktop configuration that decides the provider is refused, with a [recovery menu](#guided-setup-and-recovery) on a terminal. |
| `splice desktop on --door <address> [--model <id>]` | Put the isolated **Claude (Splice)** profile on [another machine's door](door-and-launchers.md#claude-splice-on-another-machines-door) instead of this one's; your regular Claude Desktop is left alone. The address is read as `splice remote add` reads one (`devbox.lan` is `http://devbox.lan:3097/door`), and the machine must answer its door first, or nothing changes. Not with `--replace-default`. `splice desktop on` without `--door` puts Claude (Splice) back on this machine's door. |
| `splice desktop [--json]` | Show the mode, whether Desktop has used the changed configuration since launch, the door, default, picker, omitted providers or heads with reasons, feature availability by mode, and the last door turn. `--json` prints the daemon's state document. `splice doctor` names the mode and warns when Desktop needs to be reopened or when Desktop is enabled but `seatd` is missing. |
| `splice desktop off` | Close the door and undo whichever configuration `on` installed — the isolated profile by default, or your regular Desktop's with `--replace-default`; then quit and reopen whichever app was on splice. |
| `splice desktop rotate-key` | Replace only the Desktop key. The old key is refused immediately; the helper gives Desktop the new key within five minutes in app mode. |
| `splice desktop wrapper [--print \| --check \| --install]` | Show, check or install the [managed Code-tab launcher](#managed-code-tab-launcher). A wrong argument prints the usage and exits 2. |
| `splice desktop credential`, `splice desktop launch …`, `splice desktop acp …` | Internal entry points that Desktop and its launcher run; see [internal entry points](#internal-entry-points). |

Full argument tables are in the [CLI reference](cli-reference.md#accounts-launchers-sharing-and-remote-commands). Every verb except `credential`, `launch`, `acp` and `wrapper` asks the running daemon, which starts if needed; those four work without it.

Desktop's modes are `app` (splice's 3P gateway configuration applied to your regular Desktop, via `on --replace-default`), `side_by_side` (the isolated Claude (Splice) profile, `on`'s default), `standard` (a Code-tab-only setup left by an older splice), `other` (another configuration controls Desktop's provider), and `off`. An older standard mode keeps working until `on` or `off` replaces it. To clear an old setup, remove its variables under **Claude Desktop → Settings → Claude Code → Environment variables** as directed by `splice desktop off`: splice doesn't edit that encrypted store. The old variables are `CLAUDE_CODE_USE_MANTLE`, `ANTHROPIC_BEDROCK_MANTLE_BASE_URL`, `AWS_BEARER_TOKEN_BEDROCK`, `CLAUDE_CODE_MAX_CONTEXT_TOKENS` and `CLAUDE_CODE_AUTO_MODE_SERVER`.

### What `splice desktop on` changes on disk

| Place | What `on` writes |
| --- | --- |
| The isolated profile's 3P library (default): `~/.config/claude-splice/Claude-3p/configLibrary/` on Linux (`$XDG_CONFIG_HOME/claude-splice/Claude-3p/configLibrary/` when set), `~/Library/Application Support/claude-splice/Claude-3p/configLibrary/` on macOS | Splice's own configuration entry under the fixed id `7148b1a4-cf16-4acb-8147-275ca39063b2`, and an entry named `splice` in `_meta.json`, applied. Never creates or touches Desktop's own `Claude-3p/configLibrary/`; restores that library first if an older `--replace-default` takeover was recorded. |
| Desktop's own 3P library, with `--replace-default`: `~/.config/Claude-3p/configLibrary/` on Linux (`$XDG_CONFIG_HOME/Claude-3p/configLibrary/` when set), `~/Library/Application Support/Claude-3p/configLibrary/` on macOS | Splice's own configuration entry, and an entry named `splice` in `_meta.json`, applied. What `_meta.json` applied before is kept in splice's Desktop record so `off` can apply it again. Every other entry is left alone. |
| `<state>/desktop-credential`, `<state>/desktop-launch` | Owner-only (0700) scripts Desktop runs, refreshed at each `on` and daemon start; see [internal entry points](#internal-entry-points). Neither holds a key. `<state>/desktop-mcp` is laid the same way once profile sync needs a bridged MCP server. |
| `<state>/desktop-key` | The Desktop key, owner-only, minted on first use. |
| `<state>/desktop.json` | Splice's Desktop record: on or off, Desktop's default model, what `on` replaced, and when the configuration was last written. |
| The profile's `Claude-3p` data | Missing MCP entries, preferences, extensions and skills; see [profile sync](#policy-session-import-and-profile-sync). |
| `~/.claude/settings.json` | Nothing new. Values an older splice wrote there for Desktop are removed, restoring what they replaced. |

`<state>` is splice's state folder, `~/.splice/state` by default. The configuration points `inferenceGatewayBaseUrl` at `http://127.0.0.1:<control_port>/door` (default port 3096) and names `<state>/desktop-credential` as its `inferenceCredentialHelper`, with a five-minute credential lifetime; no Desktop gateway key is stored in Desktop's files.

```mermaid
flowchart LR
    Desktop["Claude Desktop: Chat, Cowork, Code"] -->|"Messages API · Desktop key"| Door["Local Splice gateway /door"]
    Door -->|"Model selects provider"| Provider["Provider · configured login or API key"]
    Helper["desktop-credential"] -->|"Provides the local key"| Desktop
```

The gateway accepts the Desktop key as a bearer or as `x-api-key`; the management and turn keys cannot stand in for it. `splice rotate-key` leaves the Desktop key alone, and the Desktop rotation doesn't touch the terminal's key. Each Desktop door turn appears on `/api/perf/turns` with the model that ran and `door: "desktop"`.

`splice desktop off` and `splice uninstall --all` remove the 3P configuration installed by `on`, its library entry and helpers, and an empty library folder created by splice. The previously applied configuration is restored unless you applied another in the meantime, in which case that one stays. These commands don't erase your conversations or the side-by-side profile, and they revert the [managed Code-tab launcher](#remove-the-launcher) if it still points to Splice. A managed Desktop configuration can take precedence over the local library, and then both default `on` and `on --replace-default` refuse. On Linux splice reads `/etc/claude-desktop/managed-settings.json` and allows a file that Claude Desktop 20.3155.1 keeps reading local configurations beside: one whose keys only turn features on or tune them, such as `claudeCodeProcessWrapperEnabled` or `disableAutoUpdates`. It refuses a file that names a provider or sets any other key (the refusal lists them), and one Desktop can't use: not a JSON object, empty, or writable by anyone but root. On macOS the file is `com.anthropic.claudefordesktop.plist` under `/Library/Managed Preferences/` (machine-wide or in your user's folder there), and splice refuses if it exists, without reading it. splice never writes either file, and doesn't read or write Desktop's keyring or encrypted stores.

### Quit and reopen Desktop after every change

Claude Desktop reads its applied configuration, its policy, its model list and `claude_desktop_config.json` only when it starts. After `on`, `off`, a policy change in the console, a sign-in, an added provider, a change of a provider's serving mode or starting models on the console's Gateway page, a `[desktop]` window change, a changed MCP server, an mcp mode switch or a managed settings change, **quit the whole app** and open it again. Closing its window leaves the app running on the old configuration. `splice desktop`, `splice doctor` and the console's `restart_required` flag say when Desktop hasn't been reopened since splice last wrote its configuration for `on`, `off` or a policy change. Each of those writes gives the configuration a revision that Desktop sends with every request, so messages from a Desktop still open on the older one don't clear the flag. A model-list republish alone, such as a Gateway page change, doesn't raise that flag, so reopen Desktop yourself after one.

### Keep a separate Claude (Splice) app

```bash
splice launch claude-desktop
```

Default `splice desktop on` already sets up this isolated profile, but doesn't start the app. `splice launch claude-desktop` does the same setup if `on` hasn't run yet, then starts the installed app with that separate profile, leaving your regular Desktop and its claude.ai sign-in alone. Arguments after `claude-desktop` go to the app unchanged. The profile is `~/.config/claude-splice` on Linux (`$XDG_CONFIG_HOME/claude-splice` if set) or `~/Library/Application Support/claude-splice` on macOS. Each launch:

1. Reports what is unavailable if `seatd` is missing. Launching never downloads it or asks about it.
2. Starts the daemon if needed, offering a retry or the terminal `splice launch claude` command if it can't.
3. Finds Claude Desktop: `claude-desktop` on your `PATH`, `/usr/bin/claude-desktop`, `/usr/local/bin/claude-desktop` or `/opt/Claude/claude-desktop` on Linux, and `/Applications/Claude.app` or `~/Applications/Claude.app` on macOS. If none is there it offers a retry or the terminal command.
4. Writes splice's configuration (entry `splice`, under a UUID id, which is the only kind Desktop reads) into the profile's `Claude-3p/configLibrary/` and applies it, or refreshes it if the profile already points at the door, lays the helper scripts and the Desktop key, marks Desktop on in splice's record, and asks the daemon to publish the current model list into it.
5. On a terminal, offers the [managed Code-tab launcher](#managed-code-tab-launcher) if it isn't installed.
6. Starts the app. On Linux it runs with `XDG_CONFIG_HOME` set to the profile and `--class=ai.torad.claude-splice`; on macOS with `--user-data-dir=<profile>/Claude-3p`. It prints `splice: launching Claude (Splice) on <door> (profile <profile>)`.

`splice setup`, `splice setup --update`, `splice desktop on`, and `splice launch claude-desktop` install a **Claude (Splice)** application launcher: `~/.local/share/applications/ai.torad.claude-splice.desktop` on Linux (under `$XDG_DATA_HOME` if set) or `/Applications/Claude (Splice).app` on macOS (falling back to `~/Applications/Claude (Splice).app` when `/Applications` is not writable). Both run `splice launch claude-desktop`. Splice marks the launchers it writes, never overwrites one you made (`splice desktop on` then says why there is none and to use the command), migrates a Splice-managed `~/Applications/Claude (Splice).app` into `/Applications` when writable, and `splice uninstall --all` removes only its own. More generally, any Desktop started on a config folder of its own one level below your usual one (`~/.config/<name>` on Linux, `~/Library/Application Support/<name>` on macOS) whose applied configuration points at the local door gets the same model list and policy.

## The model catalog and reasoning picker

Splice builds one `model-catalog.json` (in `<state>`) at daemon startup from the providers it serves, including signed-in accounts, and updates the lineup as credentials, provider rosters or context windows change. The file lists every model a provider offers; which of them Desktop's picker shows is decided afterwards by each provider's [serving mode](#which-models-desktop-lists). For each model it takes the name, description, reasoning levels and context window from the provider's own model list. Where the provider leaves a fact out, splice fills it in this order: a declared [`[providers.<key>.quirks.chat_effort_vocabulary]`](configuration-reference.md#provider-wire-quirks) supplies reasoning levels for a Chat Completions endpoint that publishes none, then splice's built-in table of known models supplies names, descriptions and levels, matched on the provider's host and the exact model ID so one vendor's facts never reach another's (Antigravity, which has no HTTP address, is matched on its provider key instead), and failing that, every model gets the default `low`/`medium`/`high` ladder (default `high`), so each has a reasoning selector without anything set in `splice.toml`; Claude's own models keep the levels Desktop already has for them. A model that still has no description gets a generated one-line description. Only `reasoning_effort = false` in a provider's quirks, which stops splice sending an effort to that provider at all, takes the selector off its models; a listing that says a model doesn't reason does not. A picked model runs on its own provider with that provider's logins, cooldowns and failures. The Code tab's ordinary Claude Code sessions use the same `~/.claude` as the terminal: `splice desktop on` doesn't put new gateway settings in `settings.json` or in the terminal environment.

`splice desktop on --model <id>` sets Desktop's own gateway default without changing the terminal's `claude`. It accepts a served selector or the ID shown by Desktop. Without a model argument, splice keeps the previous choice if served, otherwise it uses the first provider's pinned or first model. In the generated picker, native Claude models stay first, newest first (of one version, Fable, Opus, Sonnet, then Haiku); a selected non-Claude default leads the remaining rows. So the saved gateway default need not be the first row Desktop displays. Use the picker to choose a different model explicitly.

| Surface | What it supplies |
| --- | --- |
| `GET /door/v1/models` and legacy `GET /desktop/v1/models` | With the Desktop key, both serve the same discovery catalog, including Desktop-only models. Each row keeps the provider's published properties and adds `id`, `display_name`, `description`, `supports_1m`, `max_input_tokens` (the provider's real ceiling), `max_effort_level`, `supports_reasoning`, `capabilities.effort` and `runtime`, and the fields an OpenAI client reads (`object`, `created`, `owned_by`, beside `object: "list"` on the body), so the list is one an OpenAI SDK reads too. The gateway preserves provider-supplied `thinking` metadata; for known named levels without it, splice publishes `{"type": "effort", "effort_options": [...]}` with the actual levels, marking the default as `recommended` when known. |
| `inferenceModels` in the applied 3P configuration | Desktop 6.28899.2 takes the picker from this catalog projection and joins discovery by model ID for descriptions and for names without a `labelOverride`. Each entry has `name` (the ID), `labelOverride` for a non-Claude model, `supports1m` and `prefer1m` where they apply, `anthropicFamilyTier` and `isFamilyDefault` for a Claude model, and `behavesAs` and `maxEffort` below. Splice keeps `modelDiscoveryEnabled` on. |
| `behavesAs` and `maxEffort` | This Desktop version doesn't build its reasoning selector from discovery's `thinking`. For a non-Claude model with named levels, splice sets `behavesAs` to the newest served Claude Opus (or built-in `claude-opus-4-8` when no Claude Opus is served) and `maxEffort` to the highest of the model's levels in Desktop's low, medium, high, xhigh and max sequence. |

`maxEffort` caps Desktop's own low, medium, high, xhigh and max sequence; it cannot express gaps, `minimal` or `ultra`. A visible selector doesn't prove it shows the provider's exact levels: compare it with gateway discovery. Splice republishes the configuration at startup and when credentials or the served roster change; `POST /api/desktop/publish` (management key) writes the current list into every Desktop library on the door again without asking the providers. Then [quit and reopen the whole app](#quit-and-reopen-desktop-after-every-change) to see it.

### Which models Desktop lists

Each provider has a **serving mode** that decides which of the models it offers appear in pickers. The default is `latest`, so a provider that lists many generations shows only the current ones. You set the mode on the console's **Gateway** page ([Web console, sessions and usage](console-and-sessions.md) describes the page and its `/api/gateway` routes); splice keeps it in `<state>/gateway-models.json`, written owner-only. A provider with no entry in that file is on `latest`, and changing a provider from another mode back to **Latest only** removes its entry. When it is already on **Latest only**, pressing that again does nothing: to clear switched models, switch each one back, or press **Reset all to Latest**, which resets every provider.

| Mode (Gateway page label) | What Desktop lists for that provider |
| --- | --- |
| `latest` (**Latest only**, the default) | One model per model family: the newest version the provider lists. A family is the model's name without its version numbers, date stamps and preview tags, so variants such as `-mini` or `-codex` are families of their own. On top of that it always keeps the models you named in `splice.toml`: those assigned to a Claude tier with `model_slots`, the provider's `pinned_model` when you set one, and, for a provider that doesn't use a login (an API key, custom or local provider), the models you declared there. |
| `all` (**All**) | Every model the provider offers. |
| `none` (**Off**) | None of its models. |

Switching a single model on or off on the Gateway page adds it to, or hides it from, what the mode lists.

How `latest` groups models and picks the newest is in [one model list and tier aliases](door-and-launchers.md#one-model-list-and-tier-aliases).

The mode applies to every list built from the provider's models: the `inferenceModels` in Desktop's configuration, Desktop's discovery rows, `GET /door/v1/models` and the picker rows that `splice claude --json` and `splice desktop --json` print. It also applies to providers only Desktop runs, so Antigravity's Gemini models follow it too. It only changes what is listed. `model-catalog.json` still holds every model, and splice's own routing isn't filtered by it, so a session already running on a model that a mode now hides keeps running.

A change on the Gateway page takes effect without restarting splice. After it saves the policy, the daemon writes the current model list into every Desktop library on the door, your own and any side-by-side one, without asking the providers again, and then answers the page. Desktop reads that file only when it starts, so **quit the whole app and open it again** before the picker shows the change ([why](#quit-and-reopen-desktop-after-every-change)). Setting Desktop's starting model on the Gateway page works like `splice desktop on --model`: it needs a model the door serves, a model it doesn't serve is refused with a 400, and the list is republished straight away when Desktop is on splice.

### Code tab context windows

Desktop's Code tab uses a 200,000-token window, or 1,000,000 tokens for a model picked as its 1M variant. Splice scales the usage counts it reports to Desktop so the Code tab compacts relative to the model's own window. Discovery still reports the provider's real ceiling in `max_input_tokens`; compaction follows the scaled counts, not that field.

If your Desktop installation uses different windows, set [`code_window` and `code_window_1m`](configuration-reference.md#desktop-code-tab-windows) in the `[desktop]` table of `splice.toml` to match. A model is offered a 1M variant (`supports_1m`) when its real window reaches `code_window_1m`, and `code_window_1m` can't be smaller than `code_window`. Restart the daemon and reopen Desktop after changing these values.

## Policy, session import and profile sync

The [shipped Desktop policy](../../features/desktop/src/main/resources/claude-code-desktop-policy/ccd-policy.json) enables Chat and Cowork, the built-in browser, extensions, projects, scheduled tasks, skills, user-added plugins and marketplaces, local MCP servers and tool search. The workspace can reach every host by default and MCP tool calls may run for 30 minutes. Under it, splice turns on projects and auto mode unless something above sets them. The 3P configuration then takes supported preferences from your Claude Code setup: effort (`effortLevel`, when it is low, medium, high, xhigh or max), the default permission **mode** (`permissions.defaultMode`, with `default` read as Desktop's `manual`), prompt suggestions (`promptSuggestionEnabled`), and reachable plugin marketplaces. It reads `~/.claude/settings.json`, `settings.local.json` (which wins) and `plugins/known_marketplaces.json`, plus `extraKnownMarketplaces` in both settings files; it doesn't edit those files to pass along your preferences. GitHub, git and hosted-file marketplaces can carry over; local folders, sparse checkouts and credentialed URLs don't.

Your Code tab still reads Claude Code's MCP configuration, permission rules and status line. Splice doesn't copy those into **managed policy**: a managed MCP server could displace your Code-tab servers, Code permission rules shouldn't govern Chat or Cowork, and Desktop restricts policy-supplied status lines. Chats and projects don't read it, so splice gives them your MCP servers through the profile's own file; see [profile sync](#policy-session-import-and-profile-sync).

| Where to change it | How it applies |
| --- | --- |
| **Settings → Claude Code Desktop Policy** in splice's console | Change app surfaces, Code and model settings, MCP and plugins, browser and network policy, or import preferences; see [Desktop policy in the console](#desktop-policy-in-the-console). Overrides live in `~/.splice/state/desktop-policy-overrides.json` by default and are published to applied configurations on the door, including side-by-side profiles. Reopen Desktop to apply. |
| Desktop's own configuration | `on` writes splice's configuration whole. Later publishes fill unset policy and add missing marketplaces, including in a configuration you made that points at the door. Values you set there, including false, stay put unless you explicitly override them in splice's console. |
| Gateway connection and model list | Splice owns the door address, credential helper, standing 3P policy and generated `inferenceModels`; they're not console-editable policy overrides. |

For agent-assisted Desktop policy inspection and configuration, Splice also bundles the `splice-desktop-policy` skill (with the full key catalog and `ccd-policy.json`) inside its Claude Code plugin: run `splice plugin show splice-desktop-policy` to print it offline or `splice plugin install` to install `splice@skills-dir`.

### Desktop policy in the console

The console calls this page **Claude Code Desktop Policy**. Open the console, go to **Settings** and press **Claude Code Desktop Policy**. Its figure counts the keys you have set there (`N set here`), and its caption reads **Claude Code Desktop Policy**, or **Reopen Claude Desktop to apply** while a change waits for Desktop, **Overrides file unreadable** when the overrides file can't be read, and **Opens once the door is up** or **Not read** when the daemon can't answer yet. The page shows each key in five groups, with its name, a one-line description and a control. Its keys, groups, labels and defaults are the ones in the table below. Every change saves the moment you make it, and the row says **Saved**, **Saved · reopen Desktop**, or why splice refused it. A row you have set shows **Set here** and a **Reset** button that puts the key back to the value below it; other rows show **Default**. A banner **Quit Claude Desktop and open it again** appears while Desktop hasn't read the last change, **Overrides not used** when the overrides file can't be read, and **Ignored in the overrides file** names keys there that splice doesn't use.

The default is the shipped policy with your Claude Code preferences laid over it, as described above.

| Group | Setting (key) | What it controls | Values (default) |
| --- | --- | --- | --- |
| Surfaces | Home (`desktopHome`) | What Desktop opens on; **No VM** runs Cowork without its VM | `standard`, `simple`, `no-vm`, `off` (`standard`) |
| Surfaces | Code tab (`isClaudeCodeForDesktopEnabled`) | Claude Code inside Desktop | on/off (on) |
| Surfaces | Projects (`projectsEnabled`) | Chat and Cowork projects | on/off (on) |
| Surfaces | Scheduled tasks (`scheduledTasksEnabled`) | Tasks that run on a schedule | on/off (on) |
| Surfaces | Skill creation (`skillCreationEnabled`) | Whether Desktop may write new skills | on/off (on) |
| Code & models | Default effort (`defaultModelEffort`) | Effort a new session starts at | `low`, `medium`, `high`, `xhigh`, `max` (`high`, or your Claude Code `effortLevel`) |
| Code & models | Prefer 1M context (`modelPrefer1mContext`) | Use the long window where a model has one | on/off (on) |
| Code & models | Permission mode (`codeDefaultPermissionMode`) | How a Code session asks before acting | `default` (Desktop: `manual`), `acceptEdits`, `plan`, `auto`, `dontAsk`, `bypassPermissions` (your Claude Code default mode, else unset) |
| Code & models | Auto mode (`autoModeEnabled`) | Whether Code sessions may run in auto mode | on/off (on) |
| Code & models | Prompt suggestions (`promptSuggestionEnabled`) | Suggest the next prompt | on/off (on, or your Claude Code setting) |
| MCP, extensions & plugins | Desktop extensions (`isDesktopExtensionEnabled`) | Installing `.mcpb` extensions | on/off (on) |
| MCP, extensions & plugins | Local MCP servers (`isLocalDevMcpEnabled`) | Servers from Desktop's own config file | on/off (on) |
| MCP, extensions & plugins | Remember Always allow (`mcpPersistentAlwaysAllowEnabled`) | Keeping a tool's **Always allow** | on/off (on) |
| MCP, extensions & plugins | MCP tool timeout (`mcpToolTimeoutSec`) | How long one MCP tool call may run, in seconds | 60–3600 (1800) |
| MCP, extensions & plugins | Plugin marketplaces (`allowedPluginMarketplaces`) | Marketplaces Desktop offers: GitHub `owner/repo` or marketplace URLs | list (`anthropics/claude-plugins-official` plus your reachable Claude Code marketplaces) |
| MCP, extensions & plugins | Add marketplaces (`userPluginMarketplacesEnabled`) | Whether people may add their own | on/off (on) |
| MCP, extensions & plugins | Upload plugins (`userPluginUploadsEnabled`) | Whether people may upload a plugin | on/off (on) |
| Browser & network | Built-in browser (`builtinBrowserEnabled`) | Claude's own browser tools | on/off (on) |
| Browser & network | Sites by default (`builtinBrowserDefaultDomainPolicy`) | Whether the browser allows or blocks a site it has no rule for | `allow`, `block` (`allow`) |
| Browser & network | Cowork hosts (`coworkEgressAllowedHosts`) | Hosts Cowork may reach; `*` is all | list (`*`) |
| Browser & network | Skip fetch check (`skipWebFetchPreflight`) | Fetch pages without a preflight request | on/off (on) |
| UX & import | Tool search (`toolSearchEnabled`) | Load tools as a session needs them | on/off (on) |
| UX & import | Keep awake (`keepAwakeEnabled`) | Keep the computer awake during a task | on/off (on) |
| UX & import | Developer mode (`developerModeEnabled`) | Desktop's developer tools | on/off (on) |
| UX & import | Quick entry screenshots (`quickEntryScreenshotsEnabled`) | Attaching a screenshot in quick entry | on/off (on) |
| UX & import | Quick entry files (`quickEntryFileSharingEnabled`) | Attaching a file in quick entry | on/off (on) |
| UX & import | File uploads (`userFileUploadsEnabled`) | Uploading files into a chat | on/off (on) |
| UX & import | claude.ai import (`claudeAiImport`) | Offer to import earlier history | object: `enabled` (true), `automatic3pImport` (true), `bannerBehavior` `off`/`detect`/`show` (`show`), `bannerMaxDismissals` 1–10 (10) |

A list control has **Remove** beside each entry and a field with **Add**. Cowork hosts take `*`, a name such as `example.com` or `*.example.com`, each with an optional port, up to 200 entries. A typed marketplace is read as GitHub when it is `owner/repo`, as a git remote when it ends in `.git` or starts with `git@`, and as a hosted marketplace file otherwise; an address carrying a user name or token is refused. The console's **claude.ai import** row sets **Import** and **Banner**; the other two parts keep their default unless you set them through the API.

These keys are splice's own and no override reaches them: `inferenceProvider`, `inferenceGatewayBaseUrl`, `inferenceGatewayAuthScheme`, `inferenceCredentialHelper`, `inferenceCredentialHelperTtlSec`, `inferenceCustomHeaders`, `inferenceModels`, `deploymentMode` (`3p`), `disableDeploymentModeChooser` (true), `modelDiscoveryEnabled` (true), `inferenceGatewayAutoModeServerChecks` (false), `inferenceModelPricingEnabled` (false), `inferenceStreamIdleTimeoutSec` (900), `claudeCodeProcessWrapperEnabled` (true) and `deploymentDisplayName` (`Splice`).

### The policy API

Both routes are on the control port and need the management key, as described in [keys and the control plane](console-and-sessions.md#keys-and-the-control-plane). Answers carry `Cache-Control: no-store`.

```bash
# Read every group, each key's default, effective value and override, the locked keys and restart_required
curl -fsS -H "Authorization: Bearer $(cat ~/.splice/state/mgmt-key)" \
  http://127.0.0.1:3096/api/desktop/policy

# Set keys; null puts a key back to its default
curl -fsS -X PATCH -H "Authorization: Bearer $(cat ~/.splice/state/mgmt-key)" \
  -H "Content-Type: application/json" \
  -d '{"defaultModelEffort": "xhigh", "mcpToolTimeoutSec": 2400, "promptSuggestionEnabled": null}' \
  http://127.0.0.1:3096/api/desktop/policy
```

`GET /api/desktop/policy` answers:

```json
{
  "groups": [
    {
      "id": "code",
      "title": "Code & models",
      "keys": [
        {
          "key": "defaultModelEffort",
          "label": "Default effort",
          "description": "Effort a new session starts at",
          "type": "enum",
          "options": ["low", "medium", "high", "xhigh", "max"],
          "default": "high",
          "effective": "xhigh",
          "override": "xhigh",
          "overridden": true
        }
      ]
    }
  ],
  "locked": ["inferenceProvider", "inferenceGatewayBaseUrl"],
  "overrides_error": null,
  "ignored": [],
  "restart_required": true
}
```

The group IDs are `surfaces`, `code`, `extensions`, `browser` and `experience`. `type` is `boolean`, `enum` (with `options`), `integer` (with `min` and `max`), `hosts`, `marketplaces` or `import`. `effective` is the value in the configuration Desktop applies, which can differ from `default` with no override: a value written earlier stays when your Claude Code setting or a shipped default changes, until you set or reset the key or run `splice desktop on` again. `restart_required` is true while Desktop, on splice's configuration, hasn't been reopened since splice last wrote it.

`PATCH /api/desktop/policy` takes an object of keys, each a value to keep or `null` to reset. Each key is checked independently. For `codeDefaultPermissionMode`, `"default"` and `"manual"` both mean **Ask first**. Splice saves and publishes `"manual"`, just as Desktop does. This is different from `null`, which removes the override and restores your own preference. GET lists accepted aliases separately from the picker options.

When upgrading from a build that rejected `"default"`, resend the **whole original patch**. Earlier builds did not save any of its keys. Fully quit and reopen Desktop after saving.

| Status | When |
| --- | --- |
| 200 | The `GET` answer plus `published` (configuration count, `null` before the door opens) and `applied` (accepted keys including resets). If some keys were rejected, `keys` names each one with its reason. Their old values are unchanged. |
| 400 | Invalid JSON body, no keys, or no acceptable keys. Nothing changes. `error` explains why and `keys`, when present, maps rejected keys to reasons. |
| 409 | The overrides file exists but can't be read as a JSON object. Fix it or move it aside. |
| 500 | The overrides file couldn't be written, or Claude Desktop's configuration couldn't be. In the second case your change is kept and splice tries it again the next time it publishes the configuration. |
| 503 | The daemon's door isn't up yet. |

The overrides file, `<state>/desktop-policy-overrides.json`, is one flat owner-only (0600) JSON object of the keys you set, written whole on each change. Only console keys with a valid value are used; anything else in it is listed in `ignored` and given to no Desktop.

### Session import and profile sync

The Code tab's Claude Code transcripts live with the terminal's and those sessions see one another as peers. Desktop's own list shows sessions it started. The shipped policy turns on Desktop's import offer (`claudeAiImport` with `enabled` and `automatic3pImport` on, `bannerBehavior: "show"` and up to 10 dismissals), so Desktop on the gateway can bring the Claude Code sessions on this computer into its Code-tab list. Importing copies sessions; it doesn't create a live mirror.

On setup and when the 3P configuration is published, splice fills missing non-auth setup in the gateway profile's `Claude-3p` data from your usual Desktop (`~/.config/Claude` on Linux, `~/Library/Application Support/Claude` on macOS) and from Claude Code. It only fills gaps, never overwrites an existing 3P setting, doesn't follow links inside Desktop's folders, and doesn't copy account sessions, cookies or the keyring. This sync is separate from [terminal launch profiles](door-and-launchers.md#filtered-launch-profiles).

| Item | What carries over |
| --- | --- |
| MCP servers | Into local `claude_desktop_config.json`: the usual Desktop's configured connectors (where missing), each MCP server of yours (imported into splice, in `~/.claude.json`, or a registered service) and each [mcp mode](modes-and-extensions.md#an-mcp-mode) that is on for every head and not left out for Desktop. Your servers and the modes go through `desktop-mcp` by name, with no URL, header, command or key written. splice keeps those entries current, takes them out when the server is gone, and never changes an entry you wrote yourself. To keep a server out of Desktop, name it in [`[desktop] mcp_exclude`](configuration-reference.md#mcp-servers-kept-out-of-desktop). `splice desktop` and `splice doctor` list the servers Desktop has and say when it must be reopened to load a change. A server of yours with a mode's name keeps that name. Switching such a mode updates the file without a daemon restart; quit and reopen Desktop to see the change. See [the stdio bridge](mcp-hub-and-sync.md#claude-desktop-gets-splices-servers-through-a-stdio-bridge). |
| Preferences and extensions | Missing preferences, Cowork user-files location, hardware-acceleration setting and Desktop extensions are copied from the usual profile. Extensions keep executable permissions. Claude Code plugins are not copied; use Desktop's marketplaces to install them. |
| Skills | Your Claude Code skills (`~/.claude/skills/`, including when that folder or a skill in it is a link) and user-created skills from the usual Desktop fill gaps in the 3P profile's existing skills plugins, listed as your own so you can turn them off. Splice doesn't create a skills plugin where there isn't one yet. |
| Chat system instructions | Not a profile-file import. In an Antigravity Chat conversation, splice includes the Chat request's `system` text (which can contain project instructions) in the opening ACP prompt. The Code-tab ACP bridge does not forward Desktop's system prompt. |

## Choosing how Desktop starts Code

In `splice.toml`, set `code_launcher` under `[desktop]`. Existing installations use `"managed"` when the key is absent. This keeps live switching and Gemini available. A launcher choice affects new Code sessions after refreshing the profile and reopening Desktop. It leaves the permission mode and hooks alone.

| Value | New Code sessions |
| --- | --- |
| `"managed"` | Use the Splice launcher, including seatd when installed. |
| `"native"` | Let Desktop run Claude Code directly through the gateway. Live switching, seat groups, custom Code folders and Gemini in the Code tab require the managed launcher. |
| `"auto"` | Prefer native only with a bypass default, no seatd or agy installation, no alternate harness and no custom Code folder or seat group. |

Machine policy takes precedence. Splice keeps the wrapper when it encounters a foreign or unreadable policy. Existing sessions keep their launcher. To return to live switching, choose `"managed"` and run `splice desktop on`.

## Managed Code-tab launcher

Antigravity in the **Code** tab and live model switching need Claude Desktop to start each Code-tab session through splice's launcher, `<state>/desktop-launch`. Desktop does that only when **Claude Code's** managed settings name a `processWrapper`; splice's Desktop configuration already turns the wrapper on (`claudeCodeProcessWrapperEnabled`). The launcher exists once you have run `splice desktop on` or `splice launch claude-desktop`, and it needs `seatd` to switch harnesses. The managed settings need two keys:

```json
{
    "processWrapper": "<state>/desktop-launch",
    "parentSettingsBehavior": "merge"
}
```

| Platform | Claude Code managed settings |
| --- | --- |
| Linux | `/etc/claude-code/managed-settings.json` |
| macOS | `/Library/Application Support/ClaudeCode/managed-settings.json` |
| Windows (wrapper command path) | `C:\Program Files\ClaudeCode\managed-settings.json` |

Each also has a `managed-settings.d/` folder beside it whose `*.json` drop-ins Claude Code merges after the main file, in filename order. This is **Claude Code's** managed file, not the **Claude Desktop** provider configuration under `/etc/claude-desktop`.

splice rewrites the launcher whole each time it lays it, so a line added to it by hand is lost. To give door sessions a Claude Code config folder of their own, in place of a `CLAUDE_CONFIG_DIR` that Desktop inherited, set [`code_config_dir`](configuration-reference.md#the-doors-claude-code-folder) in the `[desktop]` table of `splice.toml`.

### Why `merge` is required

`processWrapper` names splice's launcher for the Code tab's sessions. `parentSettingsBehavior` set to `"merge"` layers the limits in Claude Desktop's own policy under the administrator's, but only from the source that wins: Claude Code takes the key from the highest managed source that sets it, and its default, `"first-wins"`, drops the policy Desktop hands each Code session wherever managed settings exist. While no source sets `"merge"`, Desktop logs a `[custom-3p] configuration warning` at every start and shows "The policy from your inference configuration isn't fully applied on this computer" in every Code session. (Claude Code defaults to `"merge"` only for Desktop's own gateway mode with an interactive sign-in; Desktop on splice uses a key, so the default is `"first-wins"` and the key matters.)

### Install it with `splice desktop wrapper --install`

```bash
splice desktop wrapper --install
```

`--install` merges the two keys into the managed settings and keeps every other key there:

- If the files already give both keys as wanted, it prints `splice: managed settings at <file> already hold both Splice keys.` and exits 0.
- If the main file can be read, it adds or replaces only `processWrapper` and `parentSettingsBehavior`, first copying the old file to `<file>.splice-backup-<yyyyMMdd-HHmmss>` (UTC) beside it.
- If nothing is at the main path, it creates the file with the two keys.
- If the main file can't be read, or a drop-in sets one of the keys to another value, it writes the keys into the drop-in `managed-settings.d/99-splice.json` instead, merging with that file if it is already there. This needs the `managed-settings.d` folder to exist; without it, `--install` prints what to do by hand and exits 1.
- The settings file it writes has mode 0644, so Desktop and Claude Code can read it.
- `99-splice.json` sorts after most drop-ins, but one that sorts later still wins, so run `--check` afterwards.

Where you can write the target yourself it writes it directly. Otherwise, on Linux and macOS it stages the JSON in splice's state folder and runs `sudo sh -c 'mkdir -p … && install -m 0644 …'` (with a `cp -p` backup first when the file exists), so `sudo` may ask for your password; the staged file is deleted afterwards. On Windows it doesn't escalate: it prints the JSON to merge and a PowerShell line to run as administrator, and exits 1.

On success it prints `splice: installed managed settings [drop-in ]at <file> (using sudo|directly).`, the backup path if it made one, and `splice: after a change, quit Claude Desktop entirely and reopen it.`, then exits 0. On failure it prints `splice: failed to install managed settings at <file>: <reason>.` or `splice: automatic managed settings merge requires manual action: <reason>.` followed by the commands to run yourself (`sudoedit` for an existing file, `sudo install -m 0644 …` for a new one), and exits 1.

### Check it

```bash
splice desktop wrapper --check
```

`--check` and `--print` say only what splice read, in the same shape as the `managed settings` row of `splice doctor` and the item `splice upgrade` lists. Each of them starts with what is wanted: both keys with their values.

- **What splice found in the files.** splice reads the main file and each `managed-settings.d/*.json` drop-in beside it, in the order Claude Code merges them: the main file, then each drop-in in filename order, hidden files skipped. For each key it names the last of those files that mentions it, which may be a drop-in, and what that file holds: the string (quoted), or "a value that is not text" (an object, a list, a number, `true` or `null`, whose contents are never printed). A `null` there is reported as a value that is not text, and Claude Code takes it as the key cleared. Where no file sets a key, it says so. It also says the main file's own state where it did not read it: *could not be read* (no permission anywhere on its path, a folder splice cannot look into, a link to nothing, or not a JSON object; splice then does not say whether the file exists), or *nothing at the path*, only where splice established that nothing at all is there.
- **The places splice could not read**, named on every run in one wording: `remote-settings.json` in Claude Code's config folder (`~/.claude`, or the folder `CLAUDE_CONFIG_DIR` names for the process that runs the command; Desktop may give its Code sessions another one), which splice names and never opens; the macOS policy plists and the Windows `HKLM` and `HKCU` policy values; the `managed-settings.d` folder where splice can't list it; and each drop-in it can't read as a JSON object. Claude Code takes `parentSettingsBehavior` from the highest source that sets it, so a value there may be the one that counts.
- **What Desktop does**, said once and always as the condition: wherever managed settings exist, Desktop warns in every Code session unless the source that wins sets `parentSettingsBehavior` to `"merge"`. splice never reads every source, so it never says what Desktop does as a fact.
- **Whether splice's launcher is laid**, where it is not: a regular, executable file at the path wanted. If it is missing, not executable or not a regular file, the line says to run `splice desktop on`.
- **What to do**, only where a key does not come out as wanted, naming the file to edit: a key held with another value is changed in the file that holds it, drop-in or main file; a key no file holds is added to the main file. Where nothing is at the main path, it says to create the main file holding what it lacks, `processWrapper` for instance beside a drop-in that sets `"merge"`. A file that exists it says to edit in place as an administrator (a copy would reset the file's owner and mode and lose its other keys), and it never prints what a file holds. Where splice names places it could not read, the step is a condition on them: "where none of the places splice did not read sets `parentSettingsBehavior`, make … hold …". After a change, quit Claude Desktop entirely and reopen it. When both keys come out as wanted there is nothing to edit and nothing to reopen: where splice names places it could not read, the step is only "check that none of the places splice did not read sets either key to another value", and where it names none there is no step.

`--check` prints these as lines starting `splice:`: a `wanted:` line, then the file holding each key, then the places splice could not read. It exits 0 when splice's launcher is laid and the files splice read, merged, name it as `processWrapper`, and confirms no more than that: whether `"merge"` comes out of them is on the per-key line, and what the unread places hold is for the administrator to look at. It exits 1 otherwise: no launcher laid, or no file splice read giving a `processWrapper` that names it (absent, not text, another program, or the main file unreadable with no drop-in setting it).

`--print`, which bare `splice desktop wrapper` also runs, prints the same facts as sentences after the wanted keys shown as a file. Where a key isn't as wanted it adds the commands: `sudoedit '<file>'` for each file to edit, or, only where nothing is at the main path and no drop-in was read, the `sudo mkdir -p … && sudo install -m 0644 managed-settings.json …` commands that copy a whole new file into place. It always exits 0. Use one of `--print`, `--check` or `--install` at a time.

All three verbs, the doctor and the upgrade find the launcher in the state folder the daemon uses, `[daemon] state_dir` in `splice.toml` included. `splice doctor` shows the same in its `managed settings` row while Desktop is on splice, and warns where the files splice read, merged, do not give `"merge"` or name a wrapper that is not splice's laid launcher, except where splice read no managed settings file at all, where the row is a note. `splice upgrade` and `splice setup --update` list an item whenever Desktop is in app mode and the files splice read, merged, do not give both keys as wanted, or the launcher is not laid. Where nothing needs setting up, `setup --update` says so only of what splice checked; the doctor it ends on names the places to check.

### Where splice offers to install it

Splice offers the install, never does it silently. The offer is a numbered menu: **Install/merge managed policy now (uses sudo, backs up existing file)**, **Show exact command to run manually later**, or **Skip for now (Claude Desktop will show a policy warning and Code-tab Gemini/live-switch stays off)**. The first runs the same steps as `--install`. With no terminal, splice prints the menu and `To install or merge managed settings later, run: splice desktop wrapper --install`.

| Where | When it offers |
| --- | --- |
| `splice desktop on` | Right after Desktop is enabled, unless both keys are already in place. |
| `splice launch claude-desktop` | Before starting the app, on a terminal only. |
| `splice setup` | After it enables Desktop, or after it installs the Claude (Splice) launcher on a terminal. |
| `splice setup --update` | When it finds the managed settings item described above. |

### Remove the launcher

Run `splice desktop wrapper --uninstall` to remove just the launcher. `splice desktop off` and `splice uninstall` also revert it if the wrapper still points to Splice. They restore the previous wrapper and parent setting recorded at installation, leaving unrelated settings and later administrator changes in place. If installation predated the rollback record, the timestamped backup beside the policy file contains its original values. Quit and reopen Desktop after changing policy.

### Internal entry points

These are run by Desktop or by the launcher, not typed:

| Entry point | Role |
| --- | --- |
| `<state>/desktop-credential` | Runs `splice desktop credential`, which prints the Desktop key to the program that runs it, so the helper file never holds the key. On a terminal it prints no key and exits 1. |
| `<state>/desktop-launch` | The managed `processWrapper`. For a Code-tab launch on this splice's door, it supplies the Desktop key that Desktop strips from the launch, as `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN` or `AWS_BEARER_TOKEN_BEDROCK` as the launch expects. Under the side-by-side app it first unsets that app's `XDG_CONFIG_HOME` and related variables so a Code session doesn't inherit its profile. It then runs `seatd` (via its `seatd-pipe` multi-call link) with splice's harness map to select or switch the harness. If `seatd` is missing, it starts the supplied Claude Code executable unchanged. |
| `<state>/desktop-mcp` | Connects Desktop to the named MCP server, yours or an mcp mode's, through the `desktop-mcp-relay` beside it or `splice mcp stdio <name>`. Created when profile sync needs a bridged server. |
| `splice desktop launch`, `splice desktop acp` | The launcher and the Antigravity bridge on splice's own side; see the [CLI reference](cli-reference.md#accounts-launchers-sharing-and-remote-commands). |
| `desktop-sandbox` | [Bun contributor tool](cli-reference.md#repository-only-desktop-sandbox) under `tools/desktop-sandbox`, not an installed shim or `splice desktop` verb. Runs Desktop and splice in a private test profile, display and state directory, separate from your regular app. |

## Guided setup and recovery

When there is a choice, Desktop offers a numbered menu on a terminal. Type a number, press Enter for the default (the first option), or type `q` or `cancel` to stop; anything else cancels. Without a terminal, splice prints the same options and takes none of them.

| Situation | Options |
| --- | --- |
| `splice desktop on` when the runtime is missing | Install, go without or stop. Retry is offered after a failed download. |
| `splice desktop on`: a managed Desktop configuration blocks gateway mode (including side-by-side) | **Use terminal splice launch claude** (prints that command), **Show blocking path** (prints the managed file's path) |
| `splice desktop on`: no provider is in the door | The command exits without enabling Desktop. For a missing provider, run `splice setup`; for a provider without models, check `splice status`. To use another machine's door instead, run `splice desktop on --door <address>` ([Claude (Splice) on another machine's door](door-and-launchers.md#claude-splice-on-another-machines-door)). |
| `splice launch claude-desktop` when the runtime is missing | Opens directly and says what is off |
| `splice launch claude-desktop`: daemon not running | **Retry starting daemon / inspect doctor**, **Launch terminal claude instead** (prints `splice launch claude`), **Cancel** |
| `splice launch claude-desktop`: Claude Desktop not found | **Retry / inspect doctor**, **Launch terminal claude instead**, **Cancel** |
| `splice setup` if the runtime download fails | **Try again**, **Go on without seatd** or **Stop** |
| `agy` installed but signed out | **Run 'agy acp --login' now & restart daemon**, **Skip for later** |

The interactive installer and setup offer Claude (Splice) gateway mode when Claude Desktop is available and not already managed. Enter accepts the offer without launching the app. No provider yet? The installer offers `splice setup`; a pipe prints the command instead. Declining seatd does not decline Desktop. Run `splice setup --update` in a terminal to revisit a previous no.

## Use Gemini through Antigravity

1. Install Google's `agy` and sign in using its own login (`agy acp --login`). The daemon asks agy for its models when it starts, in the background, and tries again after half a minute and after two more minutes if that fails; a signed-out agy isn't retried, so run `splice restart` after signing in. Reopen Desktop once the Gemini rows appear. Desktop lists them with `claude-antigravity--` IDs and reasoning metadata; agy's own Claude rows are not added.
2. In **Chat**, select a Gemini row. The door sends the turn to a pool of `agy acp` sessions. Chat's system instructions seed the opening prompt, and a local MCP bridge lets agy request Desktop's Chat tools, your MCP servers' among them, and continue when Desktop returns results, images included. agy doesn't start the servers of its own `~/.gemini/config/mcp_config.json` in a chat, so none is there twice and one that only agy has isn't there. If agy no longer offers the model you picked, the turn fails and says so.
3. In the **Code tab**, install `seatd` and the [managed wrapper](#managed-code-tab-launcher), then select a Gemini row. `seatd` starts `agy` **instead of** Claude Code and translates Desktop's session protocol for streaming replies, tool cards, permission prompts, Stop and local history. If Desktop sends the turn through the gateway instead, Splice uses the same ACP path as Chat.

`splice setup`, `splice setup --update` and `splice desktop on` check Antigravity's readiness when `agy` is on your `PATH`. The check prints `Checking agy readiness for Claude Desktop (<path>):` and one `ok:` or `!` line each for `seatd`, the managed `processWrapper` and `"merge"` keys, the Gemini shim at `~/.local/lib/splice/gemini/claude` (laid again if missing or stale), and agy's sign-in. A signed-out agy gets the sign-in menu above; when its state can't be checked, the line says to run `agy acp --login` if Gemini models don't appear. `splice doctor` reports `agy` and **antigravity shim** rows.

### What a Gemini row shows in the picker

A Gemini row has the name agy gives the model (for example **Gemini 4 Neon**), a description, and a reasoning selector with the levels agy lists for the model (low to xhigh, for instance), or low to high when agy lists none (the selector follows [`behavesAs` and `maxEffort`](#the-model-catalog-and-reasoning-picker) like any other non-Claude model). Every Gemini row has the context window agy reports for the account. Its ID is `claude-antigravity--<model>`, and the Gemini rows follow the provider's [serving mode](#which-models-desktop-lists). By default that is one model per family: the Neon, Carbon, Argon and Hydrogen tiers, the orchestrators and Flash are families of their own and all show, but if agy lists two versions of one family, only the newer shows until you switch Antigravity to **All** on the Gateway page.

The description comes from the first of these that has text:

1. What agy sends. That is the `description` of the model's entry in agy's model options, or else the `description` of its entry (or of one of its reasoning-level variants, such as `gemini-4-neon-high`) in agy's list of available models.
2. Splice's built-in text for the model, below. It is written by splice, not Google, and only fills in what agy leaves out.
3. For a model with neither, a line built from what splice knows: `Antigravity model with 1M context window and adjustable reasoning effort.` The window part reads `1M context window` from 1,000,000 tokens up and `<N>K context window` from 1,000 up, and is left out below that; the effort part appears when the model has reasoning levels. With neither part the line is `Antigravity model.`

| Model ID | Built-in description |
| --- | --- |
| `gemini-4-neon` | Flagship Gemini 4 model for complex coding, reasoning, and long-horizon agent work. |
| `gemini-4-carbon` | Balanced Gemini 4 model for everyday software engineering, analysis, and agent tasks. |
| `gemini-4-argon` | Fast, capable Gemini 4 model for interactive coding and reasoning workflows. |
| `gemini-4-hydrogen` | High-throughput Gemini 4 model with adjustable reasoning effort for rapid iteration. |
| `gemini-pro-orchestrator-neon` | Multi-step orchestrator backed by Gemini 4 Neon for autonomous planning. |
| `gemini-pro-orchestrator` | Multi-step orchestrator backed by Gemini 4 Carbon for structured agent workflows. |
| `gemini-pro-orchestrator-argon` | Multi-step orchestrator backed by Gemini 4 Argon for fast multi-step workflows. |
| `gemini-3.8-flash` | Fast, low-latency Gemini 3.8 Flash model for quick edits and routine tasks. |
| `gpt-oss-120b-medium` | Open-weight 120B model served through Antigravity for general coding and reasoning. |

Which of these rows exist depends on what agy offers your account. Splice doesn't add a model agy doesn't list, and it leaves out agy's own Claude models.

In the Code tab, the live picker can switch a running session between Claude Code, Gemini and Codex CLI (if selected in **Desktop harnesses**) under the same session ID. Switching between Gemini models stays in the Gemini bridge. The conversation carries over, but the handoff is lossy: visible conversation and tool-call details such as names and inputs can carry over, not Claude's reasoning or tool results. Switching back resumes the Claude-format transcript, including Gemini's turns.

- When agy delegates, Desktop shows a **Task** card and a subagent pane. A pane left open when a turn is canceled or agy exits is marked stopped.
- While a command runs in the background, Gemini's reply arrives whole instead of word by word, and a model or effort change is refused until the command ends.
- Autocomplete lists Claude Code skills and slash commands, not agy's own commands, from the user configuration and the project's `.claude` and `.agents` folders. If a project link points outside the checkout, the menu shows where it leads. For a refused link, typing `/name args` sends only the name, arguments and a notice, not the file or its path. Personal skill links and links inside the checkout still expand. See [local skills](../specs/desktop-antigravity.md#local-skills-nov-24-2026).
- ACP sessions can receive Desktop-supplied MCP tools, splice's registry entries, and Claude Code's file-declared servers. A server that agy's own `mcp_config.json` also names runs once, as agy's; `seatd` does the same. In `splice desktop acp`, one your project declares under such a name is the project's and stays beside agy's. Splice's own bridge (`splice desktop acp`) starts a project's `.mcp.json` servers by Claude Code's approval rules: the ones you approved, or all of them with `enableAllProjectMcpServers`, and the project's own `.claude` settings count only once you have trusted the folder in Claude Code. A server you turned off for the folder in `/mcp` stays off. If agy doesn't offer the model such a session starts on, the first turn says which model answers instead. In these sessions `/login` opens the splice console's **Accounts** page before the prompt reaches agy. The bridge writes a session record and transcript in Claude Code's format. A Gemini session can receive `splice peer` messages even without a running `seatd` daemon.

**Google's terms govern this path:** the Code-tab bridge runs Google's unmodified binary and leaves Google sign-in and credentials to agy; splice's own ACP requests to agy name themselves `splice` in `clientInfo`. These subscription-backed Gemini rows belong to Claude Desktop: splice doesn't make them available in the terminal, LAN or team pickers. Desktop project Chat and Code can also send requests through the gateway using Desktop's key. Splice passes these turns to agy over ACP, even when Desktop sends Claude Code headers or tools. The managed Code launcher still runs agy directly for native model switching.

### Choose a Desktop harness

The console's **Settings → Desktop harnesses** shows which program handles each family; **Accounts** shows it beside the provider, with a **Desktop harnesses** link. There are two families with a choice:

| Family (ID) | Harnesses | Default | What the choice does |
| --- | --- | --- | --- |
| **GPT models** (`openai`) | **Claude Code (Splice)** (`claude-code`), **Codex CLI** (`codex`) | Claude Code (Splice) | Claude Code through splice runs a ChatGPT or OpenAI model on the GPT model. Choose **Codex CLI** to run GPT on Codex in a Code tab using the managed wrapper and `seatd`. With `seatd` 0.3.0 that also takes a running `seatd` daemon with Codex turned on in its profile ([Moving to seatd 0.3.0](getting-started.md#moving-to-seatd-030)); otherwise GPT stays on Claude Code. The launcher reads this at each session. This family can't be switched off. |
| **Antigravity** (`antigravity`) | **Antigravity** (`antigravity`) | On | Off leaves Antigravity out of Desktop and the daemon never runs agy. Its models appear only when agy is available and signed in. |

Every other provider runs on Claude Code through splice. To leave Antigravity out so the daemon doesn't start agy, turn it off in **Desktop harnesses**, or add this to `splice.toml`:

```toml
[daemon]
antigravity = false
```

The console's Antigravity choice overrides TOML until you reset it; each row says whether its value is **Set here**, **From splice.toml** or **Default**. Restart splice after either change, then reopen Desktop: until you do, the console's caption reads **Restart splice to apply** and a saved row says **Saved · restart splice**. A GPT harness change needs no restart.

The routes, behind the management key, are `GET /api/desktop/harnesses` and `PATCH /api/desktop/harnesses`. A `PATCH` body names families, each `{"harness": "<id>", "enabled": true|false}` (either part) or `null` to reset:

```bash
curl -fsS -X PATCH -H "Authorization: Bearer $(cat ~/.splice/state/mgmt-key)" \
  -H "Content-Type: application/json" \
  -d '{"openai": {"harness": "codex"}, "antigravity": {"enabled": false}}' \
  http://127.0.0.1:3096/api/desktop/harnesses
```

An unknown family, harness or field, or `enabled` on `openai`, refuses the whole body with 400 and a `families` map of reasons; an unreadable map file answers 409, and 503 means the door isn't up yet. A successful answer is the map as the console draws it, with `families`, `switches`, `restart_required`, `overrides_error`, `ignored` and `file`.

The prefix-by-prefix routing map is kept in `~/.splice/state/desktop-harnesses.json` by default, written at each daemon start and after each change, so the launcher reads one file for every decision without the management key:

```json
{
  "version": 1,
  "default_harness": "claude-code",
  "harnesses": [{ "id": "codex", "name": "Codex CLI", "description": "..." }],
  "families": [{ "family": "antigravity", "harness": "antigravity", "enabled": true, "set_by": "default" }],
  "switches": [{ "prefix": "claude-antigravity--", "provider": "antigravity", "family": "antigravity", "harness": "antigravity", "enabled": true }]
}
```

A launcher matches a session's model on the longest `prefix` and runs it on `harness` while `enabled`; a model no prefix matches runs on `default_harness`.

The shared harness catalog includes Claude Code, Codex and Antigravity. To list another **local** ACP program, declare it in `splice.toml` (not through the console), replacing the path with your installed executable:

```toml
[harnesses.local-agent]
name = "Local ACP agent"
description = "Local session runner"
protocol = "acp"
argv = ["/path/to/agent", "--acp"]
```

`name` is required, `description` is optional, `protocol` must be `acp`, and `argv` must start with an absolute executable path. The ID must start with a lowercase letter and use only lowercase letters, digits or hyphens, and cannot replace a shipped ID. The daemon validates the table at startup and leaves that harness off on a finding. The version-1 Desktop map publishes only the ID, name and description for this entry. Declaring it doesn't route any models to it or add a console routing choice; an optional `peer` table makes it a [harness peer](peers-and-harnesses.md#harness-peers).

## Related pages

- [The Door, Launchers & Terminal Profiles](door-and-launchers.md)
- [Providers and accounts](providers-and-accounts.md)
- [MCP hub and sync](mcp-hub-and-sync.md)
- [Peers and harnesses](peers-and-harnesses.md)
- [Configuration reference: Desktop Code tab windows](configuration-reference.md#desktop-code-tab-windows)
- [Web console, sessions and usage](console-and-sessions.md)
- [CLI and control plane API reference](cli-reference.md#accounts-launchers-sharing-and-remote-commands)
- [Disk and privacy](disk-and-privacy.md#what-splice-keeps-on-your-disk)
- [Upgrading to 0.7.0](upgrading-to-0.7.0.md#claude-desktop-on-splice-full-third-party-mode)
