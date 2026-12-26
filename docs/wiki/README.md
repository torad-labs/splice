[README](../../README.md) · [Wiki Home](README.md)

# Splice Wiki

splice is one local gateway between Claude Code (and Claude Desktop) and the models and subscriptions you already use. These pages hold everything the project README points to: how to install and upgrade, how each part works, and every key, command, route and file. Pick the reading path that fits you, look your task up in the table, or read the directory of pages.

This wiki describes splice 0.8.0.

## Reading paths

Each path lists pages in the order that makes sense for that reader. Every page stands on its own, so you can stop when you have what you need.

### New to splice

1. [Getting started](getting-started.md): requirements, the installer and how to verify it, `splice setup`, the required `seatd` runtime, your first launch.
2. [Providers and accounts](providers-and-accounts.md): sign in to a subscription, add an API key, or point at a local model.
3. [Door and launchers](door-and-launchers.md): how `claude` reaches the gateway, the one model list, running splice beside your usual `claude`.
4. [Console and sessions](console-and-sessions.md): the web console, usage, budgets.
5. [Architecture and troubleshooting](architecture-and-troubleshooting.md#troubleshooting): `splice doctor` and what to do when something fails.

### Upgrading from 0.7.3

[Upgrading to v0.8.0 and back](upgrading-to-0.8.0.md): health checks, optional seatd and rollback.

### Upgrading from 0.6.x

1. [Upgrading to v0.7.0](upgrading-to-0.7.0.md#whats-new-in-070): what is new, what changed, the upgrade steps, the configuration warnings, rollback.
2. [Door and launchers](door-and-launchers.md#clear-old-commands): clear the old per-provider commands in favour of one `claude` on the door.
3. [Claude Desktop](claude-desktop.md): the managed wrapper and the Desktop policy that 0.7.0 sets up.
4. [Configuration reference](configuration-reference.md): where a key moved and what its default is now.

### Claude Desktop user

1. [Claude Desktop](claude-desktop.md): put Desktop on splice or run a separate app beside your own, the model picker, the managed Code-tab wrapper, Desktop policy, Gemini through Antigravity.
2. [MCP hub and sync](mcp-hub-and-sync.md): give Desktop the same MCP servers your terminal sessions use.
3. [Modes and extensions](modes-and-extensions.md#modes-that-ship): the mods that are on for Desktop sessions, such as `visual`.
4. [Peers and harnesses](peers-and-harnesses.md): sessions that find and message each other.

### Team server operator

1. [Team server mode](team-server-mode.md#configure-a-server): configure the server, give each person a key, sign in through your identity provider, restart without cutting a turn, run several model servers behind one provider and change their addresses while the server runs.
2. [Configuration reference](configuration-reference.md#server-mode): every `[server]` key.
3. [Interpretability and observability](interpretability-and-observability.md): metrics, telemetry export, the audit trail of a request.
4. [Disk and privacy](disk-and-privacy.md): what the server stores, file modes, what never leaves the machine.
5. [CLI reference](cli-reference.md#team-server-administration): the `splice server` commands.

### Mod author

1. [Modes and extensions](modes-and-extensions.md): which kind of extension to write, the hook moments, MCP Apps, routes a mod can serve.
2. [Configuration reference](configuration-reference.md#modes-and-capabilities): `[modes.<name>]`, `[capabilities.<name>]` and how a mod is switched on.
3. [CLI reference](cli-reference.md#mod-commands): the `splice mod` commands.
4. [Disk and privacy](disk-and-privacy.md#mods): where a mod's files live and what a mod can reach.

### Agent and automation user

1. [Peers and harnesses](peers-and-harnesses.md#which-channel-to-use): which channel to use for agent-to-agent messages, named peers, starting and controlling sessions from a script, the bundled skills.
2. [CLI reference](cli-reference.md#command-index): every command, its exit codes and its JSON output.
3. [Providers and accounts](providers-and-accounts.md#live-account-availability): check which accounts can serve before you launch.
4. [Interpretability and observability](interpretability-and-observability.md): read what a session did after the fact.

## Find what you need

| I want to… | Go to |
| --- | --- |
| Install splice and run my first session | [Getting started](getting-started.md) |
| Move from 0.6.4 to 0.7.0, or roll back | [Upgrading to v0.7.0](upgrading-to-0.7.0.md) |
| Sign in to ChatGPT, Grok, Kimi or Muse, or add an API key | [Providers and accounts](providers-and-accounts.md#signing-in) |
| Use more than one account on a provider | [Providers and accounts](providers-and-accounts.md#account-pools) |
| Run a local model (Ollama, LM Studio, vLLM) | [Providers and accounts](providers-and-accounts.md#local-models) |
| Run splice beside my usual `claude` | [Door and launchers](door-and-launchers.md#run-claude-code-beside-your-usual-launch) |
| Clear the old commands | [Door and launchers](door-and-launchers.md#clear-old-commands) |
| Put Claude Desktop on splice | [Claude Desktop](claude-desktop.md) |
| See usage, set a daily budget, compare models | [Console and sessions](console-and-sessions.md) |
| Choose which of a provider's models are listed | [Door and launchers](door-and-launchers.md#which-models-a-provider-lists-latest-all-none) |
| Share my MCP servers across sessions and harnesses | [MCP hub and sync](mcp-hub-and-sync.md) |
| Have two models review each other's work | [Peers and harnesses](peers-and-harnesses.md) |
| Start, read or stop a session from a script | [Peers and harnesses](peers-and-harnesses.md#sessions-as-seats-splice-session-and-splice-launch) |
| Check which accounts can serve before a launch | [Providers and accounts](providers-and-accounts.md#live-account-availability) |
| Pick the right channel for agent-to-agent messages | [Peers and harnesses](peers-and-harnesses.md#which-channel-to-use) |
| Change what Claude Desktop is allowed to do | [Claude Desktop](claude-desktop.md#desktop-policy-in-the-console) |
| Restart a team server without cutting a turn | [Team server mode](team-server-mode.md#restarting-without-cutting-turns) |
| Use one machine's door from another | [Door and launchers](door-and-launchers.md#use-one-machines-door-from-another) |
| Serve a team from one machine | [Team server mode](team-server-mode.md) |
| Set a team server up from the console | [Team server mode](team-server-mode.md#set-up-a-server-from-the-console) |
| Add a mod, a door hook or a pre-turn capability | [Modes and extensions](modes-and-extensions.md) |
| Give a session a summary of its folder before the first turn | [Modes and extensions](modes-and-extensions.md#gather) |
| See a model's reasoning, or the exact request splice sent | [Interpretability and observability](interpretability-and-observability.md) |
| Export metrics or telemetry | [Interpretability and observability](interpretability-and-observability.md#otlp-telemetry) |
| Look up a `splice.toml` key or environment variable | [Configuration reference](configuration-reference.md) |
| Look up a command or HTTP route | [CLI reference](cli-reference.md) |
| Know what splice stores and where my credentials live | [Disk and privacy](disk-and-privacy.md) |
| Fix something that is not working | [Interpretability and observability](interpretability-and-observability.md#troubleshooting-playbooks) |

## Architecture at a glance

One daemon, `spliced`, runs on your machine. Every client reaches it on loopback, and it speaks each provider's own wire format outward. Nothing listens beyond loopback until you turn on a LAN door or a team server.

```mermaid
flowchart LR
    subgraph clients["clients"]
        CC["Claude Code<br/>claude · splice launch claude"]
        CD["Claude Desktop<br/>Chat · Cowork · Code tab"]
        OH["other harnesses<br/>Codex · Antigravity"]
        TM["a teammate's laptop<br/>or another machine"]
        CLI["the splice command"]
    end
    subgraph machine["your machine"]
        subgraph D["spliced: one JVM daemon"]
            DOOR["the door<br/>one model list"]
            CP["control plane<br/>CLI · web console"]
            EXT["mods, modes and hooks"]
            NET["LAN door · team server<br/>(off until you turn them on)"]
        end
        HUB["MCP hub<br/>shared MCP servers"]
        PEER["peer messaging<br/>sessions find each other"]
        SEAT["seatd<br/>seats for launched sessions"]
    end
    subgraph backends["backends"]
        SUB["subscriptions<br/>ChatGPT · Grok · Kimi · Muse · Claude"]
        API["API keys<br/>OpenRouter · DeepSeek · your own"]
        LOCAL["local runtimes<br/>Ollama · LM Studio · vLLM"]
    end
    CC -- "Anthropic Messages API" --> DOOR
    CD --> DOOR
    TM --> NET
    NET --> DOOR
    DOOR --- EXT
    DOOR -- "provider wire dialect" --> SUB
    DOOR --> API
    DOOR --> LOCAL
    CC -.-> HUB
    CD -.-> HUB
    OH -.-> HUB
    CC -.-> PEER
    OH -.-> PEER
    CLI --> CP
    CLI -. "launch · session" .-> SEAT
```

| Part | What it does | Page |
| --- | --- | --- |
| The door | Serves Anthropic's Messages API and one model list; the model id on each turn selects the provider | [Door and launchers](door-and-launchers.md) |
| Providers and accounts | Translate each turn into the provider's dialect, pick an account, hold one that hit a limit | [Providers and accounts](providers-and-accounts.md) |
| Control plane | The loopback API behind the `splice` command and the web console | [CLI reference](cli-reference.md#http-api), [Console and sessions](console-and-sessions.md) |
| Mods, modes and hooks | Tools, pages and request-lifecycle hooks that splice answers itself | [Modes and extensions](modes-and-extensions.md) |
| MCP hub | One copy of each stdio MCP server for every session, kept alive across daemon restarts | [MCP hub and sync](mcp-hub-and-sync.md) |
| Peer messaging and seatd | Sessions discover and message each other; launched sessions run in seats you can read and stop | [Peers and harnesses](peers-and-harnesses.md) |
| LAN door and team server | The same door for your other machines, or for a team with a key per person | [Door and launchers](door-and-launchers.md#use-one-machines-door-from-another), [Team server mode](team-server-mode.md) |
| Records | Usage, traces, performance records, optional wire capture, metrics and telemetry | [Interpretability and observability](interpretability-and-observability.md), [Disk and privacy](disk-and-privacy.md) |

[Architecture and troubleshooting](architecture-and-troubleshooting.md) follows a turn step by step and explains how long sessions survive restarts and compaction.

## All pages

| Page | What it covers |
| --- | --- |
| [Getting started](getting-started.md) | Requirements, the installer and Java runtime, verification, guided setup, seatd, first launch, uninstall |
| [Upgrading to v0.7.0](upgrading-to-0.7.0.md) | What 0.7.0 changes, the upgrade steps from 0.6.4, configuration warnings, rollback, compatibility contracts |
| [Providers and accounts](providers-and-accounts.md) | Provider support, custom and local providers, sign-in, credential locations, account pools, live availability, how a turn is shaped |
| [Door and launchers](door-and-launchers.md) | `claude` on splice's door, one model list and which models each provider lists, side-by-side launchers and profiles, retiring heads, remote doors, the launch shim |
| [Claude Desktop](claude-desktop.md) | Desktop on splice, the model catalog and reasoning picker, Desktop policy, the managed Code-tab wrapper, harnesses, Antigravity |
| [Console and sessions](console-and-sessions.md) | Every page of the web console (Sessions, Accounts, Teams, Providers, Gateway, Activity, Server, Settings), projects and model comparison, plan usage, daily budgets, prices, the splice manager |
| [MCP hub and sync](mcp-hub-and-sync.md) | Shared MCP hosting, the hub, MCP servers in Settings, import, sync to other harnesses, pruning |
| [Peers and harnesses](peers-and-harnesses.md) | Messaging channels, named peers, session launch and control, teams, Codex peers, the harness catalog, bundled skills, LAN sharing |
| [Team server mode](team-server-mode.md) | Server configuration by hand or from the console, keys per person, identity-provider sign-in, the team door, restarts that cut nothing, upstream pools, forward auth, audit, metrics, cost meters |
| [Modes and extensions](modes-and-extensions.md) | Mods and modes, hook moments, MCP Apps, the mods that ship (including `gather`), request-lifecycle-only modes, capabilities, code mode for ChatGPT |
| [Interpretability and observability](interpretability-and-observability.md) | Reasoning display and replay, honest errors, wire capture, traces, performance records, metrics, telemetry, doctor, troubleshooting playbooks |
| [Configuration reference](configuration-reference.md) | Every `splice.toml` table and key, precedence, live reloads, `check-config`, environment variables |
| [CLI reference](cli-reference.md) | Every `splice` command with flags, exit codes and JSON output, the installed launchers, the installer, every HTTP route |
| [Disk and privacy](disk-and-privacy.md) | Every file splice writes, credentials and file modes, threat boundaries, opt-in capture, retention, clean uninstall |
| [Architecture and troubleshooting](architecture-and-troubleshooting.md) | How it works, long-session reliability, backends, reasoning, layout, trade-offs, doctor and common problems |

## Glossary

Terms the pages use, each with the page that explains it.

| Term | Meaning |
| --- | --- |
| **Account pool** | Several logins on one provider. splice picks one for each session and moves to the next when one hits a limit. [Providers and accounts](providers-and-accounts.md#account-pools) |
| **agy** | The Antigravity command-line client. splice uses it to bring Gemini models into Claude Desktop and treats it as a harness for MCP sync and peers. [Claude Desktop](claude-desktop.md#use-gemini-through-antigravity) |
| **Availability** | Whether each login can serve a turn right now, as `splice accounts` and `GET /api/accounts/availability` report it. [Providers and accounts](providers-and-accounts.md#live-account-availability) |
| **Capability** | A `[capabilities.<name>]` worker that splice runs for a session before its first turn goes upstream, such as a policy check or a helper that gathers context. [Modes and extensions](modes-and-extensions.md#capabilities) |
| **Code mode** | A way for ChatGPT models to run several tool calls from one script. [Modes and extensions](modes-and-extensions.md#code-mode-for-chatgpt) |
| **Compaction** | Claude Code's summary of a long conversation. splice runs it on the session's own model and effort and can resume an interrupted one. [Providers and accounts](providers-and-accounts.md#prompt-cache-and-compaction) |
| **Console** | The web interface on the control port: Sessions, Accounts, Teams, Providers, Gateway, Activity, Server and Settings. [Console and sessions](console-and-sessions.md) |
| **Control plane** | The loopback API on port 3096 (`/api/...`) that the `splice` command and the console use. It needs a key for everything except `/health`. [CLI reference](cli-reference.md#http-api) |
| **Daemon (`spliced`)** | The one JVM process that is splice. It is started as `splice daemon`, usually by the launch shim or a service unit. [Architecture and troubleshooting](architecture-and-troubleshooting.md#how-it-works) |
| **Desktop policy (Claude Code Desktop Policy)** | The settings splice publishes to Claude Desktop's third-party configuration, edited under Settings → Claude Code Desktop Policy in the console. Desktop reads them only at launch. [Claude Desktop](claude-desktop.md#desktop-policy-in-the-console) |
| **Dialect** | A provider's wire format: OpenAI Responses, OpenAI chat completions or Anthropic Messages. [Architecture and troubleshooting](architecture-and-troubleshooting.md#backends-and-protocols) |
| **Door** | The gateway at `/door` on the control port: one listener and one model list for every provider. [Door and launchers](door-and-launchers.md#how-the-door-works) |
| **Effort** | The reasoning level a turn asks for. It is part of the prompt-cache key, so splice never varies it by turn type. [Providers and accounts](providers-and-accounts.md#reasoning-effort) |
| **`gather`** | A built-in mode with hooks and no tools. Before a session's first turn it scans the working folder, with no model call, and adds a short summary to the first message. Off by default. [Modes and extensions](modes-and-extensions.md#gather) |
| **Harness** | An agent client other than Claude Code, such as Codex or Antigravity, that splice can sync MCP servers to and exchange peer messages with. [Peers and harnesses](peers-and-harnesses.md#the-harness-catalog) |
| **Old command** | What an earlier release linked for one provider (`claudex`, `claude-grok`): one command, one loopback port and one Claude Code folder. No longer supported; `claude` on the door replaces it. [Door and launchers](door-and-launchers.md#clear-old-commands) |
| **Hold** | A mark that a login, or one model on it, cannot serve until a stated time. Holds are what move a session to another login. [Providers and accounts](providers-and-accounts.md#rate-limit-holds) |
| **Hook** | A handler a mode declares for one of six moments in a request's life: `session_start`, `request`, `before_tool_call`, `after_tool_call`, `response`, `on_stop`. [Modes and extensions](modes-and-extensions.md#door-hooks) |
| **LAN door** | The door served to your own network by `splice share on`, for your other machines. [Door and launchers](door-and-launchers.md#use-one-machines-door-from-another) |
| **Launch profile** | A `[launch.profiles.<name>]` table that filters which models and providers a launch sees. [Door and launchers](door-and-launchers.md#filtered-launch-profiles) |
| **Launch shim** | `splice-launch`, the script every installed command links to. It starts the daemon when needed and then runs the real Claude Code against it. [Door and launchers](door-and-launchers.md#what-the-launcher-does) |
| **Managed wrapper** | The `processWrapper` entry in Claude Code's managed settings that lets splice start each Desktop Code-tab session. It needs `parentSettingsBehavior` set to `merge` beside it. [Claude Desktop](claude-desktop.md#managed-code-tab-launcher) |
| **MCP App** | A page (a `ui://` resource) that an mcp mode serves and that a client such as Claude Desktop draws in the conversation. [Modes and extensions](modes-and-extensions.md#mcp-app-pages-ui) |
| **MCP hub** | The processes that host one copy of each stdio MCP server for every session and keep connections alive across daemon restarts. [MCP hub and sync](mcp-hub-and-sync.md#the-hub-front-and-holders) |
| **Mod** | A folder of TypeScript that `splice mod install` runs in its own Bun process to observe sessions and turns and to add tools, views and Sessions rows. [Modes and extensions](modes-and-extensions.md#typescript-mods) |
| **Mode** | Kotlin code inside the daemon that gives sessions tools, pages, routes or hooks. The console lists modes as **Splice Mods**. Some ship in the jar; others load from a JAR named in `[[mods.jar]]`. [Modes and extensions](modes-and-extensions.md#what-is-what) |
| **Peer** | A session, a named program or a Codex thread that other sessions can list and message. [Peers and harnesses](peers-and-harnesses.md#peer-identity-and-addressing) |
| **Performance record** | One JSON line per turn with its timings, tokens and outcome. [Interpretability and observability](interpretability-and-observability.md#performance-records) |
| **Provider** | A `[providers.<name>]` table: a base URL, a dialect and a way to authenticate. [Providers and accounts](providers-and-accounts.md#provider-kinds-and-how-each-authenticates) |
| **Remote** | Another machine's door that this machine launches against, added with `splice remote add`. [Door and launchers](door-and-launchers.md#use-one-machines-door-from-another) |
| **Seat, `seatd`** | `seatd` is the required runtime that runs a session in a seat: a terminal you can read, message and stop. `splice session`, seat launches and Claude Desktop's gateway mode use it. [Getting started](getting-started.md#the-seatd-runtime) |
| **Selector** | A model id that names its provider, `claude-<provider>--<model id>`. A trailing window hint such as `[1m]` is for the client and is stripped before the request leaves. [Door and launchers](door-and-launchers.md#model-ids-suffixes-and-the-context-window) |
| **Serving mode** | Which of a provider's models the gateway lists: `latest` (the default: the newest of each family plus the ones you configured), `all`, or `none`, with single models switched on or off. A model left out still runs when named. Set on the console's Gateway page. [Door and launchers](door-and-launchers.md#which-models-a-provider-lists-latest-all-none) |
| **Standing prompt** | Text splice adds to the system prompt for a provider, for a project, or for one provider within a project. [Configuration reference](configuration-reference.md#standing-system-prompts) |
| **Team server** | A keyed listener that serves the door to other people, with a key per person, budgets and an audit log. [Team server mode](team-server-mode.md) |
| **Tier alias** | Claude Code's `opus`, `sonnet`, `haiku` and `fable` names, which a provider maps to its own models with `model_slots`. [Door and launchers](door-and-launchers.md#one-model-list-and-tier-aliases) |
| **Trace** | The per-turn record of what splice received, sent and returned, read with `splice trace` or the console's Activity page. [Interpretability and observability](interpretability-and-observability.md#traces-and-transcripts) |
| **Wire capture** | An opt-in, in-memory copy of the last upstream request bodies, exactly as each round posted them, read with `splice wire`. [Interpretability and observability](interpretability-and-observability.md#wire-capture) |


## Specifications and observability

The wiki explains how to use splice. The design specifications and operator references it draws on live beside it:

- [Server mode](../specs/server-mode.md), [LAN share](../specs/lan-share.md) and [door networking](../specs/door-network.md)
- [Claude Desktop, full mode](../specs/desktop-full.md), [the Desktop door](../specs/desktop-door.md) and [Antigravity in Desktop](../specs/desktop-antigravity.md)
- [Custom providers](../specs/custom-provider.md), [modular backends](../specs/modular-backends.md) and [the default door](../specs/door-default.md)
- [The MCP hub](../specs/mcp-hub.md), [peer messaging](../specs/peer-messaging.md) and [the harness catalog](../specs/harness.md)
- [The web console](../specs/web-console.md) and [telemetry](../specs/telemetry.md)
- [Observability overview](../observability/README.md), [exporters](../observability/exporters.md), [the measurement contract](../observability/measurement-contract.md), [objectives](../observability/objectives.md) and [troubleshooting with telemetry](../observability/troubleshooting.md)

## Related pages

- [Project README](../../README.md)
- [Getting started](getting-started.md)
- [Upgrading to v0.7.0](upgrading-to-0.7.0.md)
- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
- [Interpretability and observability](interpretability-and-observability.md)
- [CHANGELOG](../../CHANGELOG.md)
