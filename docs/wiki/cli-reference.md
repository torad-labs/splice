[README](../../README.md) · [Wiki Home](README.md)

# CLI & Control Plane API Reference

Use `splice` to connect providers, launch clients, inspect sessions, and operate the daemon. Use the HTTP reference to find the right listener, path, and credential for a script or integration.

[Command index](#command-index) · [Setup and lifecycle](#setup-configuration-and-lifecycle) · [Accounts and launchers](#accounts-launchers-and-remote-commands) · [Diagnostics](#status-diagnostics-and-console-controls) · [Peers](#peer-messaging) · [HTTP API](#http-api) · [Listeners and ports](#listeners-and-credentials)

## Command index

Every verb the parser accepts, grouped by what you are doing. `splice <verb> --help` prints that verb's usage line.

| Family | Commands | Section |
|---|---|---|
| Start and help | `splice`, `splice help`, `splice -h`, `splice daemon`, `splice start`, `splice target --json`, `splice <verb> --help` | [Dispatch and help](#dispatch-and-help) |
| Guided setup and seatd | `setup`, `setup --update`, `install-seatd` | [Setup and seatd install](#setup-and-seatd-install) |
| Install and lifecycle | `version`, `shim-version`, `init`, `install`, `uninstall`, `check-config [--fix]`, `check-code-mode`, `listeners`, `capabilities`, `restart`, `upgrade` (`--to`, `--rollback`, `--check`, `--auto`, `--aftercare`) | [Setup, configuration and lifecycle](#setup-configuration-and-lifecycle) |
| Providers and models | `add`, `add provider`, `models` | [Providers and models](#providers-and-models) |
| Sign-in and keys | `login`, `logout`, `key set\|list\|unset`, `rotate-key` | [Sign-in and provider keys](#sign-in-and-provider-keys) |
| Live availability | `accounts [--available] [--json]` | [`splice accounts`](#splice-accounts) |
| Launch Claude Code | `launch claude` and its seat flags, `--fail-if-exhausted` | [`splice launch claude`](#splice-launch-claude) |
| Launch Claude Desktop | `launch claude-desktop` | [Side-by-side Desktop](#side-by-side-desktop-splice-launch-claude-desktop) |
| Seats | `session list\|read\|screen\|stop\|resume` | [`splice session`](#splice-session) |
| Claude Desktop | `desktop [--json]`, `desktop on\|off\|rotate-key\|credential\|launch\|acp\|wrapper`, the managed-policy offer | [Claude Desktop](#claude-desktop-splice-desktop) |
| Other coding harnesses | `harness [--json]`, `harness <name>` | [Coding harnesses](#coding-harnesses-splice-harness) |
| The `claude` command | `claude`, `claude door\|head\|retire\|restore\|check` | [The `claude` lane](#the-claude-lane-splice-claude) |
| Remote doors and commands | `remote [list]\|add\|refresh\|set\|remove` | [Remote commands](#remote-commands) |
| Another machine's gateway | `join [<address> --key-stdin [--as <name>]\|--leave <name>]` | [Join another machine's gateway](#join-another-machines-gateway) |
| Status and diagnostics | `status`, `doctor`, `logs`, `sessions [--json]`, `sessions relaunch`, `usage --json`, `fallback`, `limit-reset`, `feed`, `wire`, `trace`, `console`, `record-launch` | [Status, diagnostics, and console controls](#status-diagnostics-and-console-controls) |
| Performance | `perf` and its summaries, exports and profile captures | [Performance and profiling](#performance-and-profiling) |
| Peers | `peer register\|attach\|list\|prune\|revoke\|rotate\|webhook\|limit\|send\|inbox\|status\|codex\|mcp`, peer hooks, `peer-host` | [Peer messaging](#peer-messaging) |
| Team server | `server key\|person\|team\|usage\|budget\|audit\|backup`, `login <server>`, `logout <server>` | [Team-server administration](#team-server-administration) |
| Mods | `mod install\|list\|enable\|disable\|remove` | [Mod commands](#mod-commands) |
| Plugin | `plugin install\|uninstall\|status\|show` | [Plugin commands](#plugin-commands) |
| MCP | `mcp status\|import\|sync\|stdio\|install NAME`, `splice-mcp-front`, `splice-mcp-holder` | [MCP commands](#mcp-commands) |
| Launchers and internal entry points | `splice-launch`, installed command links, Desktop shims, `codemode-probes.jar` | [Installed launchers and internal process entry points](#installed-launchers-and-internal-process-entry-points) |
| Installer | `install.sh` and the release package | [Bootstrap installer and release package](#bootstrap-installer-and-release-package) |
| HTTP routes | every route each listener mounts | [HTTP API](#http-api) |

## Everyday commands

Use `splice setup` to connect a plan or API key, choose launchers and Modes, and sign in. After an upgrade, `splice setup --update` offers what's new without asking for your plans again.

```bash
splice status
splice doctor --json
splice sessions --json
splice perf --window 24h
splice usage --json
splice logs --tail 50
```

Every command splice installs accepts `login` as its first word: `claudex login`, `claude-grok login`, `claude-deepseek login --label work`. The launcher records the launch and runs `splice login <command> [the rest]` directly, without going through the daemon. A wrapped `claude` and `claude-splice` read `login` only after the launcher has checked which HOME owns it; a wrapped `claude` that belongs to another HOME runs the real Claude Code recorded in its wrap state, unwrapped, with your words instead. [splice-launch](../../app/src/main/dist/bin/splice-launch)

## Dispatch and help

Optional switches are off unless stated otherwise. A named option takes its value as the next argument; an equals form works only where it is listed. Arguments forwarded to Claude Code, Claude Desktop or an MCP child are not splice options.

- **The installed shim.** The installed `splice` is a link to `splice-launch`. The shell picks its role from the name it was invoked by, or from `SPLICE_HEAD`.
  - As `splice`, every word goes to the jar, `launch claude` included. Only a link named `claude-splice` (or `SPLICE_HEAD=claude-splice`, which the seat launcher sets for the session it starts) launches Claude Code from the shell with no extra JVM.
  - `splice login …` records a login launch and then runs the jar.
  - Every other argument list goes to the jar unchanged. `splice daemon` gets the daemon's JVM options (`SPLICE_JVM_OPTS`, out-of-memory exit and heap dump into the state folder). Every other verb gets `SPLICE_CLI_JVM_OPTS`, or a default CLI heap flag.
  - Running the jar directly skips all of this. [splice-launch](../../app/src/main/dist/bin/splice-launch)
- **First-word routes in the jar.** These are decided before the CLI sees the words. [Main.kt](../../app/src/main/kotlin/splice/app/Main.kt)
  - **No arguments:** the start screen when the JVM has a console, otherwise the daemon.
  - **`daemon`:** runs the daemon in the foreground.
  - **`target --json`:** prints the selected absolute `stateDir` and effective `controlPort` without creating config, starting the daemon or contacting a listener. Use this for discovery, not to infer who owns the service. The launcher uses private `target --lines` and `ensure-launch` protocols; the latter can start or replace a daemon. [TargetCommand.kt](../../app/src/main/kotlin/splice/app/cli/TargetCommand.kt)
  - **`start`:** goes through the supervisor unit when one serves this install. It exits 0 once the daemon answers on the control port and 1 if it never does. Without a unit, it runs the daemon in this process.
  - **`peer-host`: internal; see [Peer messaging](#peer-messaging) and [Installed launchers and internal process entry points](#installed-launchers-and-internal-process-entry-points).
  - **Anything else** goes to the CLI.
  - None of these routes reads `-h`/`--help`. `splice daemon --help` starts a daemon. [LifecycleWiring.kt](../../app/src/main/kotlin/splice/app/LifecycleWiring.kt); [DaemonColdStart.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/DaemonColdStart.kt)
- **What `splice daemon` reads.** It checks one argument, `--stderr-is-boot-log`, and ignores every other word. A launcher passes that switch when the daemon's stderr already goes into the boot log; daemon.log lines then stop being copied there once the control plane is up.
  - A socket hand-off from a socket manager that cannot be trusted refuses boot with every reason logged and exits 78, as a refused `splice.toml` does. A start refused this way never asks a running daemon to hand over, so that daemon keeps serving.
  - A start that loses the daemon lock to a running daemon says so on stderr and exits.
  - A stop that overruns the halt watchdog exits 70, so it is never mistaken for a clean stop or for systemd's 143. [Main.kt](../../app/src/main/kotlin/splice/app/Main.kt); [DaemonLaunch.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/start/DaemonLaunch.kt)
- **The start screen.** `splice` on a terminal, `splice help`, `splice -h` and `splice --help` print it, then the verb list, on stdout, and exit 0. It is not per-verb help.

  ```text
  splice runs Claude Code on the plans you already pay for.

    splice setup      connect a plan and install its command
    splice status     see what's running
    splice console    accounts, models and usage, in a browser
    splice doctor     anything wrong prints its fix
  ```

- **Per-verb help.** For every verb in the parse table, `-h` or `--help` anywhere before the first `--` prints `usage: splice <verb> <that verb's usage>` on stdout and exits 0 without acting. This includes the verbs whose own commands parse their words: `peer`, `mod`, `plugin`, `server`, `share`, `desktop`, `launch`, `session`, `claude`, `remote`, `join`. A `--` ends help detection only; each verb handles literal words itself (`splice console fill e3 -- -h` types `-h`). [CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt)
- **Parse misses.** An unknown verb, or words a verb's parse-table entry refuses, prints the verb list (not the verb's own usage) on stderr and exits 2.
  - These verbs check their words at that level: `version`, `shim-version`, `init`, `listeners`, `capabilities`, `status`, `rotate-key`, `install`, `uninstall`, `check-config`, `check-code-mode`, `setup`, `restart`, `sessions`, `usage`, `fallback`, `limit-reset`, `feed`, `login`, `logout`, `accounts`, `record-launch`.
  - The rest take any words and refuse in their own parser, with their own message and exit code: mostly 1, and 2 for a `console` action that does not parse. See each row.
  - There is no global `--version`; use `splice version`. [Cli.kt](../../app/src/main/kotlin/splice/app/cli/Cli.kt)
- **Failure boundary.** A verb that fails with a read, decode or validation error prints one `splice: <reason>` line on stderr, with no stack trace and no quoted config bytes, and exits 1.
  - When the cause is a `splice.toml` that cannot serve, it prints every finding. On a terminal it then offers the fix session, and after a fix it runs the verb once more. [Cli.kt](../../app/src/main/kotlin/splice/app/cli/Cli.kt); [ConfigFixOffer.kt](../../app/src/main/kotlin/splice/app/cli/ConfigFixOffer.kt)

## Setup, configuration and lifecycle

The guided `splice setup` and `splice setup --update`, and the seatd offer, are in [Setup and seatd install](#setup-and-seatd-install).

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice version`; `splice shim-version` | No arguments; an extra word exits 2. `version` prints `splice <version>` (for example `splice 0.7.1`). `shim-version` prints the launcher generation this jar expects (for example `shim-34`). It does not look at the installed shim; `splice doctor` compares the two. Both exit 0. | [Command.kt](../../app/src/main/kotlin/splice/app/cli/Command.kt); [Versions.kt](../../core/src/main/kotlin/splice/core/Versions.kt) |
| `splice init` | Takes no arguments. If `splice.toml` is missing it writes the starter topology and prints `splice: wrote starter topology to <path>`. If the file exists it prints `splice: topology already at <path>`. It then creates or refreshes the splice manager's folder (`manager/` beside `splice.toml`) and prints its path; files you edited there are left alone. On Linux it also writes `mcp-front.env` beside `splice.toml` (`SPLICE_MCP_HUB`, `SPLICE_MCP_CONTROL_PORT`) when its contents differ. Exits 0. A `splice.toml` that cannot be loaded exits 1 with one `splice: ` line on stderr. | [InstallWiring.kt](../../app/src/main/kotlin/splice/app/InstallWiring.kt); [ManagerHome.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/manager/ManagerHome.kt); [McpFrontEnv.kt](../../app/src/main/kotlin/splice/app/McpFrontEnv.kt) |
| `splice install [--replace <name>]...` | Links `splice`, the side-by-side `claude-splice` launcher, and every command your `splice.toml` names (a door command, a remote command, and an old command an earlier release linked that is not retired) in `~/.local/bin` (`SPLICE_BIN_DIR`) as symlinks to the launch shim `~/.local/share/splice/splice-launch` (`SPLICE_SHARE_DIR`). It links an existing install and downloads nothing. It writes the starter `splice.toml` first if none exists. It never wraps plain `claude`, leaving your default `claude` CLI, `~/.claude/settings.json`, `~/.claude.json`, personal skills, hooks, and MCPs untouched (whole installs only manage Splice's own `~/.claude/skills/splice` plugin subtree), and links every free name before asking about conflicts. A conflicting file or working link stays unless you say yes or name it with `--replace <name>`. A broken link is replaced automatically. Both replacements save the old entry as `<name>.before-splice-<time>` and print the undo command. A shared name gets one link and a note listing its heads. A provider gets no command of its own: run `claude-splice` and pick the model with `/model`. Commands retired with `splice claude retire` are skipped with a note. `--all`, the word earlier releases gave the whole run, reads the same. On success it also:<br>- writes the Antigravity shim at `~/.local/lib/splice/gemini/claude`<br>- installs the bundled Splice plugin files (`~/.claude/skills/splice`, `~/.agents/skills/<skill>`)<br>- on Linux, if `splice` points at this launcher, writes `splice.service`, and the MCP hub units (`app-mcp.slice`, `splice-mcp-front.socket`, `splice-mcp-front.service`) when `splice-mcp-front` is installed, into `~/.local/share/systemd/user`, then runs `systemctl --user daemon-reload`. Nothing is enabled or started.<br>Each new link prints `splice: installed '<command>' -> <shim>`. If the bin folder is not on `PATH` you get `splice: add <bin> to your PATH to use the wrappers`.<br>**Exit codes:**<br>- 0 when linked.<br>- 1 for a refusal, with `splice: <sentence>` on stderr. Refusals: a launch shim that is missing, dangling, unreadable or no program.<br>- 4 when a name is left for you to resolve. If `splice` itself is taken, use `SPLICE_HEAD=splice ~/.local/share/splice/splice-launch install --replace splice`.<br>- 2 for any other word. | [InstallCommand.kt](../../features/launch/src/main/kotlin/splice/launch/install/InstallCommand.kt); [InstallLinker.kt](../../features/launch/src/main/kotlin/splice/launch/install/InstallLinker.kt); [CommandLinks.kt](../../features/launch/src/main/kotlin/splice/launch/install/CommandLinks.kt); [GeminiShim.kt](../../features/launch/src/main/kotlin/splice/launch/install/GeminiShim.kt); [InstallWiring.kt](../../app/src/main/kotlin/splice/app/InstallWiring.kt); [PluginInstallWiring.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/PluginInstallWiring.kt); [SpliceUnits.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/units/SpliceUnits.kt) |
| `splice uninstall [--keep-claude]` | First puts wrapped `claude` back on Claude Code. Decline at the prompt or pass `--keep-claude` to keep it wrapped. With several candidates a script uses the first and prints the commands to choose another. With no program to restore, only the launcher link goes. Then removes every other link in the bin folder that points to this install’s launcher, even if the configuration is missing or broken. Only if every removal succeeded, it then:<br>- on Linux, stops, disables and deletes the units splice wrote (sockets first), so the daemon and MCP hub stop<br>- removes splice's own `/login` from `~/.claude`<br>- deletes the Splice plugin files<br>- takes splice's configuration out of Claude Desktop<br>- removes the `Claude (Splice)` app launcher if splice created it<br>The jar, `splice.toml` and state stay on disk. `--all` reads the same as no word.<br>**Exit codes:** 0 when every removal succeeded; 1 for a failed removal; 2 for any other word. | [UninstallCommand.kt](../../features/launch/src/main/kotlin/splice/launch/install/UninstallCommand.kt); [InstallWiring.kt](../../app/src/main/kotlin/splice/app/InstallWiring.kt); [UninstallUnits.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/units/UninstallUnits.kt); [DesktopRetire.kt](../../features/setup/src/main/kotlin/splice/setup/beside/DesktopRetire.kt) |
| `splice check-config` | Checks `splice.toml` against this build's boot rules. It never writes, never starts a daemon and never creates a missing file. Config values are never printed.<br>**Exit codes:**<br>- 0 when the file is missing or clean, with nothing printed.<br>- 0 with only warnings (problems boot runs past): one `splice: warning: <path> (line N): <message>` per warning, then a line pointing to `--fix`.<br>- 3 when Splice leaves parts out: one `splice: off: <part> (line N): <reason>` per part. A leading `unused setting:` in the reason means the setting had no effect.<br>- 3 for a file that cannot boot, with one `  - <path> (line N): <message>` per finding.<br>- 3 when the file exists but can't be read.<br>Exit 3 distinguishes findings from 1 or 2 (an older jar without the verb, or a crash). | [ConfigPreflight.kt](../../app/src/main/kotlin/splice/app/daemon/ConfigPreflight.kt); [ConfigPreflightTest.kt](../../app/src/test/kotlin/splice/app/cli/ConfigPreflightTest.kt) |
| `splice check-config --fix` | An interactive fix session on a terminal, written to stderr. Before the first change, your file is backed up to `config-backups/` in splice's state folder. It goes through each finding, then offers fixes for the warnings. Each move waits for your answer and can open `$VISUAL` or `$EDITOR`. It then runs the same check as above, which sets the exit code (0 or 3). Without a terminal it prints `` splice: the fix session needs a terminal; run `splice check-config --fix` in one `` and only checks. It never forces a boot. | [ConfigFixOffer.kt](../../app/src/main/kotlin/splice/app/cli/ConfigFixOffer.kt) |
| `splice check-code-mode` | No arguments; meant for an installer, which asks the jar it is about to make live. It answers whether this build can run code mode on this machine, the same answer a turn gets, against your `splice.toml`. It never writes.<br>**Exit codes:**<br>- 3 when a provider has code mode on and this build lacks the host a build made for this machine holds (a jar built on another machine without `-Psplice.allPlatforms=true`): the reason, the fix and how to install it anyway print to stdout, and `install.sh` installs nothing.<br>- 0 otherwise: silent when the build holds this machine's host; one `splice: note: …` with the fix when it lacks it and `splice.toml` gives no provider with code mode on; one `splice: warning: …` when no build holds a host for this machine (an Intel Mac). | [DoctorCodeMode.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/codemode/DoctorCodeMode.kt) |
| `splice listeners` | No arguments; meant for a socket manager. Reads `splice.toml` under the boot rules and prints one line of JSON (format below) listing the ports the daemon would listen on. Nothing is bound or started. With no `splice.toml`, only the control row is printed. Exits 0 with the list and any parts left out on stderr. Exits 3 when boot would refuse or the file can't be read; the findings go to stderr and stdout stays empty. | [ListenerInventory.kt](../../app/src/main/kotlin/splice/app/cli/ListenerInventory.kt); [InheritedSockets.kt](../../core/src/main/kotlin/splice/core/listen/InheritedSockets.kt); [ListenerInventoryTest.kt](../../app/src/test/kotlin/splice/app/cli/ListenerInventoryTest.kt) |
| `splice capabilities` | No arguments. Prints one line of JSON (format below) saying what this build can do with sockets handed to it, including whether the native transport loads on this machine. Always exits 0. | [ListenerInventory.kt](../../app/src/main/kotlin/splice/app/cli/ListenerInventory.kt); [AdoptedListeners.kt](../../integrations/http/src/main/kotlin/splice/http/listen/AdoptedListeners.kt) |
| `splice restart [--leave-out-broken]` | Restarts the daemon. A restart that would newly switch off a part offers to fix it, proceed without it or cancel (default). Without a terminal, exit 4 leaves the current daemon running; `--leave-out-broken` accepts this change. It reads `splice.toml` first: if the file would stop boot, nothing is stopped, the findings print, and a terminal is offered the fix session. A supervisor unit that belongs to another home is refused with `splice: not restarting <unit>: …`.<br>**Under its active supervisor unit** (`splice.service`, or the unit `SPLICE_SUPERVISOR_UNIT` names):<br>1. It waits only for compactions on commands that stop whole (a Muse command, or a local runtime that pins conversations to slots). If the running daemon has an older launcher, or step 2 has to stop it, it waits for every compaction instead.<br>2. On Linux it first hands splice's ports to systemd as `splice-control.socket`, `splice-head-<key>.socket` and `splice-server.socket`, so requests that arrive during the restart wait for the next daemon. The first time, and after a listener is added, moved or removed, the daemon is stopped before the sockets start. Run inside `splice.service`, it cannot lay sockets again, so it is refused, with nothing stopped, while systemd holds the team server's socket on an address `[server] listen` no longer names.<br>3. It starts the next daemon beside the running one with a `HUP` to the unit's main process. If the next daemon doesn't take over, it waits for every compaction, and for a previous daemon that is still finishing its answers (up to 15 minutes), then falls back to `systemctl --user restart`.<br>**Without a unit:** it waits for every compaction, then sends `POST /api/daemon/shutdown` with the management key. If the original standalone process still holds the port, it can escalate through SIGTERM and SIGKILL. A replacement or launcher-managed process stops the attempt. A state selector that resolves to the service’s own directory still uses the unit when the home and control port match.<br>Either way it waits up to about 62 s for `/health` to report this CLI's version. While it waits for compactions it holds new ones (`POST /api/daemon/compactions/hold`). A compaction wait ends after `upstreamTimeoutMs` (30 minutes by default), and the restart then goes ahead.<br>Success prints `splice: daemon restarted` and exits 0. Every failure exits 1, including a missing or unreadable management key. Unknown or repeated options or combining `--wait` with `--now` exits 2. | [RestartCommand.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/RestartCommand.kt); [RestartTopology.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/RestartTopology.kt); [DaemonStop.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/DaemonStop.kt); [CompactionWait.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/CompactionWait.kt); [ListenerSockets.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/units/ListenerSockets.kt); [LifecycleWiring.kt](../../app/src/main/kotlin/splice/app/LifecycleWiring.kt) |
| `splice restart --wait`; `splice restart --now` | `--wait` waits for every compaction in flight, even under the unit. `--now` skips the compaction wait and the hold; it prints `splice: --now is no longer needed; restarting without waiting`, then restarts. Only one of the two may be given (exit 2). | [RestartCommand.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/RestartCommand.kt); [CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt) |
| `splice upgrade [--to vX.Y.Z]` | Downloads, checks, stages and activates a release, then restarts the daemon on it (steps below).<br>With no `--to` it installs the newest **stable** release from `https://splice.torad.ai/download/latest`, even when `update_channel = "beta"`; name a beta with `--to`. `--to` takes a normalized SemVer version, with or without the leading `v`, and may name an older release. `SPLICE_RELEASE_BASE_URL` overrides the download base.<br>It does not wait for turns to finish. Before restarting it waits for compactions the way `splice restart` does: for every one when the release brings a new launcher version, since the unit then restarts whole and ends the turns still running, and for every one, plus a previous daemon still finishing its answers, when the next daemon does not take over.<br>It is refused, with nothing downloaded, while systemd holds the team server's socket on another address than `[server] listen`; run `splice restart` from a terminal first.<br>If the version is already installed it prints `version     <v> is already installed` and exits 0.<br>**Exit codes:**<br>- 0 when the target serves and stays installed, even with doctor findings.<br>- 4 when a decision is needed. The message gives the exact command to retry.<br>- 1 for a refusal (`splice upgrade: <reason>`, then `nothing activated: <installed> stays installed`), for a release that was put back, or for a usage error. The usage error prints `usage: splice upgrade [--to vX.Y.Z] [--wait] [--now] [--rollback] \| splice upgrade --check` on stdout; this verb never exits 2.<br>Only one upgrade runs per install. A second is refused with `another splice upgrade is running (holding <share>/releases/.upgrade.lock); wait for it`. | [UpgradeArgs.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeArgs.kt); [UpgradeCommand.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCommand.kt); [UpgradeRelease.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRelease.kt); [UpgradeLayout.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeLayout.kt); [UpgradeLock.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeLock.kt); [UpgradeDaemon.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeDaemon.kt) |
| `splice upgrade [--to vX.Y.Z] --wait`; `splice upgrade [--to vX.Y.Z] --now` | `--wait`, after staging, waits until no turn is in flight on any head: it checks `GET /api/heads` every 2 s for up to 30 minutes, then waits for every compaction before the restart. If turns are still running at the end, it prints `turns still in flight after the wait; let them finish and run the same command again, or add --now to restart anyway; the candidate stays staged` and exits 1 with nothing activated. If the count can't be read, it prints `in-flight count unknown (…); not activating` and exits 1 the same way. `--now` prints `splice: --now is no longer needed; upgrading without waiting` and skips the compaction wait. `--now` with `--wait` prints the usage and exits 1. | [UpgradeCommand.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCommand.kt); [UpgradeInflight.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeInflight.kt) |
| `splice upgrade --rollback [--wait or --now]` | Switches back to the previous release kept under `<share>/releases/previous`. Before anything is stopped, the previous release runs its own `check-config` on your `splice.toml`; a release too old to have `check-config` gets a warning and the rollback goes ahead. The release you leave is recorded as refused, so auto-update won't install it again. `--wait` and `--now` work as for an upgrade; if the wait runs out, Splice exits 1 without switching releases and offers to retry or restart with `--now`. After waiting it rechecks the settings before switching. With no previous release it prints `splice upgrade: no previous release to roll back to` and exits 1. `--rollback --to …` is refused with `splice upgrade: --rollback takes no --to: it repoints at the previous release only`, exit 1. See [Roll back to 0.6.4](upgrading-to-0.7.0.md#roll-back-to-064). | [UpgradeCommand.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCommand.kt); [UpgradeRelease.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRelease.kt) |
| `splice upgrade --check [--json]` | Read-only; any other argument beside it prints the usage and exits 1. It reads the newest release on `[daemon] update_channel`. On stable it reads the published `sha256sums.txt` and the launch shim's version line from `/latest`. On `beta` it reads `https://splice.torad.ai/download/releases.json`, prereleases included. It prints one line (below), then the plan: what upgrading would change on this machine, and each finding in `splice.toml` that the upgrade does not move. Exits 0 when the newest release was read, 1 when it wasn't.<br>`--json` prints only the plan, as `{"installed", "latest", "changes": [{"id", "says"}], "waiting": [...]}`; `latest` is `null` when the newest release wasn't read, and it exits 0. This is the plan of the release that is installed; for the plan of a newer release before installing it, run that release's installer with `--check` ([Bootstrap installer](#bootstrap-installer-and-release-package)). See [Daemon](configuration-reference.md#daemon). | [UpgradeReports.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/report/UpgradeReports.kt); [UpgradeCheckLine.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCheckLine.kt); [UpgradeChecks.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeChecks.kt); [ReleaseChannel.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/ReleaseChannel.kt) |
| `splice upgrade --report [--json]` | Read-only. Prints the report the last upgrade kept: the release it came from and went to, every change it made, and each finding in `splice.toml` it left to you. The report is `upgrade-report.json` in the state folder; one is kept, for the release the machine is on. `--json` prints it as `{"path", "from", "to", "at", "changes": [{"id", "says"}], "waiting": [...]}`. With no report it says so, points to `splice upgrade --check`, and exits 1. | [UpgradeReports.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/report/UpgradeReports.kt); [UpgradeReport.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/report/UpgradeReport.kt) |
| `splice upgrade --to <version> --auto [--wait or --now]` | Internal: the daemon's updater runs `splice upgrade --to v<newest> --auto`. `--auto` needs `--to` and refuses `--rollback`; otherwise it prints the usage and exits 1. It checks each file against `sha256sums.txt` and never offers a fix session for your config. With `--wait`, a wait that runs out restarts anyway. Its aftercare runs quietly. | [UpgradeArgs.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeArgs.kt); [UpgradeRuns.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRuns.kt); [UpgradeAuto.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeAuto.kt) |
| `splice upgrade --aftercare [--auto]` | Internal: an upgrade runs it on the newly activated jar, never by hand. Only these two exact forms parse; anything else prints the usage and exits 1. It first keeps the upgrade's report and prints it: a `moved` line for each change (`nothing needed moving` when there is none), the findings left to you, and a `report` line with the file. Then it refreshes whatever is missing or out of date:<br>- an existing seatd copy you opted into; interactive aftercare offers it if you never answered<br>- the Antigravity shim<br>- the Splice plugin files<br>- on Linux with the hub installed, the MCP hub units and `mcp-front.env`<br>Each change prints one `aftercare` line. A failed step is reported and fails nothing. Without `--auto` it then prints a `What's new / action needed` list of what isn't set up yet, pointing to `splice setup --update`. Always exits 0. | [UpgradeAftercare.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/aftercare/UpgradeAftercare.kt); [CapabilityAftercare.kt](../../features/setup/src/main/kotlin/splice/setup/capability/CapabilityAftercare.kt) |

**Choices for upgrade and rollback.** With no terminal, a change that needs your answer stops before activation and exits 4. The last block names the option to add to the same command.

- `--set-aside`: let Splice comment out the listed settings after the target accepts a private trial copy. A problem in `[server]` switches that whole listener off, never just one restriction. Splice never comments out a whole provider or head. It backs up the original in `<state>/config-backups/` and prints the path. A failed switch restores the original unless someone edited it meanwhile. To use the settings again, remove the `# set aside for <version>: ` prefixes and run `splice restart`.
- `--leave-out-broken`: allow a switch that will turn a working part off. The file isn't changed.
- `--unchecked`: go on when the target's configuration check could not give a verdict. This never overrides a known rejection. If the new version cannot serve, Splice puts the old version back; requests can fail during the switch.

**What `splice upgrade` does, in order.**

1. Downloads `sha256sums.txt`, then the jar, the `splice-launch` shim, and on Linux x86-64 (when the release lists them) `splice-mcp-holder` and `splice-mcp-front`, into a staging folder under `<share>/releases/`. The jar is this platform's own (`splice-<linux|darwin|windows>-<amd64|aarch64>.jar`) when the release lists one, otherwise `splice.jar`.
2. Checks each file's SHA-256 against `sha256sums.txt` (with no runtime `gh` calls).
3. Runs the downloaded jar's `version`, `check-config` and `doctor --json`. A clean file passes; a target with parts off names them. Splice asks before a working part goes off. If the target cannot start with this file, Splice offers to set aside incompatible lines or runs the target's own fix session on a terminal when available.
4. Moves the staged release to `<share>/releases/<version>/`, and waits there if you passed `--wait`.
5. Switches the `current` and `previous` links and the live jar, and refreshes the live shim. On Linux it refreshes `splice.service`. Old releases are pruned only after the target serves.
6. Restarts the daemon. If `splice.service` is active and runs this install, it uses `systemctl --user restart`; otherwise it runs `splice restart` on the installed jar. It then waits up to a minute for `/health` to report the new version with its heads ready.
7. Compares the target's `doctor --json` rows with its preflight report, by check and command. An old red row does not undo the switch. For new failures a terminal asks whether to keep this version (Enter) or put the previous one back. Without a terminal the release stays and the output names the way back. A missing report is not a failure to serve.

A version that does not serve, or whose heads are no longer ready when they were ready before, is put back automatically (exit 1). A failed release is recorded so auto-update does not install it again. A release that answers when heads were already unready stays. On success the aftercare runs. If upgrading **from 0.7.3**, that older updater still undoes a switch for any red doctor row. Run the installer once in that case. Missing seatd alone is a warning.

```text
splice upgrade from https://splice.torad.ai/download/latest
  ✓ splice-linux-amd64.jar sha256 ok
  ✓ splice-launch sha256 ok
  ✓ staged      0.7.0 -> ~/.local/share/splice/releases/0.7.0
  ✓ activated   0.7.0 (0.6.4 kept for --rollback)
  ✓ daemon      restarted, serving 0.7.0
```

The `--check` line is one of:

```text
0.7.1 is newer than the installed 0.7.0; run: splice upgrade
0.7.0 is installed, and the newest release is 0.7.0
splice upgrade --check: the newest release was not read (<reason>)
```

The plan under it, and the lines an upgrade prints once the new release serves:

```text
  plan        nothing on this machine needs moving
  ! left to you 1 finding(s) in splice.toml that the upgrade does not move:
      - share (line 12): <why>
      `splice check-config --fix` offers each one's fix

  ✓ moved       nothing needed moving
  report      ~/.splice/state/upgrade-report.json
```

The upgrade moves nothing in `splice.toml` by itself yet, so `changes` is empty and every finding is left to you.

**Daemon routes `upgrade` and `restart` call**, all on the loopback control port:

- `GET /health` (open), to confirm the restarted daemon.
- `GET /api/heads` (management key), for turns and compactions in flight and for which heads stop whole.
- `POST /api/daemon/compactions/hold?ms=<n>[&heads=<a,b>]` (management key), to hold new compactions during the wait.
- `POST /api/daemon/shutdown` (management key), used by `restart` when no unit runs the daemon.

**`splice listeners` output.** One line of compact JSON, spread over several lines here.

- Rows come in a fixed order: `control`, then one `head` row per head in `splice.toml` order, then `server` when `[server] listen` is set.
- `head` appears only on head rows.
- Control and head rows always bind `127.0.0.1`. The server row binds the host from `[server] listen`.
- A socket manager passes each socket under its `name` in `LISTEN_FDNAMES`. The daemon matches sockets by name, never by position.

```text
{"listeners":[
  {"role":"control","name":"control","bind":"127.0.0.1","port":3096},
  {"role":"head","head":"one","name":"head-one","bind":"127.0.0.1","port":3101},
  {"role":"server","name":"server","bind":"0.0.0.0","port":3443}]}
```

**`splice capabilities` output.** One line of compact JSON. When the native transport can't load, `native_transport` is `{"available":false,"cause":"native_unavailable: …"}`.

```text
{"socket_activation":{"adopt_inherited":true,"protocol":1,"matches_by":"LISTEN_FDNAMES","control_required":true,"missing_head":"self-bind","stale_socket":"left-with-manager","native_transport":{"available":true},"refuses":["duplicate","malformed","wrong_endpoint","non_listening","native_unavailable"]}}
```

### Setup and seatd install

| Invocation | Arguments, defaults and effect | Source |
| --- | --- | --- |
| `splice setup` | No arguments; any other word prints usage and exits 2. Runs the guided setup below. Exits 0 when it finishes, or when you cancel or decline "Install now?" (nothing is written). Exits 1 when wrappers fail to link or a subscription sign-in fails. | [CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt); [SetupCommand.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupCommand.kt) |
| `splice setup --next` | Prints the next setup command from the configuration without changing it. | Installer handoff |
| `splice setup --update` | Checks an existing install and offers only what isn't set up yet. It never asks about plans or heads already configured. Exits 1 only when `splice.toml` is missing (`Run splice setup first.`); every other run exits 0, including declined or failed offers, which are counted in the closing line. | [SetupUpdate.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupUpdate.kt); [SetupUpdateDesktop.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupUpdateDesktop.kt) |
| `splice install-seatd` | Installer command. Uses a standalone or current copy, otherwise installs the verified bundle unless you opted out. `SPLICE_SEATD=yes` or `no` overrides the recorded choice. Exits 4 if a failed download needs an answer, 1 on Stop or an invalid option. | [SetupSeatd.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupSeatd.kt) |

**What installing seatd does.**
- Downloads the seatd archive pinned for this splice release (the base URL can be overridden with `SPLICE_RELEASE_BASE_URL`) and verifies its SHA-256.
- Unpacks the whole bundle to `~/.local/share/splice/seatd/<version>/` (`SPLICE_SHARE_DIR` moves the share folder): `seatd`, the names that link to it (`seat`, `seatd-pipe`, `seatd-daemon` and the others), its platform library, service files and licence notices. An archive with any other layout is refused. [The seatd runtime](getting-started.md#the-seatd-runtime) lists every file.
- Links `~/.local/bin/seatd` and `~/.local/bin/seat` (`SPLICE_BIN_DIR` moves the bin folder). It only creates a link that is missing, or replaces one already pointing inside the seatd folder.
- A lock file `.install.lock` stops two installs from running at once.
- Installs are refused when there is no reviewed pin, the platform isn't supported, the checksum doesn't match, the archive is invalid, the folder isn't writable, or another install is running.
- Source: [SeatdInstaller.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdInstaller.kt), [SeatdConsent.kt](../../features/desktop/src/main/kotlin/splice/desktop/seatd/SeatdConsent.kt).

**`splice setup` asks, in this order:**
1. It prints what it found: sign-ins, an OpenRouter key, the daemon, Claude Desktop and its mode, `agy`, `codex`, and managed settings.
2. **Plans to connect.** Plans already installed are named. `api-key`, `local` and `claude` are listed as `splice add …` commands, not ticked. Escape or Ctrl-C ends setup.
3. For each ticked plan: which models to write, whether to keep their context windows, and whether to run one short live turn.
4. **Optional side-by-side launchers:** `claude-splice` (`~/.local/bin/claude-splice`) and the Claude (Splice) app launcher, which is offered only where Claude Desktop is installed. None is ticked by default; cancelling ends setup.
5. **Turn on Claude (Splice) gateway mode** (default yes). Asked only on a terminal, once a plan or provider is there to serve it, with Desktop installed and not run by splice: off, on the older door, or applying a configuration of your own in the regular app, which stays applied. Never asked beside a managed Desktop configuration.
6. **Share MCP servers between sessions?** (default yes). Asked only when `[daemon].mcp_share` isn't set yet. Then MCP import and harness sync, when there are servers to import or `agy`/`codex` is found.
7. **Codex peer hooks**, when `codex` is found.
8. **One yes/no per Mode that is off** (default no).
9. **Automatic updates** (default no). Asked only when `[daemon].auto_update` isn't set.
10. **Install seatd?** Install (Enter), go without or stop. Setup applies the choice only once you confirm the plan.
11. A summary, then **Install now?** (default yes).

**After confirmation:** setup checks seatd and links the commands before adding plans and optional features. If no local plan is selected on a new interactive install, setup asks whether to continue with shortcuts only. It offers pending sign-ins before Desktop activation, runs any requested live checks, then runs `splice doctor`. Successful writes are retained if another step fails; the command reports incomplete setup and exits nonzero.

**Without a terminal:** no new plan, launcher choice, Desktop step, local model, sync, Codex hooks, Mode, automatic update or seatd question. With no recorded choice, seatd installs unless `SPLICE_SEATD=no`. MCP sharing defaults on if unset. Pending sign-ins are listed, not started.

**`splice setup --update` offers, in this order:**
- Offers seatd again on a terminal after a previous no. Going without continues with the remaining offers.
- Lays the Antigravity shim if it is missing or stale.
- Offers the side-by-side launchers not installed yet.
- Offers Claude (Splice) gateway mode (default yes) where Desktop is installed and splice doesn't run it.
- Offers the managed-settings install, when the settings are missing.
- Offers MCP import and harness sync, the Codex hooks, the Modes that are off and automatic updates.
- Checks agy readiness: seatd, the managed policy, the shim, and the agy sign-in.

Without a terminal, `--update` asks nothing and prints each item still missing, plus `Run splice setup --update in a terminal to set these up.`

### Providers and models

`splice add` writes to the topology file: `$SPLICE_CONFIG`, else `$XDG_CONFIG_HOME/splice/splice.toml`, else `~/.config/splice/splice.toml` ([Locations and precedence](configuration-reference.md#locations-and-precedence)). None of these verbs calls the daemon's HTTP API, except that `add` and `add provider` restart a running daemon.

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice add <profile> [--name NAME] [--base-url URL] [--model ID[:WINDOW]]... [--live] [--yes or -y]` | Adds one provider, `[providers.<key>]`, and nothing else: no head, no port, no launcher command. For a provider already in the file, it adds the `--model` rows to that provider (see `--name`). Its models are picked in Claude Code on splice (`splice launch claude`, then `/model`). The profile is required, by name. With no profile, splice lists every profile with a one-line summary. An unknown flag, a valued flag with no value, a value that starts with `-`, or a second positional word prints the usage. Every outcome other than a successful add exits 1 (see below). | [AddArgs.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddArgs.kt); [AddProfiles.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddProfiles.kt); [AddPrepare.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddPrepare.kt) |
| `--name NAME` | The new provider key. It defaults to the profile's key. `local` and `api-key` have no default, so they require `--name`. The key must match `[a-z0-9][a-z0-9-]*`. **A provider you already have:** `splice add local --name ollama --model gemma3` adds that model to the `ollama` provider in the file and changes nothing else about it. The profile must match the provider's dialect and sign-in kind, and its address, or `--base-url`, must be the provider's; `local` and `api-key` without `--base-url` use the provider's own address. Without `--model` it is refused with `'<key>' is already in splice.toml; pass --model to add a model to it, or pick another --name`, and a model the provider already declares with `'<key>' already has the model '<id>' in splice.toml`. The provider keeps its own key, and `keys.toml` is not touched. A provider that declares no model rows and serves what its server lists, or the model it pins, takes none this way, and neither does a `[server.upstreams]` pool: `'<key>' serves the models its server lists, or the one it pins, and not a list in splice.toml, so there is none to add to`.<br>Any other key already used by a provider (or by a head an older file still declares) is refused with `'<key>' is already in splice.toml; pick another --name`.<br>**A second provider of a profile:** when the profile's own provider is already in the file at the same address, `--name` adds a second provider beside it, with `[providers.<key>.discovery] family` set to the first one's family and its own key variable (`<KEY>_API_KEY`). A provider that signs in with a login (ChatGPT, Grok, Kimi, Muse, Claude) is refused instead, because a second provider would read the same login: `'<provider>' is already in splice.toml and signs in with a login, so '<key>' would share it; add a second account on splice's accounts page: splice console`. | [AddPrepare.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddPrepare.kt); [AddRefusal.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddRefusal.kt) |
| `--base-url URL` | Overrides the profile's endpoint.<br>Without it, `local` asks `http://localhost:11434/v1`, `http://localhost:1234/v1` and `http://localhost:8000/v1` for `/models`. If exactly one answers, splice uses it; if several answer, it names them and asks for `--base-url`.<br>`local` and `api-key` with no address refuse: `--base-url is required for '<profile>'`.<br>A base URL containing a quote, backslash or control character is refused. | [AddPrepare.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddPrepare.kt); [AddChecks.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddChecks.kt) |
| `--model ID[:WINDOW]` | Repeat it to replace the profile's model rows.<br>- On a new provider the first row becomes `pinned_model`, except on `claude`, whose client shows its own models.<br>- Only a number after the last colon is a window, so `qwen3:4b` is an ID. A zero or negative window is refused.<br>- A row with no window takes the profile row's window, label, tier and prices when the ID is one of the profile's models. Otherwise it gets 128,000.<br>- Without `--model`, the profile's rows are used.<br>- `local` and `api-key` have no rows. On a terminal splice asks for up to eight IDs, each with a window (default 128000, three tries). Off a terminal it refuses with `no models: pass --model <id>:<context_window> (repeatable)`.<br>- A repeated ID is refused. | [AddModels.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddModels.kt); [AddRefusal.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddRefusal.kt) |
| `--yes`; `-y` | Answers yes to "Sign in now?" and "Restart the daemon?". It skips the live-turn question, so no live turn runs unless you also pass `--live`. It does not answer the model-ID prompt. Off a terminal every question takes its default: sign in yes, restart yes, live turn no. | [AddCommand.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddCommand.kt); [AddWiring.kt](../../app/src/main/kotlin/splice/app/AddWiring.kt) |
| `--live` | After the save and restart, runs one turn through the gateway, as a `claude` session on splice sends one: `POST /door/v1/messages` on the control port with the terminal's door key, on the model `/model` names (`claude-<key>--<model>`, the first model the add wrote, or the first one the provider lists), asking for the single word `pong`. The turn has 120 s and passes when the reply contains `pong`. A failure prints why; the provider stays saved and the exit code is unchanged. | [AddCommand.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddCommand.kt); [DoorLiveTurn.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DoorLiveTurn.kt) |
| `splice add provider <file-or-URL> [--check] [--take-over]` | Installs a provider definition: one `[providers.<key>]` table with its `[[providers.<key>.models]]` rows, the `[heads.*]` on that provider, and their `[door.commands.*]`, nothing else.<br>**Source:** a file (`~` is expanded), an `https://` URL, or an `http://` URL on `127.0.0.1`, `::1` or `localhost`. Redirects are not followed. Limits are 15 s and 1 MiB, and a status outside 2xx is refused.<br>**Checks:** splice fills in a head's missing `port` (the next free one, chosen as `splice add` does) and `discovery_prefix` (`claude-<head>--`). It then runs boot's checks on the definition and on the merged file. Every finding prints at once (`splice add provider: <source> has N problem(s); nothing was written:`) and the exit is 1. `--check` stops there, printing `✓ <source> is a good provider definition (...)`.<br>**Write:** otherwise splice writes the merged file, keeping comments and order, after backing the old file up as `<state>/config-backups/splice.toml.bak-<utc second>-<hash>`. Installing a key that is already there replaces its provider table, its heads (a head with the same key keeps its port and prefix) and their door commands. When the definition names a head or a door command another provider holds, splice lists what would change hands and asks; with no terminal it writes nothing and exits 1. `--take-over` installs without asking. A running daemon is restarted.<br>**Trust:** a definition with `auth.kind = "command"` names a `login_command` that `splice login <head>` runs through `/bin/sh -c`. Install one only from a source you trust.<br>The word `provider` selects this form only directly after `add`. Exits 0 on success; 1 on any finding, an unreadable source, a take-over you did not agree to, a refused write or a failed restart. | [AddProviderCommand.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddProviderCommand.kt); [DefinitionSource.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/DefinitionSource.kt); [ProviderDefinition.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/ProviderDefinition.kt); [CommandSignIn.kt](../../features/setup/src/main/kotlin/splice/setup/auth/CommandSignIn.kt) |
| `splice models [provider] [--all]` | Asks each configured provider's model-list URL directly, then prints every declared row and the undeclared ones.<br>**Marks:** `✓` declared and served; `·` the row caps a larger ceiling; `✗` over the published ceiling or not served; `+` served and not declared (discovered into heads with no models list); `–` served but kept out.<br>**Scope:** `provider` is a provider key and limits the report to it. By default at most eight undeclared rows show per provider, then a count; `--all` shows every row. A provider that forwards your own Claude login is asked only when a Claude account has been added to splice. A local runtime that is not running is reported, not failed.<br>**Exit codes:** 0 when every provider agrees with the file. 1 when any of these happens:<br>- a declared row is over the published ceiling or not served<br>- a list can't be read: no answer from a non-local endpoint, an HTTP error, or a refused or missing credential<br>- the provider key is unknown: `splice: no provider '<key>' in <path>`, plus the declared keys<br>- the arguments are wrong (more than one word, or any flag but one `--all`), which prints `usage: splice models [provider] [--all]` | [ModelsCommand.kt](../../features/models/src/main/kotlin/splice/models/list/ModelsCommand.kt); [ModelsReport.kt](../../features/models/src/main/kotlin/splice/models/list/ModelsReport.kt); [ModelsProbe.kt](../../features/models/src/main/kotlin/splice/models/list/ModelsProbe.kt); [ModelsWiring.kt](../../app/src/main/kotlin/splice/app/ModelsWiring.kt) |

| Profile | Default key | Endpoint | Dialect | Sign-in |
|---|---|---|---|---|
| `codex` | `codex` | `https://chatgpt.com/backend-api/codex` | `openai-responses` | ChatGPT browser sign-in (`chatgpt-oauth`) |
| `grok` | `grok` | `https://api.x.ai/v1` | `openai-responses` | xAI browser sign-in (`grok-oauth`) |
| `kimi` | `kimi` | `https://api.kimi.com/coding` | `anthropic-passthrough` | Kimi device sign-in (`kimi-oauth`) |
| `muse` | `muse` | `https://api.meta.ai/v1` | `openai-responses` | Meta device sign-in (`muse-oauth`) |
| `deepseek` | `deepseek` | `https://api.deepseek.com/anthropic` | `anthropic-passthrough` | API key, `DEEPSEEK_API_KEY` |
| `openrouter` | `openrouter` | `https://openrouter.ai/api/v1` | `openai-chat` | API key, `OPENROUTER_API_KEY` |
| `claude` | `claude` | `https://api.anthropic.com` | `anthropic-passthrough` | The Claude accounts added on splice's accounts page (`client`); no pinned model, no roster |
| `local` | none (`--name` required) | detected, or `--base-url` | `openai-chat` | No key needed for the checks |
| `api-key` | none (`--name` required) | `--base-url` required | `openai-chat` | API key, `<KEY>_API_KEY` |

An API-key profile reads the environment variable named after its key: upper case, dashes as underscores, then `_API_KEY`. [AddProfileCatalog.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddProfileCatalog.kt)

**What `splice add <profile>` checks.** Everything is decided before the first side effect.

1. **Decide.** splice settles the profile, key and models, appends the new provider table, or the new model rows, to a copy of your file and parses it with the daemon's loader.
2. **Sign in.** If the provider needs a credential splice does not hold, splice asks "Sign in now?" and runs the same flow as `splice login <key>`. A Claude provider has no sign-in here: its turns run on the Claude accounts added on splice's accounts page. An API-key sign-in needs a terminal. Off one, store the key first with `splice key set <KEY>_API_KEY --stdin`.
3. **Check.** One line per check:
   - `credential`: present, and for OAuth, unexpired or refreshable.
   - `base url`: any HTTP answer counts.
   - `models`: every row is in the endpoint's list. An unreadable list does not stop the add, except a 401 or 403 from an `openai-chat` endpoint or an API-key `anthropic-passthrough` endpoint. A local runtime that answers any ID is trusted.
   - `windows`: no row declares more than the endpoint publishes.
   - `local runtime`: for local endpoints, the runtime's own verdict on each row.
4. **Save.** splice reads the file again. If it changed since step 1, it prints `changed while this add was running; rerun` and writes nothing. Otherwise it writes the file once, owner-only (0600), through a temporary file and one rename. The write adds `[providers.<key>]` only, or only the new `[[providers.<key>.models]]` rows on a provider you already have.
5. **Finish.** If the daemon is running splice asks to restart it, and if you decline it tells you to run `splice restart`. It prints how to use the provider (`use  splice launch claude, then /model claude-<key>--<model>`), runs the live turn if asked, and ends with `splice doctor`.

Any refusal before the save prints `splice add: <reason>` and `nothing written: <path> is unchanged`, and the file stays byte-identical.

- **Exit 0:** the provider is saved and reachable as printed: the daemon is not running, was restarted, or you declined the restart.
- **Exit 1:** a refusal, or a requested restart that failed. In that case the provider is saved and splice prints `run splice restart, then splice launch claude`.

[AddCommand.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddCommand.kt); [AddChecks.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddChecks.kt); [AddModelChecks.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddModelChecks.kt); [AddWrite.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddWrite.kt)

## Accounts, launchers and remote commands

These commands sign you in, show which accounts can serve, launch Claude Code and Claude Desktop on splice, control seatd seats, and share a door or use another machine's.

### Sign-in and provider keys

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice login [--no-browser]` | With no head or server, opens the console as `splice console` does; you manage every login on its [Accounts](console-and-sessions.md#accounts) page. It starts the daemon if needed and gets a single-use code with `POST /api/console/code` (management key). It writes `<state>/console-open.html` (0600), which redirects to `http://127.0.0.1:<port>/#c=<code>`, and opens that page in a browser. On Linux with neither `DISPLAY` nor `WAYLAND_DISPLAY` set, no browser is tried. `--no-browser` prints `splice: open this page in a browser within two minutes to sign in. It signs in one browser, once: file://...` instead. `--no-browser` may appear once and cannot be combined with a head, a server, `--label`, `--discard` or `--key-stdin`; either mistake prints the verb list on stderr and exits 2. Exits 0 once the page is written. Exits 1 when the daemon cannot be started or no code is issued. | [CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt); [LoginCommand.kt](../../features/setup/src/main/kotlin/splice/setup/auth/LoginCommand.kt); [ConsoleAccountsOpen.kt](../../features/setup/src/main/kotlin/splice/setup/auth/ConsoleAccountsOpen.kt); [ConsoleCommand.kt](../../features/setup/src/main/kotlin/splice/setup/status/ConsoleCommand.kt) |
| `splice login <provider> [--label <name> [--discard]]` | A custom head's name or command takes precedence. Otherwise the word is a provider's key, even on an install with no heads. `claude`, when no provider has that key, names the one Claude provider (`auth.kind = "client"`). A custom head's name or command signs in to the provider the head is on, under that provider's key, and first prints that custom heads are deprecated and the `splice login <provider>` to use; this goes when custom heads do. Any other word prints `splice: no provider '<word>' (providers: [...])` and exits 1. The flow follows the provider's `auth.kind`:<br>- `chatgpt-oauth`, `grok-oauth`: browser sign-in with a loopback callback.<br>- `kimi-oauth`, `muse-oauth`: device-code sign-in.<br>- `api-key`: a masked terminal prompt into `keys.toml`, under the provider's `auth.env` or `<PROVIDER>_API_KEY`. Off a terminal it prints the `splice key set <ENV> --stdin` line to use instead.<br>- `command`: runs the provider's `login_command` in your terminal through `/bin/sh -c`, then asks the daemon to run its credential command.<br>- `client` (a Claude provider): adds an account through Claude Code's sign-in. It calls `POST /api/auth/{provider}/login`, polls `GET /api/auth/{provider}/login/{id}` every 250 ms for up to 10 minutes, and sends a pasted code to `POST /api/auth/{provider}/login/{id}/code` (management key). If the daemon does not take it, it runs the sign-in itself and files the account under the provider.<br>**`--label <name>`:**<br>- On an OAuth provider it signs in another named account ([More than one ChatGPT, Grok, Kimi or Muse account](providers-and-accounts.md#more-than-one-chatgpt-grok-kimi-or-muse-account)).<br>- On an API-key provider it is refused: `splice: --label is only supported for OAuth providers`.<br>- On a Claude provider it names the account the sign-in adds.<br>- With no word, splice picks the one provider that has an OAuth or API-key sign-in, or names the choices.<br>**`--discard`** needs `--label`. On a Claude provider it is refused with where accounts are removed (the console's Accounts page); it dropped the unsaved login of a head's own Claude Code folder, which a provider does not have.<br>**Exit 2, with the verb list on stderr:** a bare `--label`, a repeated `--label`, `--discard`, `--key-stdin` or `--no-browser`, `--discard` without a label, or two positional words.<br>Messages print as `splice: ...` on stdout. Exits 0 when signed in, 1 otherwise. | [LoginCommand.kt](../../features/setup/src/main/kotlin/splice/setup/auth/LoginCommand.kt); [CliSignIn.kt](../../features/setup/src/main/kotlin/splice/setup/auth/CliSignIn.kt); [CommandSignIn.kt](../../features/setup/src/main/kotlin/splice/setup/auth/CommandSignIn.kt); [ClaudeCliSignIn.kt](../../features/setup/src/main/kotlin/splice/setup/auth/ClaudeCliSignIn.kt); [Command.kt](../../app/src/main/kotlin/splice/app/cli/Command.kt) |
| `splice login <server> [--key-stdin]` | A word starting with `http://` or `https://` is a team server, not a head.<br>**Default sign-in:** splice reads the server's open `GET <server>/server/signin` and opens your identity provider's sign-in, using PKCE with a loopback callback on a free port; the URL always prints too. It sends the code to `POST <server>/server/signin/token`, and the server issues this device a key. It prints `✓ signed in to <origin> as <person> on this device (<device>)` and a `splice remote add <origin>/<command>` line.<br>**`--key-stdin`:** reads one line from stdin, a key the server's operator issued. splice keeps it only if `GET <server>/server/profile` accepts it, then prints `✓ kept <person>'s key <prefix> for <origin> on this laptop`.<br>**Storage:** the key goes in `<state>/server-logins/<scheme>-<host>_<port>.key` (0600, the key only), next to a `.json` record of device name, person, key prefix and expiry.<br>`--key-stdin` with a head, or `--label` with a server, is refused with `splice: <sentence>` on stderr, exit 1. A server refusal prints `splice login: <reason>` on stderr and exits 1. Exits 0 when signed in. See [The laptop side](team-server-mode.md#the-laptop-side). | [Command.kt](../../app/src/main/kotlin/splice/app/cli/Command.kt); [ServerLogin.kt](../../features/share/src/main/kotlin/splice/share/command/ServerLogin.kt); [ServerLogins.kt](../../features/share/src/main/kotlin/splice/share/server/ServerLogins.kt); [ServerSignins.kt](../../features/share/src/main/kotlin/splice/share/server/ServerSignins.kt); [ServerProfile.kt](../../core/src/main/kotlin/splice/core/server/ServerProfile.kt) |
| `splice logout <server>` | Exactly one word; anything else exits 2. It deletes this laptop's key file for that server and clears the person, prefix and expiry from its record. The device name stays, so signing in again keeps it. The server is not asked to revoke anything. Prints `✓ signed out of <origin> (<person>): this laptop holds no key for it now`, or `not signed in to <origin> on this laptop`; both exit 0. A word that is not an http(s) address prints `splice logout: <word> is not a server address, as in https://ai.team.example` on stderr and exits 1. | [ServerLogin.kt](../../features/share/src/main/kotlin/splice/share/command/ServerLogin.kt); [ServerLogins.kt](../../features/share/src/main/kotlin/splice/share/server/ServerLogins.kt) |
| `splice key set <ENV_NAME> [--value V or --stdin]`; `splice key list`; `splice key unset <ENV_NAME>` | Provider API keys, stored by environment-variable name in `keys.toml` (0600). The file sits next to `$SPLICE_CONFIG` when that is set, else at `$XDG_CONFIG_HOME/splice/keys.toml`, else at `~/.config/splice/keys.toml`.<br>**`set`:** prompts with a masked `API key: ` by default, which needs a terminal. `--stdin` reads stdin to the end and trims it. `--value V` takes the argument, which shows in `ps` and shell history. An empty key stores nothing. Prints `<ENV> stored to <path> (0600).` Running daemons use the key from the next request; only a provider that could not list its models at start needs `splice restart`.<br>**`list`:** prints `<ENV> = stored` per name, sorted, or `no keys stored (<path>)`.<br>**`unset`:** prints `<ENV> removed from <path>` or `<ENV> was not stored`.<br>A name starting with `-`, an extra word or an unknown sub-verb prints the usage on stderr. Errors print `splice key <verb>: ...` on stderr. Exits 0 on success, 1 otherwise, usage errors included. This is not `splice server key`. | [KeyCommand.kt](../../features/setup/src/main/kotlin/splice/setup/auth/KeyCommand.kt); [KeyStore.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/KeyStore.kt) |
| `splice rotate-key` | No arguments; any word exits 2. It starts the daemon if none answers, then calls `POST /api/mgmt-key/rotate` with `<state>/mgmt-key` as the bearer and a 30 s limit. The daemon replaces the management key, the turn key made from it, the turn-key header file and the MCP access key, and splice prints what changed.<br>Sessions launched with the key helper pick up the new turn key on their next request. Sessions launched earlier need `splice sessions relaunch`. The console signs in again with `splice console`.<br>**Failure:** prints `splice: <why>. The management key was not replaced.` on stdout and exits 1. Causes include: the daemon could not be started; there is no key or it can't be read; no answer; HTTP 404 (an older daemon: `splice restart`, then retry); HTTP 401 (the key file changed after the daemon started).<br>If the connection drops after sending, splice reads the key file again and reports success if it changed. Exits 0 on success. This is not `splice desktop rotate-key`, and not a team server's keys. | [RotateKeyCommand.kt](../../features/setup/src/main/kotlin/splice/setup/auth/RotateKeyCommand.kt); [StatePaths.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/StatePaths.kt) |

### `splice accounts`

`splice accounts` shows which providers and accounts can serve a turn right now, and which models they can serve. It reads the running daemon; it never starts one.

```bash
splice accounts
splice accounts --available
splice accounts --json
```

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice accounts [--available] [--json]` | Each flag at most once, in any order, and no other word; anything else prints the verb list on stderr and exits 2.<br>**Default:** an aligned table with the columns `PROVIDER STATUS ACCOUNTS READY MODELS NOTE`. `PROVIDER` is the gateway provider's name. `ACCOUNTS` is `<open>/<total>`. `READY MODELS` lists up to three models, then `(+N more)`, or `-`. `NOTE` is the provider's `reason` sentence. With no providers it prints `no logged-in providers configured (run 'splice setup' or 'splice console')`.<br>**`--available`:** keeps only providers whose status is `available` or `partial`, and within each only the accounts that can serve. With nothing left it prints `no providers currently available`, followed by `(earliest reset: <local time>)` when a reset is known.<br>**`--json`:** prints one line of the [account availability JSON](#account-availability-json), filtered the same way when `--available` is also given. A filtered report has an empty `unavailable_providers`.<br>**Exit codes:** 0 when the daemon answered. 1 with `splice: the daemon gave no account availability; `splice status` says whether it is running` when there is no management key, the daemon does not answer within 1.5 s, or it answers with an error or a body that cannot be read. | [AccountsCommand.kt](../../features/accounts/src/main/kotlin/splice/accounts/command/AccountsCommand.kt); [AvailabilitySummaryText.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AvailabilitySummaryText.kt) |

The CLI calls `GET /api/accounts/availability` on `127.0.0.1:<control port>` with the management key. A daemon that answers 404 (one older than the route) or 503 (its gateway has not opened yet) gives no availability. The same read feeds the `Providers:` footer of `splice session list` and the pre-launch check of `splice launch claude`. [DaemonAvailabilitySource.kt](../../features/accounts/src/main/kotlin/splice/accounts/command/DaemonAvailabilitySource.kt)

### `splice launch claude`

`splice launch` takes a target. `claude` starts Claude Code on splice's door, side by side with your default `claude`; `claude-desktop` is described in [Side-by-side Desktop](#side-by-side-desktop-splice-launch-claude-desktop). A missing or unknown target prints `usage: splice launch <usage>` on stderr and exits 2. [LaunchCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/launch/LaunchCommand.kt)

**Where the flags are read.** The installed `splice` command hands `launch claude …` to the jar, where the seat launcher reads the flags below and passes every word it does not know to Claude Code. The `claude-splice` link does not go through the jar: it starts Claude Code on the door directly, so it reads none of these flags except `--profile`. [splice-launch](../../app/src/main/dist/bin/splice-launch)

```bash
splice launch claude --name review --work-dir ~/src/app --detach --json \
  --brief "Read the open pull request and list risks."
```

| Flag | Effect |
|---|---|
| `--name <seat>` | The seat name, which is also the peer name. It is a letter or digit followed by up to 63 letters, digits, `.`, `_` or `-`. Without it splice names the seat `<folder>-<6 hex digits>`, where `<folder>` is the working folder's name lowercased, with every run of other characters turned into `-`, trimmed of `-` at the ends, cut to 24 characters, or `claude` when nothing is left. |
| `--cwd <dir>`, `--work-dir <dir>` | The working folder, made absolute. The two names are one flag: giving both is a repeat. Default: the current folder. |
| `--model <model>` | The model to start on. It is also the model the availability check tests. It is not added to Claude Code's words when they already carry `--model`. |
| `--profile <name>` | A launch profile from `splice.toml`. The name must be configured, or splice prints which profiles exist (or how to add `[launch.profiles.<name>]`) and exits 1. The launch gets `SPLICE_LAUNCH_PROFILE=<name>` and `--profile <name>` ahead of the other words. |
| `--detach` | Starts the seat in the background and prints its summary instead of attaching your terminal. |
| `--brief <text>` | The opening message. From your terminal it becomes Claude Code's opening prompt (after `--` when it starts with `-`). From a caller that is itself a peer (`SPLICE_PEER_KEY_FILE` or `SPLICE_PEER_NAME` is set), splice starts the seat in the background and sends the text as that peer through `POST /api/peers/self/send`, trying 20 times 250 ms apart while the new seat's peer attaches. Without `--detach` it then attaches. |
| `--json` | With `--detach` only. Prints the summary as one JSON line. |
| `--direct` | Skips seatd and runs the shim in this terminal as `claude-splice`, returning Claude Code's exit code. It cannot be combined with `--name`, `--detach`, `--brief` or `--json`. |
| `--fail-if-exhausted` | Turns the availability warning into a refusal: exit 1 before anything starts. With `--json` it also prints `{"ok": false, "error", "availabilityWarning", "availableModels": [...]}`. |
| `--` | Ends splice's flags. Every word after it, and every word splice does not know, goes to Claude Code unchanged. |

Each valued flag also takes the `--flag=value` form. A repeated flag, an empty value, a bad seat name, `--json` without `--detach`, or `--direct` with a seat flag prints `splice launch: <reason>` and exits 2. [LaunchArgs.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/launch/LaunchArgs.kt)

**What happens, in order.** [ClaudeSeatLauncher.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/launch/ClaudeSeatLauncher.kt)

1. **Profile.** An unknown `--profile` exits 1.
2. **Shim.** A missing `<share>/splice-launch` prints `splice: launch shim not found at <path> (run install.sh)` and exits 1.
3. **Availability.** splice reads live availability as `splice accounts` does. When the daemon does not answer, there is no check. The target is `--model`, else the report's `default_model`. A target that belongs to an `exhausted` provider, or that a `partial` provider holds, prints `splice launch: warning: model '<target>' (<provider>) is currently exhausted: <reason>; <suggestion>` on stderr, where the suggestion names up to three models that can serve and a `try --model <model>`. With no target, splice warns only when no provider can serve at all. The launch goes on unless you passed `--fail-if-exhausted`. [LaunchAvailabilityCheck.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/LaunchAvailabilityCheck.kt)
4. **Seat or direct.** `--direct` starts here. With no seatd, a plain launch starts here with a notice, retaining tmux pane control. `--name`, `--detach`, `--brief` and `--json` need seatd.
5. **Seat start.** The seat runs with `SPLICE_HEAD=claude-splice` and `SPLICE_PEER_NAME=<seat>`, so the session attaches as the peer named after the seat. When the `claude` on your `PATH` is splice's own link, seatd starts its `claude` profile; otherwise it starts the shim directly.
6. **Attach or report.** Without `--detach` your terminal attaches to the seat and the exit code is seatd's. With `--detach` splice prints the summary and exits 0, or 1 when a peer brief could not be delivered (`splice launch: peer brief failed: <reason>; retry with 'splice peer send <seat> <text>'`). A seatd failure exits with seatd's own code, or 1.

The detached text summary is one line; the bracketed fields appear only when they apply:

```text
seat=review peer=review(attached|attaching|unavailable) workDir=/home/alice/src/app [model=…] [pid=…] [brief=prompt|peer|failed]
```

The detached `--json` summary:

```json
{
  "ok": true,
  "seat": "review",
  "peer": "review",
  "peerAttached": false,
  "workDir": "/home/alice/src/app",
  "model": "claude-codex--gpt-6.2-sol",
  "profile": "review",
  "pid": 48211,
  "briefSent": true,
  "briefChannel": "prompt",
  "briefMsgId": "…",
  "briefError": "…",
  "peerWarning": "…",
  "availabilityWarning": "…",
  "availableModels": ["…"]
}
```

`model`, `profile` and `pid` appear when known. The brief fields appear only with `--brief`: `briefChannel` is `prompt` or `peer`, `briefMsgId` comes with a delivered peer brief, and `briefError` with a failed one, which also makes `ok` false. `peerWarning` says why the peer's state could not be read. `availabilityWarning` and `availableModels` appear when step 3 warned. [LaunchOutput.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/launch/LaunchOutput.kt)

### Side-by-side Desktop: `splice launch claude-desktop`

```bash
splice launch claude-desktop [args...]
```

Starts a second, isolated Claude Desktop named "Claude (Splice)" on splice's door, leaving your own Desktop and its claude.ai login alone. Arguments are passed to the Desktop executable; splice reads none of them. See [Keep a separate Claude (Splice) app](claude-desktop.md#keep-a-separate-claude-splice-app).

1. **seatd.** When missing, the launcher names the Code-tab limitations. It still opens Desktop and never downloads anything.
2. **Daemon.** Makes sure the daemon is running on the control port. A terminal gets *Retry*, *Launch terminal claude instead* (runs `splice launch claude`) or *Cancel*. Cancel, or no terminal, exits 1.
3. **Desktop executable.** On macOS it looks for `/Applications/Claude.app` or `~/Applications/Claude.app`. On Linux it looks for `claude-desktop` on `PATH`, then `/usr/bin`, `/usr/local/bin` and `/opt/Claude`. If none is found, the same kind of menu appears; no terminal exits 1.
4. **Profile.** Prepares `$XDG_CONFIG_HOME/claude-splice` (default `~/.config/claude-splice`) on Linux, or `~/Library/Application Support/claude-splice` on macOS. It creates the Desktop key if needed, marks the Desktop door **on**, lays the `<state>/desktop-*` programs, writes splice's configuration into that profile only, and asks the daemon to republish (`POST /api/desktop/publish`, best effort, 3 s timeout). On a terminal it then offers the managed-settings install.
5. **Launch.** Starts Desktop and returns 0 without waiting. On Linux it adds `--class=ai.torad.claude-splice` and sets `XDG_CONFIG_HOME=<profile>`, `CHROME_DESKTOP=ai.torad.claude-splice.desktop` and `CLAUDE_SPLICE_DESKTOP=1`. On macOS it adds `--user-data-dir=<profile>/Claude-3p` and sets `CLAUDE_SPLICE_DESKTOP=1`. It prints `splice: launching Claude (Splice) on <door> (profile <dir>)`.

Any word after `splice launch` other than `claude` or `claude-desktop` prints usage and exits 2. Source: [LaunchCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/launch/LaunchCommand.kt), [SideBySideDesktop.kt](../../features/setup/src/main/kotlin/splice/setup/beside/SideBySideDesktop.kt), [SideBySideRecovery.kt](../../features/setup/src/main/kotlin/splice/setup/beside/SideBySideRecovery.kt).

### `splice session`

`splice session` lists and controls the seats seatd runs for splice, by seat name, without your typing `seatd` yourself. splice runs the `seatd` this machine runs: the first on your `PATH` or in the bin folder, which is your own install when you have one, and otherwise splice's own copy. Every part of splice asks the same place, so `splice doctor`, the console, `splice session` and the Desktop launchers agree on which `seatd` that is ([Your own seatd](claude-desktop.md#your-own-seatd)). [SessionCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/seat/SessionCommand.kt); [SeatdOnMachine.kt](../../integrations/storage/src/main/kotlin/splice/storage/install/SeatdOnMachine.kt)

```bash
splice session list
splice session read review --since 3f9a…
splice session stop review --json
```

| Invocation | Arguments, defaults and effect |
|---|---|
| `splice session list [--json]` | Every seat, from `seatd list`. Text: the columns `SEAT STATUS PID MODEL WORKDIR` (`-` for an unknown value), or `no active sessions`, then a blank line and a `Providers: available: … \| exhausted: … \| unavailable: …` footer when the daemon gave availability. An available provider shows its first ready model and `[partial]` when partial; an unavailable one shows `(resets <local time>)` when a reset is known.<br>`--json`: `{"ok": true, "sessions": [{"seat", "status", "workDir"?, "model"?, "pid"?}], "availability"?}`, where `availability` is the [account availability JSON](#account-availability-json). |
| `splice session read <name> [--since <hash>] [--capture] [--json]`; `splice session screen …` | `screen` is the same verb. Reads the seat's status, then its terminal screen. `--since <hash>` returns `(unchanged)` instead of the screen when the screen still has that hash. `--capture` returns seatd's captured text of the seat instead of its current screen frame, and cannot be combined with `--since` (exit 2).<br>Text: a header line `seat=<name> status=<status> [pid=…] [hash=…] [model=…] [workDir=…]`, then the screen or `(unchanged)`.<br>`--json`: `{"ok": true, "seat", "status", "pid"?, "exited", "workDir"?, "model"?, "hash"?, "unchanged", "mode": "screen"\|"capture", "screen"?}`. |
| `splice session stop <name> [--json]` | Stops the seat, then revokes the peer of the same name with `DELETE /api/peers/{name}`. Text: `stopped <name> (peer revoked)`, or `stopped <name>` when there was no such peer. When the revoke could not run, it also prints `splice session: peer revoke skipped (<reason>)` on stderr.<br>`--json`: `{"ok": true, "seat", "stopped": true, "peerRevoked", "peerWarning"?}`. |
| `splice session resume <name> [--session <id>] [--attach] [--json]` | Asks seatd to resume the seat, on the Claude Code session `--session <id>` names when you give one. `--attach` then attaches your terminal and prints nothing of its own. `--json` cannot be combined with `--attach` (exit 2).<br>Text: `resumed <name> (peer attached)`, `resumed <name> (peer attaching)` or `resumed <name>`; a peer state that could not be read adds `splice session: peer status unavailable (<reason>)` on stderr.<br>`--json`: `{"ok": true, "seat", "resumed": true, "pid"?, "sessionId"?, "workDir"?, "peerAttached", "peerSocket"?, "peerWarning"?}`. |

A seat's status is `exited` when its process ended, otherwise the activity seatd reports, otherwise `running`. Valued flags also take `--flag=value`.

**Exit codes.** 0 on success. 2 with `usage: splice session <usage>` on stderr for a missing or unknown verb, a missing or extra name, an unknown or repeated flag, or an empty value, and 2 for the two refused combinations above. 1 with `splice session: seatd is not installed, and this command works through it. Install it with splice setup --update.` when no seatd is found. A seatd failure prints `splice session: <reason>` and exits with seatd's code, or 1. [SessionReadResume.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/seat/SessionReadResume.kt); [SessionFormatting.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/seat/SessionFormatting.kt); [SessionFlagParser.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/seat/SessionFlagParser.kt)

### Claude Desktop: `splice desktop`

`splice desktop` sets up an isolated **Claude (Splice)** gateway app beside your regular Desktop, or, with `--replace-default`, puts all of Claude Desktop (Chat, Cowork and the Code tab) on splice's door directly; either way `off` takes it back off. It also reports what is set up. `on`, `off`, `rotate-key` and the bare or `--json` status ask the running daemon through the management key on disk, and start the daemon if none is running. `credential`, `launch`, `acp` and `wrapper` work without a daemon. See [Claude Desktop on splice](claude-desktop.md#claude-desktop-on-splice).

```bash
splice desktop                    # status in words
splice desktop --json             # the same as JSON
splice desktop on --model claude-opus-5-5 --yes      # isolated Claude (Splice) app; --yes is a no-op here
splice desktop on --replace-default --model claude-opus-5-5 --yes
splice desktop on --door devbox.lan                    # Claude (Splice) on another machine's door
splice desktop off
splice desktop wrapper --check
```

| Invocation | Arguments, defaults and effect | Source |
| --- | --- | --- |
| `splice desktop [--json]` | Reads `GET /api/desktop`. Text lists, in order: Desktop's mode (plus a "quit and reopen" note when Desktop hasn't read the latest change), the door address, the default model, the models, the providers left out with their reasons, each feature in the current mode (`standard` unless Desktop is in `app` or `side_by_side` mode), and the last turn sent. `--json` prints the daemon's body unchanged. No other word is accepted. | [DoorVerbs.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DoorVerbs.kt); [DesktopSaid.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopSaid.kt); [DesktopService.kt](../../features/desktop/src/main/kotlin/splice/desktop/DesktopService.kt) |
| `splice desktop on [--model <id>] [--replace-default] [--yes]` | `--yes` may appear anywhere. `--model` takes one value: a served selector, or the ID Desktop lists a model under. The command checks its arguments, then the seatd choice (below). By default it then applies the isolated Claude (Splice) gateway profile with no further question. With `--replace-default` it asks for confirmation first: it says what putting your default Claude Desktop on splice costs, then asks `Put your default Claude Desktop on splice? [y/N]`. A "no" prints `nothing was changed.` and exits 1. With no terminal and no `--yes`, `--replace-default` refuses and exits 1. On success it sends `POST /api/desktop/on`, prints `splice: <said>.` and `splice: a session starts on <model> (<rule>).`, installs or merges the Code-tab wrapper automatically (below), and runs the agy readiness check when `agy` is on `PATH`. The starting model is the `--model` you named, otherwise the model chosen last time if the door still serves it, otherwise the pinned model of the first provider in the door. | [DesktopCommand.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopCommand.kt); [DesktopOnRecovery.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopOnRecovery.kt); [DesktopSwitch.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSwitch.kt); [StartingModel.kt](../../features/desktop/src/main/kotlin/splice/desktop/catalog/StartingModel.kt) |
| `splice desktop on --door <address> [--model <id>] [--yes]` | Puts the isolated Claude (Splice) profile on the door of a machine on an older build that still shares; the regular Claude Desktop is not touched. `<address>` is read as `splice remote add` reads one: no scheme means `http://`, no port over http means port 3097, and the path is empty or `/door`. Anything else prints `splice desktop: <address> is not the address of a machine's door …` and exits 1. With `--replace-default` it prints why the two don't go together and exits 1. Before the seatd choice it asks `GET <door>/launch`; a refusal prints `splice desktop: <why>; nothing was changed` and exits 1. The daemon then reads `GET <door>/v1/models`, points the profile at `http://127.0.0.1:<control_port>/remote-door`, writes that door's models (`--model` or the model its sessions start on first), and records `remote_door` in `<state>/desktop.json`. `splice desktop on` without `--door` puts the profile back on this machine's door; `off` forgets the other door. | [DesktopCommand.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopCommand.kt); [ShareAddress.kt](../../features/share/src/main/kotlin/splice/share/client/ShareAddress.kt); [RemoteDoorOn.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/RemoteDoorOn.kt); [RemoteDoorRelay.kt](../../features/desktop/src/main/kotlin/splice/desktop/RemoteDoorRelay.kt) |
| `splice desktop off` | No arguments. `POST /api/desktop/off`: takes splice's configuration out of Desktop's library and closes the door to the Desktop key. For a door an older splice opened through Desktop's environment variables, it names the variables to remove. Prints `splice: <said>.` | [DesktopSwitch.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSwitch.kt) |
| `splice desktop rotate-key` | No arguments. `POST /api/desktop/rotate-key`: replaces the Desktop key, and the old one is refused from then on. The credential helper gives Claude Desktop or Claude (Splice) the new key within five minutes. | [DesktopSwitch.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSwitch.kt) |
| `splice desktop credential` | Internal: Desktop's `inferenceCredentialHelper`. No arguments, no daemon. Prints the key from `<state>/desktop-key` on one line and exits 0, creating a key if none exists. When stdout is a terminal it prints no key and exits 1. | [DesktopCredential.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopCredential.kt) |
| `splice desktop launch [--state-dir DIR] <command> [args...]` | Internal Code-tab process wrapper. `--state-dir DIR` is recognised only as the first two words. With no command it prints usage and exits 2. When `ANTHROPIC_BEDROCK_MANTLE_BASE_URL` points at this machine's door, the Desktop key goes in `AWS_BEARER_TOKEN_BEDROCK`. When `ANTHROPIC_BASE_URL` does, it goes in the variable `CLAUDE_CODE_HOST_AUTH_ENV_VAR` names (`ANTHROPIC_AUTH_TOKEN` or `ANTHROPIC_API_KEY`; default `ANTHROPIC_AUTH_TOKEN`). A door URL here is `127.0.0.1`, `localhost` or `[::1]` on the control port at `/door`, `/desktop` or `/remote-door` (the relay to another machine's door). Any other launch gets no splice key. Variables a side-by-side Desktop set are removed. A Code session using `--input-format stream-json` or a `claude-antigravity--` model runs in the switching pipe. Gemini uses `seatd-pipe --agy` without injecting a gateway key. A `local-agent` project host always runs the original program. Anything else runs directly and exits with the child's code, or 127 if the program cannot start. On Linux, a process carrying the no-new-privileges bit re-runs itself through `systemd-run --user --pipe --wait --quiet --collect --same-dir` when a user bus is reachable. | [DesktopLaunch.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopLaunch.kt); [DesktopLaunchEnv.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopLaunchEnv.kt); [PrivilegeEscape.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/PrivilegeEscape.kt); [EscapedLaunch.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/EscapedLaunch.kt) |
| `splice desktop code-pipe` | Internal: prints the current seatd-pipe path, repairing a missing installation only with prior consent or `SPLICE_SEATD=yes`. Diagnostics go to stderr. | [DesktopGeminiPipe.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopGeminiPipe.kt) |
| `splice desktop acp --harness <id> [claude args...]` | Internal stream-JSON bridge for a local ACP program. There is no default agy command. `--harness <id>` must come first and must name an ACP harness declared in `splice.toml`. An unknown ID or an unreadable `splice.toml` exits 2. The remaining words are read as Claude Code arguments (see "Desktop bridge argv"). | [DesktopAcpCommand.kt](../../features/setup/src/main/kotlin/splice/setup/acp/DesktopAcpCommand.kt) |
| `splice desktop wrapper [--print \| --check \| --install]` | Reads Claude Code's managed settings: `/etc/claude-code`, `/Library/Application Support/ClaudeCode` on macOS, or `C:\Program Files\ClaudeCode` on Windows, as `managed-settings.json` plus `managed-settings.d/*.json`. It never writes them except with `--install`. The wanted keys are `processWrapper` set to `<state>/desktop-launch` and `"parentSettingsBehavior": "merge"`. `--print` (the default) prints the wanted keys as JSON, what it found, and, when a key is wrong, the files to edit or the commands that create the main file. Always exits 0. `--check` prints the same as `splice:` lines and exits 0 only when `<state>/desktop-launch` exists and the merged files name it as `processWrapper`; otherwise 1. Any other argument prints usage and exits 2. | [DesktopWrapper.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DesktopWrapper.kt); [WrapperSettings.kt](../../features/setup/src/main/kotlin/splice/setup/capability/WrapperSettings.kt); [ManagedSettings.kt](../../integrations/claude-code/src/main/kotlin/splice/client/ManagedSettings.kt) |

**`--install` writes the two keys and keeps every other key.**
- If both keys are already right, it prints that and exits 0.
- If the main file is readable, it merges the two keys into it after a timestamped backup `<file>.splice-backup-YYYYMMDD-HHMMSS-<id>` (UTC, and an id of its own).
- If the main file is missing, it creates it.
- If the main file cannot be read, or a drop-in overrides splice's keys, it writes `managed-settings.d/99-splice.json` instead. That fallback only happens when the `managed-settings.d` folder exists; otherwise it prints the manual steps.
- It writes directly when it can. Otherwise, on Linux and macOS, it runs `sudo sh -c 'mkdir -p … && install -m 0644 …'` on a staged copy in the state folder. On Windows it prints the manual steps.
- Exit 0 when installed; 1 when it needs a manual step or fails, after printing the commands to run. Source: [ManagedSettingsInstaller.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/ManagedSettingsInstaller.kt), [ManagedSettingsTypes.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/ManagedSettingsTypes.kt).

**Optional seatd.** With no recorded answer, `splice desktop on` offers **Install seatd** (Enter), **Go on without seatd** or **Stop**. The answer is saved in `<state>/seatd.json`. On a terminal, `splice setup --update` revisits a no. Without a terminal, seatd installs by default unless you declined. Use `SPLICE_SEATD=yes` or `no` to override the saved choice. A failed download with no usable copy offers **Try again**, **Go on without seatd** or **Stop**. `--yes` answers only the Desktop question.

**Refusals from the daemon.**
- When the daemon refuses because a managed configuration controls Desktop (including side-by-side profiles), a terminal gets a menu: *Use terminal splice launch claude*, *Show blocking path*.
- When no provider is in the door, the menu offers *Connect a provider now (splice setup)*.
- Off a terminal, or for any other refusal, it exits 1 after `splice desktop: <reason>; nothing was changed`.

**Code-tab wrapper install.** After `on` enables Desktop (and before launching side-by-side via `splice launch claude-desktop`), splice automatically installs or merges `processWrapper` and `parentSettingsBehavior: "merge"` into Claude Code's managed settings (backing up any existing file first, writing directly when writable, or using `sudo` on a terminal). If privileges are unavailable or installation fails, it prints the exact manual commands including `splice desktop wrapper --install`. Source: [SetupManagedPolicy.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupManagedPolicy.kt), [ManagedSettingsInstaller.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/ManagedSettingsInstaller.kt).

**Exit codes.**

| Code | When |
| --- | --- |
| 0 | Done |
| 1 | Stop, invalid `SPLICE_SEATD`, the daemon refused, or couldn't be reached or started; no management key; an unknown word after `desktop` or a wrong `on` form (`splice desktop: usage: …`); confirmation declined or impossible |
| 4 | No terminal to answer after a failed seatd install. Run again with `SPLICE_SEATD=no` to skip it. |
| 2 | `launch` with no command, a bad `wrapper` flag, or `acp --harness` with an unknown ID |
| 127 | The `launch` program could not be started |

- An HTTP 404 from the daemon prints `the daemon that is running is older than this splice; run splice restart`.
- While the daemon answers 503 (door still opening), the command asks again every 250 ms for up to 30 s. Reads time out after 15 s, acts after 30 s. Source: [DoorClient.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DoorClient.kt), [DoorOpening.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DoorOpening.kt).
- Any `-h` or `--help` before `--`, anywhere in the argv (including `launch` and `acp` tails), prints `usage: splice desktop …` and exits 0.

**`splice desktop --json` shape** (`GET /api/desktop`):

```json
{
  "on": true,
  "mode": "app",
  "mode_said": "on: all of Claude Desktop (Chat, Cowork and the Code tab) runs on splice",
  "other": null,
  "relaunched": true,
  "door": "http://127.0.0.1:3096/door",
  "default_model": "claude-opus-5-5",
  "models": [
    { "model": "claude-opus-5-5", "label": "Claude Opus 5.5", "provider": "claude" }
  ],
  "picker": [ { "id": "claude-opus-5-5", "label": "Claude Opus 5.5" } ],
  "picker_current": true,
  "mcp_servers": ["ast-grep", "exa"],
  "mcp_servers_loaded": true,
  "left_out": [ { "provider": "grok", "reason": "not signed in" } ],
  "features": [ { "name": "fast mode", "mode": "app", "state": "unavailable", "reason": "Claude Desktop turns fast mode off in third-party mode" } ],
  "last_turn": { "at": "2026-11-29T15:04:05Z", "session_id": "…", "provider": "claude", "model_asked": "claude-opus-5-5", "model": "claude-opus-5-5" }
}
```

- `mode` is `off`, `standard` (the older Code-tab-only door), `app` or `other`.
- `other` names the configuration that controls Desktop instead of splice's; it is `null` otherwise.
- `relaunched`, `picker_current`, `mcp_servers` and `mcp_servers_loaded` are `null` outside app mode.
- `mcp_servers` names the MCP servers in Desktop's own file. `mcp_servers_loaded` is `false` while they changed since Desktop last started, so it needs reopening.
- `default_model` is `null` with no provider in the door.
- `features` lists every feature for both modes. Each `state` is `works`, `partly`, `unavailable` or `unknown`, and `reason` may be `null`.
- `last_turn` is `null` before the first turn.

**Desktop bridge argv.**
- Under `splice desktop launch`, the pipe reads the last value given to `--model`, `--session-id` (falling back to `--resume`) and `--input-format`. Each flag accepts `--flag=value` or `--flag value`; a value that starts with `-` doesn't count.
- `--input-format stream-json`, or a `--model` that starts with `claude-antigravity--`, runs the session in the switching pipe. None of these flags is required.
- A live switch rewrites `--model` and `--resume`, and drops `--session-id`, `--fork-session`, `--continue` and `-c`.
- The explicit local ACP translator reads `--model`, `--resume`, `--session-id`, `--permission-mode` (default `default`), `--effort`, `--add-dir` (repeatable; takes every following argument up to the next flag) and the launcher's `--stands-in-for <path>`. The reported Claude Code version comes from a semver segment of that path, otherwise splice's own version. Valued flags accept the `=` form.
- Its MCP setup notices `--strict-mcp-config`. It ignores every other Claude Code flag.
- Sources: [ClaudeLine.kt](../../features/desktop/src/main/kotlin/splice/desktop/pipe/ClaudeLine.kt), [ClaudeArgs.kt](../../integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/ClaudeArgs.kt).

### The `claude` lane: `splice claude`

`splice claude` puts the terminal's `claude` on splice's door (the Splice gateway). It also clears the old commands an earlier release linked and checks how Claude Code starts on this machine. Every verb asks the running daemon, starting it if needed. See [`claude` on splice's door](door-and-launchers.md#claude-on-splices-door) and [Clear old commands](door-and-launchers.md#clear-old-commands).

| Invocation | Arguments, defaults and effect | Source |
| --- | --- | --- |
| `splice claude [--json]` | Reads `GET /api/claude`. On the door, text prints the door address, `Starts on: <model>`, the gateway's model list, the providers left out, and whose `/login` sessions get. The model list is what each provider's Gateway serving mode lets through: by default (`latest`) the newest model of each family plus any model the provider pins, slots or declares by hand; see [`/api/gateway`](#gateway-model-serving). A model left off the list still runs when a request names it. Off the door it prints that `claude` uses your own Claude login, then the gateway's models. `--json` prints the body unchanged. With no choice made, the lane is `head` when `splice.toml` has a head whose command is `claude`, or a remote `claude`; otherwise `door`. | [ClaudeCommand.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeCommand.kt); [ClaudeSaid.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeSaid.kt); [ClaudeLaneRecord.kt](../../features/desktop/src/main/kotlin/splice/desktop/lane/ClaudeLaneRecord.kt); [ClaudeLaneLook.kt](../../features/desktop/src/main/kotlin/splice/desktop/lane/ClaudeLaneLook.kt) |
| `splice claude use [<path>]` | Choose the Claude Code executable for an existing wrap, without changing lanes. Without a path, lists the programs found and asks; unattended, exits 4 and names the option. A missing program and Splice's own launcher are not accepted. | [ClaudeOffSplice.kt](../../features/launch/src/main/kotlin/splice/launch/install/ClaudeOffSplice.kt) |
| `splice claude unwrap [<path>]` | Put `claude` back on Claude Code, optionally at an explicit path. Works without the daemon and when the old wrap record is missing. Running it twice leaves the native command alone. | [WrappedHead.kt](../../integrations/claude-code/src/main/kotlin/splice/client/wrap/WrappedHead.kt) |
| `splice claude door [--model <selector>]` | `POST /api/claude/door`. Records the `door` lane, and the selector when you name one. A selector the door doesn't serve is refused with nothing changed. Places splice's `/login` command in your Claude folder unless you already have your own there. If plain `claude` isn't yet linked to splice, it links it the way `POST /api/claude-head/wrap` does, for the shell whose PATH the command sends: with no `claude` in the install's bin folder (`~/.local/bin`), the `claude` that PATH runs is linked there, and unwrapping removes that link again. A move that cannot link `claude` is refused with exit 1 and nothing changed, each refusal with what to change: no Claude Code on PATH, a real file rather than a link at `~/.local/bin/claude`, or a shell that would not reach the link (another `claude` earlier on PATH, or the bin folder not on PATH). A linked `claude` is said with where it is and the Claude Code it starts. Prints `splice: <said>.` and `splice: a session starts on <model> (<rule>).` The starting model is the `--model` you named, otherwise the last one chosen if still served, otherwise the pinned model of the first signed-in provider (one using your Claude login first), otherwise the first provider in the door. | [DoorVerbs.kt](../../features/setup/src/main/kotlin/splice/setup/desktop/DoorVerbs.kt); [ClaudeLane.kt](../../features/desktop/src/main/kotlin/splice/desktop/lane/ClaudeLane.kt); [ClaudeLink.kt](../../app/src/main/kotlin/splice/app/control/ClaudeLink.kt); [StartingModel.kt](../../features/desktop/src/main/kotlin/splice/desktop/catalog/StartingModel.kt) |
| `splice claude retire <command-or-key>...`, `splice claude retire --all` | Names one or more old commands by command or key, or `--all` alone; no name may start with `-`. `POST /api/claude/retire`. Moves each old command's link and what splice placed in its Claude folder into a dated backup under `<state>/head-backups`, and records the retirement. Its provider stays in `splice.toml` and its models stay in `claude`'s list. An old command that a live session runs on is refused, with the sessions named; `--anyway` retires it and leaves the session running. Retiring the head that `claude` itself runs on moves `claude` to the door. `--all` retires every old command not already retired. Prints one `splice:` line per result. | [ClaudeRetire.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeRetire.kt); [HeadRetirement.kt](../../app/src/main/kotlin/splice/app/retire/HeadRetirement.kt) |
| `splice claude restore <command-or-key>...`, `splice claude restore --all` | Same argument forms. `POST /api/claude/restore` puts each retired old command back exactly as it was from its backup, and refuses one whose paths changed since; `--anyway` moves what changed into the backup's `replaced/` folder first and then restores. `--all` restores every retired old command. | [HeadRetirement.kt](../../app/src/main/kotlin/splice/app/retire/HeadRetirement.kt) |
| `splice claude check [--json]` | Read-only. Combines `GET /api/claude/heads` with files on disk. It lists every way Claude Code starts here: plain `claude`, each old command whose splice link is still in the bin folder, and every `#!` script of up to 64 KiB on `PATH` (outside splice's bin folder) that runs `claude` or claude-code-router. It also lists every settings or state file holding a model list: the Claude folders of splice's old commands, your `~/.claude`, each `CLAUDE_CONFIG_DIR` a launcher names, and the managed settings. Files are never edited. Text lines start with `splice:` and end with a verdict. | [ClaudeCheck.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeCheck.kt); [ClaudeStarts.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeStarts.kt); [ClaudeStartsRead.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeStartsRead.kt); [ClaudeLaunchers.kt](../../features/setup/src/main/kotlin/splice/setup/claude/ClaudeLaunchers.kt) |

**Exit codes.**

| Code | When |
| --- | --- |
| 0 | Done; for `retire` and `restore`, the daemon answered `"ok": true`; for `check`, both `one_way` and `one_list` hold |
| 1 | The daemon refused, or couldn't be reached or started; a usage error (`splice claude: usage: …`); `"ok": false` (an old command wasn't found, was live, or its backup couldn't be written); `check` found more than one way or list |

**`splice claude --json` shape** (`GET /api/claude`, door lane):

```json
{
  "lane": "door",
  "door": "http://127.0.0.1:3096/door",
  "window": 200000,
  "default_model": "claude-opus-5-5",
  "default_from": "the pinned model of claude, the first provider in the picker, Claude's own accounts first",
  "models": [ { "model": "claude-opus-5-5", "label": "Claude Opus 5.5", "provider": "claude" } ],
  "left_out": [ { "provider": "grok", "reason": "not signed in" } ],
  "providers": [ { "provider": "claude", "listed": true } ],
  "own_login": "/home/alice/.claude/commands/login.md"
}
```

- On the `head` lane, `default_model`, `default_from` and `own_login` are absent, and `left_out` leaves out providers that forward your Claude login.
- `default_model` is `null` with no provider in the door.
- `own_login` appears only when a `/login` of your own is in splice's way: the absolute path of your `commands/login.md`, or of `skills/login/SKILL.md`, in your Claude folder. splice leaves that file as it is.
- A `providers` row that is left out adds `reason`. A row may also carry `credential` (for `auth.kind = "command"`) and `last_error` (`status`, `at`, `message`).
- `heads` repeats `providers` for older scripts.

**`splice claude check --json` shape:**

```json
{
  "one_way": false,
  "one_list": true,
  "starts": [
    { "command": "claude", "kind": "claude", "path": "~/.local/bin/claude", "gateway": true, "gateway_list": true, "why": null },
    { "command": "claude-grok", "kind": "old_command", "path": "~/.local/bin/claude-grok", "gateway": true, "gateway_list": true, "why": null },
    { "command": "cc", "kind": "launcher", "path": "~/bin/cc", "gateway": false, "gateway_list": false, "why": "sets ANTHROPIC_BASE_URL" }
  ],
  "lists": [ { "path": "~/.claude/settings.json", "keys": ["availableModels"], "splice": false } ]
}
```

- `kind` is `claude`, `old_command` or `launcher`.
- `one_way` is true when every start goes through the gateway and no `head` start is left.
- `one_list` is true when every start gets the gateway's list and `lists` is empty.
- In `lists`, `splice` is true for a file in splice's own head folder (retiring that head removes it).
- `keys` names the model-list settings the file sets: `availableModels`, `enforceAvailableModels`, `modelPicker`, `modelOverrides`, and `env.<VAR>` for the model tier variables, `ANTHROPIC_SMALL_FAST_MODEL` and `ANTHROPIC_CUSTOM_MODEL_OPTION*`. In `.claude.json` it is `additionalModelOptionsCache`.

### Join another machine's gateway

| Command | What it does | Source |
| --- | --- | --- |
| `splice join <address> --key-stdin [--as <name>]` | Joins the gateway another of your machines runs ([server mode](team-server-mode.md)), with the device key that machine issued for this one. `<address>` is the server alone: no scheme means `http://`, and a path, query or user is refused. The key is one line on stdin and never an argument.<br>Splice asks `GET <address>/server/profile` with the key first. A gateway that can't be reached or refuses the key is named with the reason, nothing is written, and the exit is 1.<br>Then it writes `[join.<name>] url = "<address>"` to `splice.toml` and the key to `<state>/server-logins/<scheme>-<host>_<port>.key` (0600), the file `splice login <server>` uses, and restarts a running daemon. Without `--as` the name is the host's first label (`desk.lan` is `desk`). A name that a provider or another gateway has is refused.<br>Joining the same address again replaces the key and keeps the table.<br>**This build does not list the gateway's models on this machine yet**; it keeps the join and checks it. | [JoinCommand.kt](../../features/share/src/main/kotlin/splice/share/command/JoinCommand.kt) |
| `splice join` | Lists each joined gateway and whether it answers and takes this machine's key now. `splice status` and `splice doctor` say the same. | [JoinedGateways.kt](../../features/share/src/main/kotlin/splice/share/server/JoinedGateways.kt) |
| `splice join --leave <name>` | Removes the `[join.<name>]` table and the stored key, then restarts a running daemon. The key stays while a `[remote.<command>]` here still runs on the same server, and splice says so. It does not revoke the key: `splice server key revoke <prefix>` on the gateway does. | [JoinCommand.kt](../../features/share/src/main/kotlin/splice/share/command/JoinCommand.kt) |

`splice join` exits 0 when done, 1 when refused and 2 for a usage error.

### Coding harnesses: `splice harness`

`splice harness` lists the coding harnesses other than Claude Code that run on the gateway: OpenCode, Pi and Codex CLI. It only reads, and it answers with the daemon stopped. See [Other coding harnesses on the gateway](coding-harnesses.md).

| Invocation | Arguments, defaults and effect | Source |
| --- | --- | --- |
| `splice harness` | Prints the gateway's address for OpenAI clients, then one row per harness: its name, whether its command is on `PATH` (`installed` or `not installed`), the API it speaks, and the config file it reads on this machine, which follows `XDG_CONFIG_HOME`, `PI_CODING_AGENT_DIR` and `CODEX_HOME`. | [HarnessCommand.kt](../../features/setup/src/main/kotlin/splice/setup/harness/HarnessCommand.kt), [ClientHarness.kt](../../features/setup/src/main/kotlin/splice/setup/harness/ClientHarness.kt) |
| `splice harness <name>` | One harness (`opencode`, `pi`, `codex`): where its command was found, the gateway address that answers its API, its config file and whether it is there yet, the variable that moves it, the version its facts were read at, how its config names a gateway, and what is known not to work. | Same |
| `splice harness --json` | The same facts as one line of JSON: `gateway`, and `harnesses[]` with `id`, `title`, `installed` (the path; left out when the command is not on `PATH`), `api` (`chat-completions` or `responses`), `endpoint`, `config`, `config_exists`, `config_variable`, `tested`, `pointed`, `limits`. | Same |

**Exit codes.** 0 when it printed; 2 for a name it does not know (`splice: no harness is named ...`) or a line it cannot read (`usage: splice harness [--json] \| <name>`).

### Remote commands

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice remote [list]` | One line per `[remote.<command>]`: the command, its URL, `window N, pinned here` when a window is pinned, and its state. The state is `ready on <machine>'s door, N models` (from `GET <server>/door/launch`), the server's refusal, or, for a leftover per-command address, the `splice remote add <server>` that replaces it. Exits 0 with no remotes. | [RemoteList.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteList.kt) |
| `splice remote add <address> [--as <command>]` | An address without a scheme gets `http://`. Which form applies:<br>• **A server alone that this laptop holds a key for** (team server): every command its `GET /server/profile` lists is linked at `<server>/<command>` under the server's names. `--as` is ignored in this form. The profile's telemetry relay is kept, and splice says where telemetry goes from the next launch.<br>• **A server alone without a key** (a door an older build still shares): `http://` with no port gets `:3097`. splice checks `GET <server>/door/launch` and links `claude`, or the `--as` name, at `<server>/door`.<br>• **`<server>/door`:** the same, but `?auth=` and `?models=` are refused.<br>• **`<server>/<command>[?auth=<login>&models=a,b]` on a server you hold a key for:** checked against `GET <server>/` and linked under the server's command name, or `--as`.<br>• **`<server>/<command>` on a server with no key:** refused with the door's add line.<br>A name is refused if it isn't 1–64 characters of `A-Z a-z 0-9 . _ -` (starting with a letter or digit), is `splice`, is already a head here, or already points at another URL. `claude-splice` is reserved. Setup does not wrap plain `claude`. Unless it was already wrapped, use a free terminal command such as `--as claude-remote`. Adding the same address under the same name keeps its pinned window. Each command gets a launcher link, and a running daemon restarts. Exits 0 only if every command was kept and linked. | [RemoteCommand.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteCommand.kt); [RemoteAdd.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteAdd.kt); [RemoteNames.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteNames.kt); [ShareDirectory.kt](../../features/share/src/main/kotlin/splice/share/server/ShareDirectory.kt) |
| `splice remote refresh <server>` | The server alone; a path or query is refused. Needs a key for it (otherwise: `keep one first: splice login <server>`). Links the commands the profile lists that it did not list at the last add or refresh, and unlinks the commands linked from that server that it no longer lists. A command you removed yourself stays out while the server still offers it. Your local and other-machine commands are left alone. Prints `nothing changed: …` when nothing did, and restarts the daemon only after a change. | [RemoteRefresh.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteRefresh.kt) |
| `splice remote set <command> --window <tokens>\|server` | Takes exactly these three words. A positive whole number pins `window` on `[remote.<command>]`, and `server` removes the pin so the server's declared window applies. Anything else, or a command that is not a remote, is refused (exit 1). The daemon restarts only if the value changed. | [RemoteWindow.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteWindow.kt) |
| `splice remote remove <command>` | Removes the command's link and its `[remote.<command>]` entry, then restarts a running daemon. A name that is not a remote command is refused (exit 1). | [RemoteCommand.kt](../../features/share/src/main/kotlin/splice/share/command/RemoteCommand.kt) |

`splice remote` exits 0 when done, 1 when refused, and 2 for a usage error, which prints its usage line. A machine on this build no longer shares its door, so the keyless forms answer only for a machine on an older build that still shares; see [Use one machine's door from another](door-and-launchers.md#use-one-machines-door-from-another) and [The laptop side](team-server-mode.md#the-laptop-side).

## Status, diagnostics, and console controls

The daemon-backed verbs here (`usage`, `fallback`, `limit-reset`, `feed`, `wire`, `sessions relaunch`, console actions) read the management key from `<state>/mgmt-key` themselves and send it only in the `Authorization` header to `127.0.0.1`. Nothing prints a key. The state folder is `~/.splice/state` unless `[daemon] state_dir` or the environment moves it. The log folder is `logs/` beside it, so `~/.splice/logs` by default. [StatePaths.kt](../../integrations/storage/src/main/kotlin/splice/storage/config/StatePaths.kt)

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice status` | No arguments. Needs no daemon. It writes the starter `splice.toml` if none exists. It prints, in order:<br>1. `splice <version>`, then what its `/health` probe (400 ms) found: `daemon running on <port>` for this CLI's version, `daemon running <version> on <port>` for another, `daemon on <port> is slow to answer`, `something other than splice's daemon answers on <port>`, or `daemon stopped (starts on first launch)` when nothing listens. Next comes a Claude Code version warning if `/health` carries one.<br>2. What the gateway serves, read from the running daemon's `GET /api/gateway`. A table `provider  models  upstream`, one row per provider the gateway knows: served, left out, or one `splice.toml` declares that the gateway could not start. `models` is how many models the gateway serves from it (`-` when it serves none). Each row ends with one action:<br>- `ready`, or `ready in Claude Desktop` for a provider served only there, with `· <window> at 100%, resets <time>` when a plan window is full<br>- `left out: <reason>`, the gateway's own reason, which says what to do<br>- `not running: <reason>` for a provider the gateway could not start<br>- `runtime not answering on <endpoint>` for a local provider whose runtime is silent at the address it names<br>- `refusing every turn: <why>`<br>- `out of quota until <time>`<br>- `· N turns held until …`<br>No head is shown: no row, port, command or login of one. A gateway with no providers gets `not set up yet; connect a plan: splice setup`. When the daemon is stopped, slow, running another version (the fix is `splice restart`), or its answer cannot be read, the table is replaced by `what the gateway serves is unknown: <why>`; status never guesses it from `splice.toml`.<br>3. A `start` line: `` `claude`, then /model to pick a model `` (naming any provider served only in Claude Desktop), and, when the daemon is up, one `accounts` line per provider with several logins.<br>4. One `capability` line per declared capability, `on <providers>` for the providers whose gateway sessions it is on for, else `off`. When the daemon is up, a blank line and then one line per mode (door and `mcp` alike), read from `GET /api/modes`: `  mode  <name>  <on>  <kind>  <surface>[  not for <callers>][  not served: your MCP server '<server>' has the name]`. `<on>` is `on`, `on for <callers>` or `off`: what a session through the gateway gets, which is the mode's every-head value. `<surface>` is the tools' offered names, comma-separated; a request-lifecycle-only mode, which has no tools, shows `hooks: <moments>` instead (for example `hooks: session_start`). When the modes cannot be read the one line is `  modes  not readable: <why>`. [ModeLines.kt](../../features/setup/src/main/kotlin/splice/setup/status/ModeLines.kt)<br>5. The `config` path, the `jar` path, the price table in use, and a `console` line.<br>`NO_COLOR` turns colour off. Exits 0. A `splice.toml` that cannot be read exits 1 through the failure boundary. | [StatusCommand.kt](../../features/setup/src/main/kotlin/splice/setup/status/StatusCommand.kt); [StatusTable.kt](../../features/setup/src/main/kotlin/splice/setup/status/StatusTable.kt); [StatusExtras.kt](../../features/setup/src/main/kotlin/splice/setup/status/StatusExtras.kt) |
| `splice doctor [--live] [--json [--with-logs] [--out FILE]]` | **Text report (default).** Header `splice doctor  N checks`. Each passing check gets one dim line with its evidence, then notes, then every check that carries a fix or a warning or failure, with the fix on its own line. Sections: `prerequisites`, `installation`, `tools` (left out when empty), `configuration`, `daemon`, `auth`, `accounts`, `runtime`. In `daemon`, a `gateway` row reads `GET /api/gateway`: `serves N model(s) from M: <providers>` when the install is set up, `not set up yet: the gateway serves no provider` (fix `splice setup`), or `unknown: <why>` when the daemon is stopped or does not answer; each provider left out is an INFO row with the gateway's reason, and each it could not start a warning, `not running: <why>`. A provider whose turns ran without a request field splice does not know is a warning too, naming each field and its turns (fix `splice upgrade`; see [Request fields splice does not know](configuration-reference.md#request-fields-splice-does-not-know)). In `runtime`, each provider has `provider <key> errors` and `provider <key> turns`, from the gateway's counters and perf file for it plus any head still on it. No row describes a head. The last line is `N issue(s): fixes listed above. Re-run splice doctor after.`, `No blockers (N warning(s) above).`, or `Everything checks out.` A crashing check reports itself as a failure and the others still run.<br>**`--live`:** the only switch that sends a model request. Each local-runtime row gets one small streamed request with one tool, so tool support is proven, not assumed.<br>**`--json`:** the redacted support report (shape below) on stdout. `--with-logs` adds the last 500 lines of daemon.log, read from at most 1 MiB per log generation and redacted. `--out FILE` writes the report owner-only (0600) to `FILE` and prints `doctor report written to FILE`; with `--with-logs` it first lists the log lines leaving the machine. `--with-logs` and `--out` need `--json`. Each switch may appear once, and `FILE` may not start with `--`.<br>**Exit codes:** 0 when no check failed (warnings allowed), for text and JSON alike. 1 when any check failed, or for malformed arguments (`splice doctor: unknown or malformed arguments …` and the usage on stderr). The console's `GET /api/doctor` serves the same report. See [splice doctor](interpretability-and-observability.md#splice-doctor). | [DoctorCommand.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/DoctorCommand.kt); [DoctorReportOptions.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorReportOptions.kt); [DoctorJsonReport.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorJsonReport.kt); [DoctorReportTail.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorReportTail.kt) |
| `splice logs [--provider <key>] [--tail N] [--follow or -f]` | Reads `logs/daemon.log` directly, with no daemon and no key; a missing file prints nothing and exits 0.<br>- `--provider` keeps only lines tagged `[<key>]`, the provider's turns; `--head` is an unknown option.<br>- `--tail` takes a positive integer, default 50. It is capped at 10,000 lines and read from a bounded window at the end of the file.<br>- `--follow` or `-f` prints the tail, then polls every 500 ms and prints only complete new lines. After a rotation (the file shrank) it starts again from the new file's last 20 lines. A file it cannot stat is reported once per episode and polling goes on. It runs until you interrupt it.<br>A repeated `--provider` or `--tail` keeps the last value. A missing value, a value starting with `-`, or an unknown option prints `splice logs: <why>` and `usage: splice logs [--provider <key>] [--tail N] [--follow\|-f]` on stderr and exits 1. | [LogsCommand.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/logs/LogsCommand.kt); [LogFileSource.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/logs/LogFileSource.kt) |
| `splice sessions` | Lists the Claude Code sessions registered in `~/.claude/sessions`, joined to the head each one runs on. It only reads: the registry is Claude Code's, no socket is touched, and the topology is never written. Each row shows:<br>- a glyph (`●` live, yellow `●` stale, `○` gone) and the name (or `pid N`)<br>- the head: its key, `door`, `door on <machine>`, `direct` (never went through splice) or `unknown head`, then ` on <account>`, ` (pinned to <account>)` and the model when the daemon reports them<br>- the registry's state and `live`, `stale` or `gone`<br>- `started …, updated …` and the working folder<br>A live session also gets a copyable `send: SendMessage(to="<name or uds:socket>")` line. A legend follows (`stale` means alive with no registry update for 30 minutes; headless `claude -p` runs never register). With the daemon up, a provider-availability line comes last, from `GET /api/accounts/availability`. Registry text is printed with control and format characters removed. An unreadable topology prints `splice sessions: topology not readable (…); heads shown as unknown` on stderr and still lists. Exits 0, or 1 when the registry could not be listed. | [SessionsCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/list/SessionsCommand.kt); [LocalSessions.kt](../../features/sessions/src/main/kotlin/splice/sessions/list/LocalSessions.kt); [DaemonSessionAvailability.kt](../../app/src/main/kotlin/splice/app/cli/DaemonSessionAvailability.kt) |
| `splice sessions --json` | The same sessions as one JSON document on one line (shape below). Registry text is passed through as written. `availability` is added only when the daemon answers. Exits 0, or 1 when the registry could not be listed (its reason is in `error`). | [SessionsJson.kt](../../features/sessions/src/main/kotlin/splice/sessions/list/SessionsJson.kt); [SessionRouteWire.kt](../../features/sessions/src/main/kotlin/splice/sessions/registry/SessionRouteWire.kt); [AccountAvailabilityJson.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AccountAvailabilityJson.kt) |
| `splice sessions relaunch [--when-idle]` | Run after `splice rotate-key`. It takes every running session splice launched on a head or a door that still holds one of splice's keys (a planted turn key, or the MCP key its launch handed it). It asks the daemon to relaunch each one with `POST /api/sessions/{id}/relaunch` (180 s each, one at a time): the session ends in its terminal and resumes by its own id on the same command and model. The daemon leaves a session that is working, waiting on an answer, or holding unsent words or a feedback draft. The session this command runs in is never relaunched. Each session left is named with why and how to resume it by hand (`… -r <id>`). A session that forwards your own Claude login holds none of splice's keys and is skipped. It stops asking at the first 401 (key file changed: `splice restart`), at a 404 with no error (older daemon: `splice restart`), or when no daemon answers. The last line is `splice sessions relaunch: relaunched N; …`. Exits 0 when no session is left holding a key, including when there was nothing to do. Exits 1 while any is unresolved. Add `--when-idle` to let the other sessions finish and relaunch each as it becomes idle. The command keeps checking the same clients until they finish or you cancel with Ctrl-C. Handle open questions and drafts in the original terminal. A lost reply is reported as unconfirmed and never replayed blindly. | [SessionsRelaunchCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/relaunch/SessionsRelaunchCommand.kt); [SessionKeys.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/relaunch/SessionKeys.kt) |
| `splice usage --json` | The only form; bare `splice usage` exits 2. It asks the running daemon for the gateway's lineup (`GET /api/gateway`) and the logins (`GET /api/accounts`, management key), and prints one JSON document on one line (shape below), listing each provider that has a login. It writes the starter `splice.toml` if none exists. With no key, no daemon, or a reply it can't read, it prints ``splice: the daemon gave no usage to print; `splice status` says whether it is running`` on stderr, prints nothing on stdout, and exits 1. Otherwise exits 0. See [Plan usage and soft warnings](interpretability-and-observability.md#plan-usage-and-soft-warnings). | [UsageJson.kt](../../app/src/main/kotlin/splice/app/cli/UsageJson.kt) |
| `splice fallback`; `splice fallback <session> <model>`; `splice fallback <session> off` | A session's fallback model, which it runs on while every login is held on the model it asks for. The session is named by its id, or by its name while it runs.<br>- **Bare:** lists `<session>: <model>` per session (`GET /api/sessions/fallbacks`), or `No session has a fallback model.`<br>- **Set:** `PUT /api/sessions/{session}/fallback` with `{"model":"<model>"}`, 10 s limit.<br>- **`off`** in the model position: `DELETE /api/sessions/{session}/fallback`.<br>A change prints the daemon's sentence. Exactly zero or two words parse: `splice fallback off` alone exits 2. With no key, no daemon or a refusal, it prints `splice: <daemon's error or reason>` on stderr and exits 1. Otherwise exits 0. | [FallbackCommand.kt](../../app/src/main/kotlin/splice/app/cli/FallbackCommand.kt) |
| `splice limit-reset <command> [<login> [fable or weekly or full or 5-hour]]` | A Claude command's limit resets. The command word goes into the path as the head; the daemon refuses one it can't serve.<br>- **One word:** lists every login.<br>- **Two words:** lists the named login only (`GET /api/auth/{command}/resets[?label=<login>]`). A listed login prints `<login>: <refusal>`, `<login>: no limit resets left`, or its label followed by one line per kind (`  <name> (<kind>): N left of M. can be spent now` or why not).<br>- **Three words:** spends one reset of that kind on that login (`POST /api/auth/{command}/reset` with `{"label","kind"}`). There is no default kind; `fable`, `weekly`, `full` and `5-hour` are the daemon's kinds, and the CLI forwards the word for the daemon to check. A confirmed spend prints `<login>: <sentence>`, plus `Its usage was read again, so turns held for it go on.` when it was.<br>splice never spends a reset by itself; only this verb and the console's button do. The limit is 90 s. An answer cut after sending says the reset may have been spent. Exits 0 for a listing or a confirmed spend, 1 otherwise. Four or more words exit 2. | [LimitResetCommand.kt](../../app/src/main/kotlin/splice/app/cli/LimitResetCommand.kt); [ClaudeResetGrants.kt](../../features/auth/src/main/kotlin/splice/auth/claude/ClaudeResetGrants.kt); [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt) |
| `splice feed <name> [--follow]` | Reads a JSON value from standard input and keeps it as the `visual` mode's feed `<name>`, so a script a model left running can update a card with no model turn. It calls `PUT /api/visual/feeds/{name}` with a 10 s limit. Only the name and at most one `--follow` parse; anything else exits 2.<br>**The daemon's rules:**<br>- The name is 1 to 40 letters, digits, `-` or `_`, starting with a letter or digit.<br>- The value must be strict JSON (a bare word, a leading zero, `+1` or `NaN` is refused) and not `null`.<br>- The value is at most 64 KiB as compact UTF-8 JSON.<br>- The daemon keeps 64 feeds in memory and drops the oldest when a 65th arrives. Feeds do not survive a restart.<br>**Without `--follow`:** all of stdin is one value. The command reads at most 65 KiB and refuses a longer value without reading on. A confirmed write prints the daemon's sentence and exits 0. A refusal prints `splice: <why>` on stderr and exits 1. A reply lost after sending says it is not known whether the value was kept. A 404 with no error means the daemon keeps no feeds (older daemon, or the mode is off).<br>**With `--follow`:** each nonblank line (LF, CRLF or CR) is one value, written as it arrives until input ends. Confirmed writes print nothing. A refused line is reported on stderr with its number and the stream goes on. A line past 65 KiB is reported before its newline and discarded through it. A daemon that doesn't answer is reported once until it answers again. Exits 1 if any line was refused or unconfirmed. See [visual](modes-and-extensions.md#visual). | [FeedCommand.kt](../../app/src/main/kotlin/splice/app/cli/FeedCommand.kt); [VisualFeeds.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualFeeds.kt) |
| `splice wire <head> [--last N] [--json]` | The upstream request bodies one head sent, from its in-memory ring. The ring exists only when `[heads.<key>.overrides] wireTap = N` is set, and only since the daemon started. It calls `GET http://127.0.0.1:<head port>/wire?last=N` on the head's own port with the management key, so the daemon must be up.<br>- `--last` takes a positive integer; omitted, you get the whole ring.<br>- Default output is `splice wire <head> (<n>/<keep> kept upstream bodies, oldest first)`, then per record `── <ISO time>  session=<id or ->  model=<model>[ compact]  <length> bytes` and the body verbatim.<br>- `--json` prints the head's payload as served (shape below).<br>A head not in `splice.toml` is refused with the configured heads listed. A head with the tap off answers 404, and the command prints `splice wire: wire tap is off for head <key>: set [heads.<key>.overrides] wireTap = N (bodies to keep) and restart`. Errors go to stderr with a `splice wire: ` prefix. Exits 0 on a 200, 1 otherwise, malformed arguments included. See [Wire capture](interpretability-and-observability.md#wire-capture). | [WireArgs.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/wire/WireArgs.kt); [WireCommand.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/wire/WireCommand.kt); [WireTap.kt](../../features/turns/src/main/kotlin/splice/head/wire/WireTap.kt); [WireRoutes.kt](../../features/turns/src/main/kotlin/splice/head/wire/WireRoutes.kt) |
| `splice trace <head\|provider> [--last N] [--session S] [--turn ID] [--json] [--purge]` | Reads one head's on-disk trace, `<state>/trace/<head>-YYYY-MM-DD.jsonl`, written unless `[heads.<key>.overrides] trace = "false"`. Needs no daemon. A provider the gateway serves with no head of its own (a door-only install's) is read by its name in `splice.toml`, which its door turns are traced under; its switch is `[providers.<name>.overrides] trace`. The name must be a head or provider in `splice.toml`; otherwise it is refused with both lists.<br>- `--last N`: positive, default 20, the newest N turns.<br>- `--session S`: turns of sessions whose id starts with `S`.<br>- `--turn ID`: prints that one turn's records in full (each upstream attempt with headers, bodies and response, then the client request, the answer and the outcome). No such turn exits 1.<br>- `--json`: the records as written, one JSON object per line (shape below).<br>- Default: a table, `splice trace <head>: N of M turn(s) on disk, oldest first (…)`, then one line per turn: `<time>  <turn id>  session=<first 8>  model=<m>[ compact]  <outcome>  rounds=R attempts=A  total=Tms`.<br>- `--purge`: deletes the head's day files, lists what went, and wins over every display option. It exits 1 if any file stayed or the folder could not be listed.<br>A trace you deleted reads `splice trace: <head> trace deleted`, or `{"head":…,"state":"deleted","reason":"trace deleted"}` with `--json`. Asking for more turns than the command's memory holds is refused with a hint to lower `--last` or use `--turn`. A blank or flag-like value, a second head or an unknown flag prints the usage on stderr and exits 1. See [Traces and transcripts](interpretability-and-observability.md#traces-and-transcripts). | [TraceCommand.kt](../../features/turns/src/main/kotlin/splice/head/trace/TraceCommand.kt); [TraceView.kt](../../features/turns/src/main/kotlin/splice/head/trace/TraceView.kt); [TraceRows.kt](../../features/turns/src/main/kotlin/splice/head/trace/TraceRows.kt); [TurnTrace.kt](../../features/turns/src/main/kotlin/splice/head/wire/TurnTrace.kt); [TraceWiring.kt](../../app/src/main/kotlin/splice/app/TraceWiring.kt) |

**`splice doctor --json` report.** The document is pretty-printed.

- `topology` is `null` when there is no `splice.toml`.
- `logs` and `logs_error` appear only with `--with-logs`.
- Each check's `details`, `command` and `cause` appear only when set. `status` is `ok`, `info`, `warn` or `fail`, and `id` is `<section>/<check>`.
- Provider, head and account names that are not token-shaped become aliases such as `<head-1>`; other unsafe values become `<omitted>`. Home paths read `~` and URLs keep only their host.
- `perf` holds, per head and per provider whose turns no head's key holds, the last 200 perf rows (allowlisted fields, read from at most the file's last 1 MiB), with `read_error` when the file could not be read.
- `heads` uses the shape `splice claude --json` gives its heads.

```json
{
  "schema_version": 1,
  "generated_at": "2026-11-29T15:04:05.123Z",
  "splice": {"version": "0.7.0"},
  "claude_code": {"version": "2.1.0 (Claude Code)"},
  "os": {"name": "Linux", "version": "6.8.0", "arch": "amd64"},
  "jvm": {"version": "21.0.5", "vendor": "Eclipse Adoptium"},
  "topology": {
    "daemon": {"control_port": 3096, "state_dir": null, "show_reasoning": null, "effort": null, "mcp_hosting": true, "mcp_hosting_exclude": []},
    "providers": {"openrouter": {"dialect": "openai_chat", "auth_kind": "api-key", "base_url_host": "openrouter.ai", "default_context_window": 128000, "extra_headers": 0, "models": [], "window_rules": [], "quirks": {}}},
    "heads": {"openrouter": {"provider": "openrouter", "port": 3101, "discovery_prefix": "claude-openrouter--", "pinned_model": "z-ai/glm-4.6", "context_window": 200000, "models": []}}
  },
  "checks": [
    {"id": "daemon/health", "status": "ok", "detail": "answering on :3096", "fix": null, "fix_id": null, "fix_kind": null, "pending_restart": false}
  ],
  "accounts": {},
  "heads": [],
  "perf": {"openrouter": {"rows": []}},
  "state_dir_usage": {"size_bytes": 1048576, "file_count": 42, "oldest_file": "openrouter-perf.jsonl", "oldest_age_ms": 86400000, "unreadable_entries": 0},
  "logs": ["2026-11-29T15:04:00Z [openrouter] turn ok"]
}
```

`accounts` is keyed by head. Each entry has:

- `selected` and `selection_unknown`
- `accounts`: one object per account with `label`, `primary`, `selected`, `available`, `credential_present`, `auth_excluded_until_epoch_millis`, `auth_exclusion_reason`, `plan`, `five_hour_used_percent`, `five_hour_reset_epoch_seconds`, `seven_day_used_percent` and `seven_day_reset_epoch_seconds`
- `last_switch` (`from`, `to`, `reason`, `at_epoch_millis`), when the head has switched accounts

[DoctorReportShape.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorReportShape.kt); [DoctorReportPerf.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorReportPerf.kt); [SafeNames.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/SafeNames.kt)

**`splice sessions --json` document.**

- `route` is `head`, `door`, `direct` or `unknown`.
- `head` is set only on `head` routes.
- `door` (`command`, `address`, and `machine`, which is `null` for this machine's door) appears only on door rows.
- `address` is `uds:<socket>` when the session has a socket.
- `availability` per row is `live`, `stale` or `gone`.
- Any registry field may be `null`.
- The top-level `availability` object appears only when the daemon answered.

```json
{"sessions":[{"sessionId":"3f2a9c1e-…","name":"build","pid":12345,"procStart":"…","cwd":"/home/alice/project","startedAt":1764420000000,"updatedAt":1764423600000,"status":"idle","statusUpdatedAt":1764423600000,"waitingFor":null,"availability":"live","route":"head","address":"uds:/tmp/claude-…/s.sock","socket":"/tmp/claude-…/s.sock","kind":"…","version":"2.1.0","peerProtocol":1,"registryDir":"/home/alice/.claude/sessions"}],"error":null,"availability":{"version":1,"default_model":"…","providers":[{"provider":"claude","status":"available","open_accounts":2,"total_accounts":2,"ready_models":["claude-opus-4-1"],"held_models":[{"model":"fable","resets_at_epoch_seconds":1764633600}],"earliest_reset_epoch_seconds":null,"reason":"…","accounts":[{"label":"work","name":"…","kind":"client","plan":"…","available":true,"partial":false,"status":"available","unavailable_reason":null,"available_models":[],"held_models":[],"five_hour_used_percent":12.0,"seven_day_used_percent":40.0,"earliest_reset_epoch_seconds":null}]}],"available_models":["claude-opus-4-1"],"unavailable_providers":[{"provider":"grok","status":"unauthenticated","earliest_reset_epoch_seconds":null,"reason":"…"}]}}
```

Availability `status` is one of `available`, `partial`, `exhausted`, `unknown` or `unauthenticated`. `default_model` appears only when the daemon has one.

**`splice usage --json` document.** Fields are only ever added within one `version`. Version 2 (0.7.0) lists `providers` where version 1 listed `commands`.

- Per provider: `provider` is its key and `label` its name. `served` is whether the gateway serves it now, and `left_out` the gateway's reason when it does not (`the gateway does not serve it` for a login on a provider the gateway does not know).
- Per provider: `next` is the login its next request goes to, or `null` for a provider with one login. `next_model` is the model most of its recent turns asked for, or `null` until a turn has named one.
- Per account: `label` is the name `next` uses, and `name` is the one the console shows.
- `five_hour` and `seven_day` are `null` when the provider gave no reading. `current` is false once a window's reset has passed with no newer reading.
- `models` lists a model's own week where the plan counts it separately. `held` lists the models the login can't serve yet, and until when.
- `status` takes the availability values above. `unavailable_reason` is a sentence or `null`.

```json
{"version":2,"providers":[{"provider":"anthropic","label":"Claude","served":true,"left_out":null,"next":"work","next_model":"claude-opus-4-1","status":"available","open_accounts":2,"total_accounts":2,"earliest_reset_epoch_seconds":null,"accounts":[{"label":"work","name":"alice@example.com","kind":"client","plan":"max","five_hour":{"used_percent":12.0,"resets_at_epoch_seconds":1764432000,"current":true},"seven_day":{"used_percent":40.0,"resets_at_epoch_seconds":1764633600,"current":true},"models":[{"model":"fable","used_percent":55.0,"resets_at_epoch_seconds":1764633600}],"held":[],"observed_at_epoch_seconds":1764420000,"available":true,"unavailable_reason":null}]}]}
```

**`splice wire --json` payload.** Per record, `session` and `turn_id` appear only when known. `body` is the upstream request body as one string.

```json
{"key":"openrouter","keep":20,"records":[{"ts":1764420000000,"session":"3f2a9c1e-…","model":"z-ai/glm-4.6","compact":false,"body":"{\"model\":\"z-ai/glm-4.6\",\"messages\":[…]}","turn_id":"…"}]}
```

**`splice trace --json` records.** For each selected turn, oldest first, its `attempt` records print in order, then its `turn` record if the turn has ended. Every record starts with `kind`, `turn` (the turn id), `ts`, `head`, `session` (when known), `model`, `clientModel` and `compact`.

- An HTTP attempt adds `round`, `attempt`, `transport` (`http`), `send` and `url`. Its `request` holds `headers`, `body`, `truncated`, `bodyChars`, `bodySha256` and, when the body was compressed, `encoding`. Its `response` holds `status`, `headers`, `text` and `truncated`, and is present when an answer arrived. It also adds `failure` (when set) and `durationMs`.
- A WebSocket attempt has `transport` `ws`, a `response` of `text` and `truncated`, and no `url`, `send` or `status`.
- The turn record adds:
  - `client` (`method`, `path`, `headers`, `body`, `truncated`) and `answer` (`status`, `stream`, `body`, `truncated`)
  - `outcome` and `failure_sentence` (when set)
  - `rounds`, `attempts`, and `perf` (`marks`, `counters`)
- Headers are redacted. A body past `traceMaxBodyChars` is cut there with `truncated: true`, and a body whose stored copy is gone reads `{"unavailable":true}`.

```json
{"kind":"attempt","turn":"t-01J…","ts":1764420000123,"head":"openrouter","session":"3f2a9c1e-…","model":"z-ai/glm-4.6","clientModel":"claude-openrouter--glm","compact":false,"round":1,"attempt":1,"transport":"http","send":1,"url":"https://openrouter.ai/api/v1/chat/completions","request":{"headers":{"content-type":"application/json"},"body":"{…}","truncated":false,"bodyChars":5321,"bodySha256":"9f2c…"},"response":{"status":200,"headers":{},"text":"data: {…}","truncated":false},"durationMs":812}
{"kind":"turn","turn":"t-01J…","ts":1764420001000,"head":"openrouter","session":"3f2a9c1e-…","model":"z-ai/glm-4.6","clientModel":"claude-openrouter--glm","compact":false,"client":{"method":"POST","path":"/v1/messages","headers":{},"body":"{…}","truncated":false},"answer":{"status":200,"stream":true,"body":"event: message_start…","truncated":false},"outcome":"ok","rounds":1,"attempts":1,"perf":{"marks":{},"counters":{}}}
```

[TraceStore.kt](../../features/turns/src/main/kotlin/splice/head/wire/TraceStore.kt); [TurnTrace.kt](../../features/turns/src/main/kotlin/splice/head/wire/TurnTrace.kt)

**Console.** `splice console` starts the daemon if needed and opens the signed-in console in your browser. It asks the daemon for a single-use code (`POST /api/console/code`, management key, 10 s). It writes `<state>/console-open.html` (0600), a redirect to `http://127.0.0.1:<port>/#c=<code>`, and opens that page. No address carries a key: the code signs in one browser once and expires. On success it prints `splice: opened the console at http://127.0.0.1:<port>`. If no browser opened, it prints the page's `file://` address to open within two minutes.

`splice console --no-browser` writes the same page and prints `splice: open this page in a browser within two minutes to sign in. It signs in one browser, once: file://…`, for a session's own browser tool. That exact two-word form takes nothing else.

Both forms exit 0 once the page is written. They exit 1 when the daemon can't be started, the management key is missing or unreadable, or the daemon issues no code. The causes of a missing code have their own messages: no answer, 404 (older daemon: `splice restart`), or 401 (key file changed: `splice restart`). See [Open the console](console-and-sessions.md#open-the-console).

With an action, the CLI drives the console page you looked at last. It sends `POST /api/console/pilot` (management key, 30 s) with `{"action":"<action>","words":[…],"note":"…","clear":true}`; `note` and `clear` appear only when given. It prints the page's own sentence.

- `--json` before `--` prints the raw reply (`{"ok":true,"text":"…"}` or `{"error":"…"}`) instead.
- After the first `--`, every word is literal, including flag-like text such as `--json` or `-h`, and is appended to the action's words.
- Pass a multiword input or note as one shell argument.

**Exit codes for an action:**

- 0 when the page acted.
- 1 when the page or the daemon refused: no key, the daemon isn't running, a 404 (older daemon: `splice restart`), or the connection dropped after sending (run `splice console snapshot` before retrying). With `--json`, 1 whenever the reply is not `"ok":true`.
- 2 for words that fit no action, with `usage: splice console …` on stderr.

[Command.kt](../../app/src/main/kotlin/splice/app/cli/Command.kt); [ConsoleCommand.kt](../../features/setup/src/main/kotlin/splice/setup/status/ConsoleCommand.kt); [ConsolePilotCommand.kt](../../features/setup/src/main/kotlin/splice/setup/status/ConsolePilotCommand.kt)

| Console action | Arguments and effect |
|---|---|
| `snapshot` | No arguments; returns the page's state and its targets. |
| `read [target]` | Reads the named target, or the page when omitted. |
| `tap <target>`; `hover <target>` | Clicks or hovers the target. A hover reports the target's tooltip, if it has one. |
| `fill <target> <text>`; `select <target> <option>` | Types the literal text, or chooses the option. A picker drawn as buttons is matched by its choices' names, exact first, then by substring. |
| `press <key> [target]` | Sends a key or a `+`-joined chord. Modifiers are `Ctrl`/`Control`, `Shift`, `Alt`/`Option` and `Meta`/`Cmd`/`Command`. Named keys include `Esc`, `Enter`, `Tab`, `Space`, the arrows, `Backspace`, `Delete`, `Home`, `End`, `PageUp` and `PageDown`. The default target is the focused element, else the page's main content. |
| `scroll <target-or-direction>` | Scrolls to a target, or `up`, `down` (0.8 of a screen), `top` or `bottom`. |
| `highlight <target>... [--note TEXT]`; `highlight --clear` | Rings one or more targets, with an optional note on the first. The ring stays until the person presses anywhere. `--clear` takes no target and no note. |
| `goto <page-or-back>` | Opens `sessions`, `accounts`, `teams`, `providers`, `activity`, `server` or `settings`, or `back`. A page file name or display name matches exactly first, then the first display-name prefix. |

Browser-side behaviour and page names: [pilot.js](../../app/src/main/resources/console/pilot.js); [deck.js](../../app/src/main/resources/console/deck.js).

**Internal launch record.** `splice record-launch <pid> <head> <base-url> <session or login> <hook or other> [<tmux-pane> <tmux-socket>]` writes a non-secret launch declaration into the state folder. The launcher's child JVM runs it just before its parent execs.

- It takes exactly five or seven arguments: a positive PID, a nonblank head, a kind of `session` or `login`, and an origin of `hook` or `other`. Anything else exits 2.
- The PID must be this JVM's parent, and the head must resolve. A `session` resolves through the gateway, a door, a remote, or the one head whose port is in a `127.0.0.1` base URL; a `login` resolves by head key or command. Either failure exits 1.
- The URL slot is empty for a shell-dispatched login.
- A pane and socket that are not usable are dropped, and the launch is still recorded.
- It writes the starter `splice.toml` if none exists. It exits 0 when written.

[CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt); [LaunchOwnerCommand.kt](../../app/src/main/kotlin/splice/app/cli/LaunchOwnerCommand.kt); [splice-launch](../../app/src/main/dist/bin/splice-launch)

### Performance and profiling

`splice perf` has two kinds of output.

- **Human summary:** with no arguments, or only `--window`, it prints a summary per head.
- **Machine output:** if `--json` appears anywhere, or the first argument is `summary`, `series`, `diagnose`, `export`, `schema` or `profile`, it prints one compact JSON object per line on stdout.

Summaries, series, diagnoses and exports never contact the daemon. They read the local performance files in the state folder for every head in your `splice.toml`, so they work while the daemon is stopped. Profile actions are the exception: they call the running daemon over HTTP. For what the records mean, see [Performance records](interpretability-and-observability.md#performance-records). [PerfCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/PerfCommand.kt); [PerfWiring.kt](../../app/src/main/kotlin/splice/app/PerfWiring.kt); [PerfOfflineSources.kt](../../features/usage/src/main/kotlin/splice/usage/observability/PerfOfflineSources.kt)

| Invocation | Arguments, defaults and effect | Source |
|---|---|---|
| `splice perf [--window 1h or 24h or 7d]` | Human summary per configured head. Give no arguments, or exactly `--window` and its label; the default is `24h`. A bare `--window`, any other label (for example `2h`), a label without its flag, or any extra argument is refused. | [PerfCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/PerfCommand.kt); [PerfSummary.kt](../../features/usage/src/main/kotlin/splice/usage/perf/PerfSummary.kt) |
| `splice perf --json [query options]` | Same as `splice perf summary`. | [PerfMachineCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfMachineCommand.kt) |
| `splice perf summary [query options] [--json]` | Rates, histograms, counters, gauges, outcomes, goodput, comparison readiness and a per-head legacy summary for the selected interval. | [PerfQueryService.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryService.kt); [PerfQueryMetrics.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryMetrics.kt) |
| `splice perf series [query options] [--json]` | The same selection as a time series, one entry per interval and scope. Entries start 60 s wide and double in width until the reply fits its budget. | [PerfSeriesReply.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfSeriesReply.kt) |
| `splice perf diagnose [query options] [--json]` | Up to 12 measured duration metrics ranked by mean, plus timeline, resource and profile-interval blocks. | [PerfDiagnosis.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfDiagnosis.kt) |
| `splice perf export [query options] [--mode legacy_rows or observations] [--cursor C] [--page-size N] [--json]` | JSON Lines: one line per page, then one metadata line. `--mode` defaults to `legacy_rows`. The export follows `next_cursor` itself until the last page. | [PerfJsonlExport.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfJsonlExport.kt) |
| `splice perf schema [--json]` | Metric definitions and the query contract. It takes no other option; any option is answered with error `schema_accepts_no_filters`. It needs neither a topology nor a daemon. | [PerfQuerySchema.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQuerySchema.kt) |
| `splice perf profile [status [--id ID] or capabilities or start [--profiler P] [--mode M] [--duration S] or stop --id ID]` | Profile captures in the running daemon; see [Perf profile captures](#perf-profile-captures). | [PerfProfilesCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfProfilesCommand.kt) |

The operation must be the first argument: only the first argument is read as the operation.

- `splice perf --json export` is refused with `invalid_arguments` / `expected_named_flags_and_values`.
- An unknown first word with `--json`, such as `splice perf foo --json`, answers `unknown_command` / `unsupported_perf_command`.
- The same word without `--json` gets the human-mode refusal.

#### Perf human summary

Each head's rows come from `<head>-perf.jsonl` in the state folder and, for older rows, from `perf-archive/`. This is the same reader the daemon's `/api/perf` routes use. The command parses the topology and never writes one.

```text
splice perf: last 24h per head, from the perf files

  openrouter  4 turn(s), 0 local step(s)
  time before first byte  p50 200 ms · p95 400 ms · max 400 ms (n=4)
  time streaming          p50 200 ms · p95 400 ms · max 400 ms (n=3)
  total                   p50 300 ms · p95 800 ms · max 800 ms (n=4)
  outcomes                error:upstream-failed=1 (25.0%) ok=3  (failure share 25.0%)
  kinds                   turn=4
  model m                        4 turn(s), failure 25.0%, total p50 300 ms · p95 800 ms · max 800 ms (n=4)
  retries / refreshes     0 / 0
  cache hit ratio         -
  peak inflight           0
  record gaps             - row(s), at least - write(s) lost (absent from the file)
```

| Line | What it shows |
|---|---|
| Head line | Turn count and local-step count. It can end with a note: `no perf rows recorded yet`, `the perf files hold <N>h of rows, less than the window`, `no valid perf rows read; <N> unparseable lines skipped`, or `a generation could not be read: … coverage unknown`. A read error adds `! <error>`. A head with no turns in the window prints `–  no turns in this window` and nothing else. |
| `time before first byte`, `time streaming`, `total` | Nearest-rank p50, p95 and max in milliseconds, each with its own sample count `n`. Streaming is first byte to stream end. |
| `outcomes` | Count per recorded outcome tag. Each failing tag shows its share, followed by the overall failure share. Clean endings (`ok`, `empty_message`), stops and unattributed rows (`?`) are not failures. |
| `kinds` | The kinds that occurred, out of `turn`, `compaction`, `activity_query` and `local_step`. |
| `model <id>` | Per model: turns, failure share and total latency. Rows without a model are listed under `?`. |
| `retries / refreshes`, `cache hit ratio`, `peak inflight` | Sums, the share of input tokens that were cached, and the highest inflight count. `-` means not measured. |
| `record gaps` | Rows whose dropped-write counter is positive, and a lower bound on async writes lost in the window. Both read `-` when no row carries the counter. |

Errors go to stderr.

- Bad arguments: `splice perf: unknown or malformed arguments …`, then `usage: splice perf [--window 1h|24h|7d]`.
- Missing topology: `splice perf: no topology at <path> (…); run splice init or splice add`.
- Topology that doesn't parse: `splice perf: the topology at <path> does not parse; run splice doctor`.

[OutcomeTag.kt](../../core/src/main/kotlin/splice/core/perf/OutcomeTag.kt)

#### Perf query options

Machine options are `--name value` pairs.

- A flag with no value, or a positional word, is refused with `invalid_arguments`.
- Dashes in a name become underscores, so `--page-size` and `--page_size` are the same option. Giving the same option twice is refused.
- `--json` takes no value and is accepted anywhere a flag can go.

[PerfCliArguments.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfCliArguments.kt)

| Option | Default and effect | Source |
|---|---|---|
| `--window 1m`, `5m`, `15m`, `1h`, `5h`, `24h` or `7d` | Default `24h`. Without `--from`, the start is the end minus the window, clamped at 0. Any other label gives `unsupported_window`. | [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt) |
| `--from MS`, `--until MS` | Non-negative epoch milliseconds; `--until` defaults to now. The interval is half-open (`from` included, `until` not), and `from` must be before `until` (`invalid_interval`). A negative or non-numeric value gives `invalid_filter_or_interval`. | [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt); [TurnsFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/TurnsFilter.kt) |
| `--source auto`, `live`, `history`, `evidence` or `legacy` | Default `auto`: aggregate history and live aggregates, request evidence and legacy rows.<br>- `history`: aggregate files only.<br>- `live`: the in-process recorder only. The CLI has none, so the reply carries `aggregate_source_unavailable`.<br>- `evidence`: request evidence only.<br>- `legacy`: per-head rows only. | [PerfQueryService.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryService.kt); [PerfAggregateQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfAggregateQuery.kt) |
| `--contract 1` | The only accepted value; anything else gives `unsupported_contract`. | [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt) |
| `--objective ID` | A configured objective from `perf-objectives.json`. Its stored cohort (`head`, `model`, `transport`, `outcome`, `local`, `compact`, `streaming`) is merged with your filters. An unknown ID, an unusable cohort, or a cohort that conflicts with one of your filters gives `objective_selection_unavailable`. | [PerfObjectiveQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfObjectiveQuery.kt); [PerfQueryWork.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryWork.kt) |
| `--head KEY` | A head key matching `[A-Za-z0-9][A-Za-z0-9_.-]{0,127}` (else `invalid_head`). A well-formed key that is not configured gives `unknown_head`. | [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt) |
| `--model ID`, `--transport VALUE`, `--session ID` | Exact match on the recorded value. Legacy rows don't record transport, so `--transport` matches no legacy row. | [PerfQueryFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryFilter.kt) |
| `--outcome VALUE` | `failed` (every attributed ending that is neither clean nor a stop), `stopped` (`client_abort`, `error:stopped`), or one or more exact tags separated by commas, such as `error:rate-limited,error:plan-limit`. | [PerfQueryFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryFilter.kt) |
| `--project ID` | Refused by the CLI. The offline query has no project mapping, so it answers `filter_unavailable` / `project_mapping_unavailable` (status `unsupported`). | [PerfWiring.kt](../../app/src/main/kotlin/splice/app/PerfWiring.kt) |
| `--account REF` | Matches the recorded account value. The CLI cannot resolve account aliases, so the reply records the coverage issue `account_alias_mapping_unavailable`. An `export` with this option still prints every row it matched, but its `complete` is `false` and it exits 1, because rows recorded under another name of the account may be missing. | [RecordedAccounts.kt](../../features/usage/src/main/kotlin/splice/usage/perf/RecordedAccounts.kt) |
| `--local`, `--compact`, `--streaming`, `--resumed`, `--started-over` | Each takes `0`, `1`, `true` or `false`; all unset by default.<br>- `--local false` leaves out the steps splice answered itself.<br>- `--compact` selects compactions, or everything else.<br>- `--resumed` selects requests splice re-anchored at least once.<br>- `--started-over` selects requests where a re-anchor re-posted the request from scratch. | [TurnsFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/TurnsFilter.kt) |
| `--silence-ms N`, `--queued-ms N` | Non-negative floors in milliseconds: the longest upstream silence, and how long the gate held the request in its queue. A request never held does not match `--queued-ms`, even with `0`. | [TurnsFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/TurnsFilter.kt) |
| `--unattributed model` or `account` | Rows with no recorded model, or no recorded account. | [TurnsFilter.kt](../../features/usage/src/main/kotlin/splice/usage/perf/TurnsFilter.kt) |
| `--test gaveup`, `overloaded`, `cutoff`, `waited` or `silent` | - `gaveup`: turn cap, or an overload after a stall.<br>- `overloaded`: an upstream overload with no more specific cause.<br>- `cutoff`: an overload because the stream was cut short.<br>- `waited`: a silence at or above `--silence-ms` that began after the first byte. It matches nothing without `--silence-ms`.<br>- `silent`: a recorded stall. | [TurnsTest.kt](../../features/usage/src/main/kotlin/splice/usage/perf/TurnsTest.kt) |
| `--cursor C`, `--page-size N` | Used only by `export`; the other operations accept and ignore them. `--page-size` defaults to 200 and must be 1–1,000 (`invalid_page_size`). A cursor is at most 32,768 characters. A cursor issued for a different query gives `invalid_cursor`. | [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt); [PerfJsonlExport.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfJsonlExport.kt) |
| `--mode legacy_rows` or `observations` | Accepted only by `export`; default `legacy_rows`. Other operations refuse it as `unknown_parameter`. An unknown mode gives `invalid_mode`. | [PerfMachineCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfMachineCommand.kt) |

Further rules apply to every option:

- Values must be non-empty, at most 512 characters, and free of control characters (`invalid_parameter_value`). An unknown option gives `unknown_parameter`.
- The wait filters (`--silence-ms`, `--queued-ms`, `--resumed`, `--started-over`, `--test`, `--unattributed`) are answered only from legacy rows.
- Aggregates can't answer per-request filters (`session`, `project`, `account`, or any wait filter); the reply then carries `aggregate_filter_unsupported`.
- Legacy rows are read only for an interval that starts within the last 7 days plus 2 hours; an older start gives `legacy_window_beyond_kept_rows`.

[PerfQueryService.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryService.kt); [PerfLegacyQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfLegacyQuery.kt)

#### Perf JSON replies

A query error is one line:

```json
{"schema_version":1,"contract_version":1,"status":"error","error":{"code":"invalid_query","reason":"unsupported_window"}}
```

Besides `invalid_query`, the error codes are:

- `invalid_arguments`, `unknown_command`, `unknown_head`
- `filter_unavailable` (status `unsupported`)
- `objective_selection_unavailable`, `topology_unreadable`, `invalid_configuration`, `source_unreadable`
- `query_busy` and `memory_busy` (status `busy`)
- `result_limit` (status `partial`), which replaces any reply longer than 523,776 characters

[PerfQueryJson.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryJson.kt); [PerfQueryWork.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryWork.kt)

`summary`, `series`, `diagnose` and every export page share one envelope. `status` is `ok`, `empty`, `partial` (coverage issues, incomplete or truncated) or `busy`. Nested objects are abridged here:

```json
{
  "schema_version": 1,
  "contract_version": 1,
  "status": "partial",
  "query": {"from_ms": 1764316800000, "until_ms": 1764403200000, "source": "auto", "objective_id": null, "objective_revision": null, "filters": {"head": "openrouter"}},
  "as_of_ms": 1764403200000,
  "settled_until_ms": 1764403140000,
  "collection_mode": null,
  "requested_duration_ms": 86400000,
  "observed_duration_ms": 82800000,
  "identity_cohorts": [{"boot_id": "b1", "build": "abc123", "version": "0.7.0", "schema_version": 1, "boot_config_revision": "r1", "effective_config_revision": null, "configuration_status": "unknown"}],
  "configuration": {"status": "known", "comparison_compatible": true, "comparison_scope": "unknown", "excluded_dimensions": ["credentials", "headers", "paths", "addresses", "provider_topology", "remote_environment"], "requires_matching_provider_topology": true, "intervals": [], "truncated": false},
  "coverage": {"from_ms": 1764316800000, "until_ms": 1764403200000, "observed_ms": 82800000, "complete": false, "issues": [{"code": "legacy_malformed_rows", "source": "legacy", "count": 1}], "sinks": []},
  "population_coverage": {"aggregate_event_time_scope": {}},
  "counts": {},
  "missing_fields": ["upstream_bytes"],
  "resolution_ms": 60000,
  "truncated": false
}
```

`collection_mode` is always `null` from the CLI. `settled_until_ms` is `null` when no certified horizon is known. [QueryData.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/QueryData.kt); [PerfConfigurationQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfConfigurationQuery.kt)

| Operation | Keys added to the envelope |
|---|---|
| `summary` | - `rates`: `arrivals_per_s`, `completions_per_s`, `successful_completions_per_s`, `attempts_per_s`, `input_tokens_per_s`, `output_tokens_per_s`, `cached_tokens_per_s`, `upstream_bytes_per_s`, `downstream_bytes_per_s`, `upstream_events_per_s` and `downstream_events_per_s`, each a number or `null`, plus `denominator`, `filter_attribution`, `coverage` and `interpretation`.<br>- `histograms`, per metric: `count`, `sum`, `min`, `max`, `p50`, `p95`, `p99`, `bounds_ms`, `buckets`, `approximation`.<br>- `counters`, per metric: `count`, `sum`, `per_s`, …<br>- `gauges`, per metric: `last`, `time_weighted_mean`, `covered_ms`, `min`, `max`, …<br>- `outcomes`: finished requests per outcome.<br>- `goodput`: `status` is `unconfigured` without `--objective`.<br>- `comparison`: `status` (`ready` or `insufficient_evidence`), `reasons`, `workload`, `measurement_semantics`, `provenance`, `environment`.<br>- `legacy`, per head: `count`, `local_steps`, `row_count`, `empty`, `read_status`, `metrics_complete`, `record_unit` and `oldest_held_ms`. The human summary's figures (`total_ms`, `outcomes`, `failure_share`, `models`, …) are added when the head has at most 1,048,576 matching rows. |
| `series` | `series`: an array of `{"from_ms", "until_ms", "scope": {"head", "model", "transport", "work", "outcome", "local", "compact", "streaming"}, "metrics": {…}}`. |
| `diagnose` | - `evidence`: up to 12 entries of `metric`, `mean_ms`, `classification`, `inference`, `next_falsifying_measurement`, `from_ms`, `until_ms`.<br>- `timeline`, `runtime` (always `null` from the CLI), `resources`, `profile_interval`, `limitations`. |

`schema` is not an envelope. It carries:

- `schema_version`, `projection` (`LOCAL`), `duration_bounds_ms`, `histogram_precision`, `histogram_merge`, `snapshot_semantics` and `rate_denominator`.
- The limits `max_series_per_family`, `max_aggregate_cells`, `retained_minutes`, `gauge_sample_ms`, `memory_budget_bytes`, `state_budget_bytes`, `snapshot_generation_budget_bytes`, `memory_headroom_bytes`, `memory_accounting` and `snapshot_ownership`.
- `metrics`, one entry per metric: `description`, `type`, `unit`, `origin`, `end`, `population`, `aggregation`, `path_support`, `missing_reasons`, `cardinality`, `projections`, `events`.
- The query contract: `contract_version`, `status`, `filters` (the 16 filter names, sorted), `objective_selector`, `export_modes`, `partial_bucket_policy`, `comparison`, and `settled_until_ms`. Here `settled_until_ms` is a text description, not a timestamp.

[PerfQueryMetrics.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryMetrics.kt); [PerfComparisonJson.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/reduction/PerfComparisonJson.kt); [PerfSeriesReply.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfSeriesReply.kt); [PerfDiagnosis.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfDiagnosis.kt); [PerfResourceDiagnosis.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfResourceDiagnosis.kt); [PerfMetricRegistry.kt](../../core/src/main/kotlin/splice/core/perf/observation/PerfMetricRegistry.kt); [PerfMetricSchema.kt](../../core/src/main/kotlin/splice/core/perf/observation/PerfMetricSchema.kt)

#### Perf export

`export` writes one envelope line per page and follows `next_cursor` until it is `null`, then writes one metadata line. `--cursor` resumes from a cursor an earlier export of the same query printed.

**`legacy_rows` mode (default).** Each page adds:

- `record_unit` (`legacy_row`)
- `rows`, each with `head`, `ts`, `outcome`, `model`, `session_id`, `turn_id`, `compact` and `fields`
- `record_ids` (`<head>:<id>`), `next_cursor`, `total_matching`
- `snapshot_id` and `heads`, one entry per head
- `export_complete`, and `order` (`head_then_committed_source_order`)

`counts` is `{"record_unit":"legacy_row","population_complete":…}`. `--transport` and `--streaming` are refused in this mode (`legacy_filter_unavailable`). A traversal can freeze at most 64 heads (`head_limit`).

**`observations` mode.** Each page adds `record_unit` (`observation`) and `observations`, plus `record_ids`, `next_cursor`, `metadata`, `count_semantics` and `export_complete`. Each observation has `observation_id`, `identity`, `scope`, `wall_ms`, `monotonic_ms`, `kind`, `request_id`, `attempt_id`, `tool_id`, `trace_id`, `turn_id`, `session_id`, `outcome` and `values`. The wait filters are refused in this mode (`filter_unavailable`).

```json
{"schema_version":1,"contract_version":1,"status":"ok","query":{"from_ms":0,"until_ms":100,"source":"auto","objective_id":null,"objective_revision":null,"filters":{}},"record_unit":"legacy_row","rows":[{"head":"openrouter","ts":42,"outcome":"ok","model":"m","session_id":null,"turn_id":null,"compact":false,"fields":{"total":320}}],"record_ids":["openrouter:1"],"next_cursor":null,"total_matching":1,"snapshot_id":{"openrouter":"s1"},"heads":{"openrouter":{}},"export_complete":true,"order":"head_then_committed_source_order"}
{"schema_version":1,"contract_version":1,"record_type":"export_metadata","record_unit":"legacy_row","records_written":1,"complete":true,"status":"ok","query":{"from_ms":0,"until_ms":100,"source":"auto","objective_id":null,"objective_revision":null,"filters":{}},"traversal_failure":null}
```

The page line above leaves out the rest of the envelope. In the metadata line:

- `complete` is true only when the last page reported `export_complete`, returned no cursor, and nothing failed along the way. When it is false, `status` is `partial`.
- `traversal_failure` is `null`, `page_rejected` (a page came back with a status other than `ok`, `empty` or `partial`), or `cursor_non_progress` (a page returned the cursor it was given).

[PerfQueryRows.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryRows.kt); [PerfObservationQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfObservationQuery.kt); [PerfLegacyQuery.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfLegacyQuery.kt)

#### Perf profile captures

Profile actions call the running daemon on `127.0.0.1` at its control port, with the management key as the bearer, and wait at most 15 s. The CLI does not download artifacts; the daemon serves them at `GET /api/perf/profiles/{id}/artifact`. [PerfRemoteProfiles.kt](../../features/usage/src/main/kotlin/splice/usage/observability/PerfRemoteProfiles.kt); [PerfProfileRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileRoutes.kt)

| Invocation | Arguments, defaults and effect | HTTP call | Source |
|---|---|---|---|
| `splice perf profile`; `splice perf profile status [--id ID]` | Without `--id`, returns one record: the running capture, else the most recent kept one, else a reply with `"status":"none"`. With `--id`, returns that capture, or `failed` with issue `profile_not_found_or_expired`. | `GET /api/perf/profiles`, or `GET /api/perf/profiles/{id}` | [ProfileManager.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileManager.kt); [ProfileAbsence.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileAbsence.kt) |
| `splice perf profile capabilities` | No options. Returns eight entries: `jfr` and `native`, each with `cpu`, `wall`, `alloc` and `lock`. | `GET /api/perf/profiles/capabilities` | [ProfileCapabilities.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileCapabilities.kt) |
| `splice perf profile start [--profiler jfr or native] [--mode cpu, wall, alloc or lock] [--duration SECONDS]` | Defaults: `jfr`, `cpu`, 60 s. The CLI accepts 1–3,600 seconds, but the daemon accepts only 1–300. It refuses a longer duration, or an unknown profiler or mode, with `invalid_profile_request`. One capture runs at a time. | `POST /api/perf/profiles` with `{"profiler":"jfr","mode":"cpu","durationSeconds":60}` | [PerfProfilesCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfProfilesCommand.kt); [PerfProfileInput.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileInput.kt); [PerfProfiles.kt](../../integrations/observability/src/main/kotlin/splice/observability/runtime/PerfProfiles.kt) |
| `splice perf profile stop --id ID` | `--id` is required. Ends that capture early and returns its current record. | `POST /api/perf/profiles/{id}/stop` with `{}` | [PerfRemoteProfiles.kt](../../features/usage/src/main/kotlin/splice/usage/observability/PerfRemoteProfiles.kt) |

Argument rules:

- The action must come right after `profile`. `--json` may follow the action, but `splice perf profile --json` on its own is refused, as is any option the action doesn't take. The refusal is `{"schema_version":1,"contract_version":1,"status":"error","error":{"code":"invalid_profile_arguments","reason":"unsupported_profile_action_or_settings"}}`.
- An `ID` that is not a lowercase UUID is sent as `/invalid`, which the daemon refuses with `invalid_profile_id` (HTTP 400).

Profilers:

- `native` is the `asprof` executable on the daemon's launch `PATH`. Its modes read `mode_requires_explicit_start_probe` in `capabilities` until a start in that mode has succeeded.
- JFR has no `wall` mode (`jfr_wall_sampling_unavailable`).

A start can be refused, or a capture can settle, as:

- `unsupported`, for example `native_profiler_not_configured_or_executable`
- `busy`: `one_capture_at_a_time`, `artifact_store_pinned` or `one_capture_per_process`
- `oversized`: the artifact passed 64 MiB
- `aborted` or `failed`

The daemon keeps at most 32 capture records, and each artifact expires one hour after its capture ends. [ProfileLimits.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileLimits.kt); [ProfileCaptureExecution.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileCaptureExecution.kt); [PerfNativeProfiler.kt](../../features/usage/src/main/kotlin/splice/usage/observability/PerfNativeProfiler.kt)

```json
{"schema_version":1,"capabilities":[{"id":"jfr.cpu","supported":true,"reason":null},{"id":"jfr.wall","supported":false,"reason":"jfr_wall_sampling_unavailable"},{"id":"native.cpu","supported":false,"reason":"native_profiler_not_configured_or_executable"}]}
```

```json
{"schema_version":1,"status":"running","profile_id":"0f8e2c1a-5b7d-4e3f-9a10-2b3c4d5e6f70","identity":{"bootId":"b1","build":"abc123","version":"0.7.0","configRevision":"unknown:effective_configuration_requires_intervals"},"process_id":12345,"from_ms":1764403200000,"until_ms":null,"operation_from_ms":1764403200000,"operation_until_ms":null,"window_scope":"capture_operation_including_setup_and_finalization","settings":{"profiler":"jfr","mode":"cpu","duration_seconds":60,"artifact_limit_bytes":67108864},"limitations":["Process samples cannot attribute every sample to a request","Chunk retention may truncate the requested window; final artifact bytes are checked separately","Only stack, allocation-size and contention events; no request bodies, environment or socket payloads"],"size_bytes":0,"artifact_available":false,"issues":[]}
```

Reading these replies:

- The capabilities example shows three of the eight entries.
- Once recording starts, `window_scope` becomes `recording`.
- A `"status":"none"` reply carries only `schema_version`, `status`, `profile_id` (`null`), `identity`, `process_id`, `size_bytes`, `artifact_available` and `issues`.
- When the CLI gets no usable answer it prints `{"status":"error","reason":…}`, where the reason is `management_key_unavailable`, `daemon_unavailable_or_reply_lost`, `invalid_daemon_reply`, or `daemon_refused_profile_request` (a non-2xx reply with no `status`, such as a 401).
- A daemon refusal that carries a status is printed as it came, for example `{"schema_version":1,"status":"busy","reason":"control_query_capacity"}`.

[ProfileRecord.kt](../../integrations/observability/src/main/kotlin/splice/observability/profile/ProfileRecord.kt); [PerfHttpWork.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfHttpWork.kt)

#### Perf exit codes

`splice perf` always parses at the top level, so it exits 0 or 1, never 2 (`-h` and `--help` print its usage and exit 0).

| Form | Exits 0 when | Exits 1 when |
|---|---|---|
| Human summary | The arguments are valid and the topology parses; read errors and empty heads still exit 0. | Refused arguments, or a missing or unparseable topology. |
| `summary`, `series`, `diagnose`, `schema` | The printed `status` is `ok`, `empty` or `partial`, including a `result_limit` error. | `error`, `busy` or `unsupported`. |
| `export` | The metadata line has `complete: true`. | The export is incomplete, an argument or the query is refused, or the mode is invalid. |
| `profile status`, `start`, `stop` | The printed `status` is `running` or `completed`. | Any other status: `none` (no capture exists), `failed`, `busy`, `unsupported`, `aborted`, `oversized` or `error`. |
| `profile capabilities` | The reply has a `capabilities` array and `schema_version` 1, with no `error`. | Any other reply. |

[PerfMachineCommand.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfMachineCommand.kt); [PerfJsonlExport.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfJsonlExport.kt)

## Peer messaging

`splice peer` needs a verb. A bare `splice peer`, an unknown verb, an unknown or repeated flag, or a flag missing its value prints `usage: splice peer …` on stderr and exits 2. `splice peer --help` (or `-h` anywhere before `--`) prints the same usage on stdout and exits 0 without running anything. Any word that starts with `--` and is not one of the verb's flags is a usage error. So text that starts with `--`, or is `-h` or `--help`, has to be sent through stdin with `send … -`. For what peers are and how they behave, see [Named peers](peers-and-harnesses.md#named-peers), [A Codex thread as a peer](peers-and-harnesses.md#a-codex-thread-as-a-peer) and [Harness peers](peers-and-harnesses.md#harness-peers).

Every verb is one HTTP call to the local control port (`127.0.0.1:3096` unless you changed it). There are two kinds of verb:

- **Management verbs** present the local management key. These are `register`, `attach`, `list`, `prune`, `revoke`, `rotate`, `webhook`, `limit` and `codex`.
- **Peer verbs** present one peer's own key. These are `send`, `inbox` and `status`.

A peer's key file is `<settings dir>/peers/<name>/peer.key`. The settings dir is the folder that holds `splice.toml`: `~/.config/splice`, `$XDG_CONFIG_HOME/splice`, or the folder of `$SPLICE_CONFIG`. A call waits up to 20 s for the daemon's answer. [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerArgs.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerArgs.kt); [PeerCall.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCall.kt); [CommandParser.kt](../../app/src/main/kotlin/splice/app/cli/CommandParser.kt)

| `splice peer …` | Arguments, defaults and effect | Source |
|---|---|---|
| `register <name> [--cwd DIR] [--send-to A,B] [--owner PID] [--display-name NAME] [--seat SEAT]` | Registers one peer with `POST /api/peers`.<br>• The name is 2 to 32 characters: a lowercase letter, then `a-z`, `0-9` or `-`. The built-in reserved names and `[daemon] reserved_peer_names` are refused, as is the name of a running session.<br>• `--cwd` is made absolute and must be an existing directory. Without it the daemon uses your home folder.<br>• `--send-to` is a comma-separated allowlist of peer names, seat names or session ids. The default is `*` (anyone).<br>• `--owner PID` binds the peer to that live process. A pid that is not running exits 2 with `--owner PID is not a running process`.<br>• Without `--owner`, the peer binds to the nearest ancestor process that is `claude`, `codex`, `agy` or a program listed in `SPLICE_PEER_HARNESS_PROGRAMS` (comma-separated; plain shells are ignored). With no such ancestor the peer is persistent and has no owner. An owned peer is retired when its owner exits.<br>• `--display-name` and `--seat` are labels shown in `list` and accepted as aliases by `--as` and by send targets.<br>• Repeating a register from the same owner (or with no owner), or from a live process after the old owner exited, returns the same peer and key and applies the new cwd, scope and owner. Any other repeat is refused with 409.<br>• Prints `registered <name>`, then `session id`, `key file` and `socket` lines. The socket line reads `not yet: the peer is still starting` when there is none yet. The key itself is never printed. | [PeerRegisterVerb.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerRegisterVerb.kt); [PeerRegistrationBody.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerRegistrationBody.kt); [PeerRegisterRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerRegisterRoute.kt); [PeerRules.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerRules.kt); [PeerRegisterAgain.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerRegisterAgain.kt); [PeerOwnerProcesses.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerOwnerProcesses.kt) |
| `attach [<name>] [--name NAME] [--cwd DIR] [--send-to A,B] [--owner PID] [--harness NAME] [--env] [--json] [--hook]` | Registers an owner-bound peer for the harness this command runs under, with `POST /api/peers`.<br>• **Name:** the positional name or `--name` (giving both is a usage error), else `$SPLICE_PEER_NAME`. Otherwise it generates `<harness>-<seed>`. The harness part comes from `--harness`, the detected program, or `peer`. The seed is the first 8 characters of the hook payload's session id, else the owner's pid.<br>• **Owner:** `--owner PID`, else the nearest harness ancestor. The candidates are the built-in programs, `SPLICE_PEER_HARNESS_PROGRAMS`, the `--harness` value and, in hook mode, Desktop's `seatd-pipe`. If no owner is found and no name is given, attach is refused with `no recognized harness process found; pass --owner <pid> or --name <name>`. A plain shell as `--harness` is refused.<br>• **Cwd:** `--cwd`, else the hook payload's `cwd`, else the current directory.<br>• **Output:** by default it prints `attached <name>`, then `session id`, `key file`, `socket` and `owner pid N` (or `owner none`). `--env` prints `export SPLICE_PEER_NAME='…'` and `export SPLICE_PEER_KEY_FILE='…'` for `eval`, and wins over `--json`. `--json` prints the register answer. In hook mode it prints nothing to stdout. Instead it appends the two exports to the existing file named by `$CLAUDE_ENV_FILE`, if that is set. | [PeerAttachVerb.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerAttachVerb.kt); [PeerHookExports.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerHookExports.kt) |
| `list [--json]` | `GET /api/peers`. Listing first retires owner-bound peers whose owner has exited. Prints one line per peer: `<display> (seat: S · id: NAME · session: SID · transport: T)  alive\|down  pid P  send-to A,B  webhook HOST\|none  unread N`. Only the webhook's host is shown. With no peers it prints `no peers`. Live seatd seats that match no registration are listed too. `--json` prints the whole answer on one line. | [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerLines.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerLines.kt); [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt) |
| `prune [--stale-days N] [--purge] [--dry-run] [--json]` | `POST /api/peers/prune`. Retires owner-bound peers whose owner process ended, or whose seatd seat is gone.<br>• `--stale-days N` (a whole number of at least 1) also revokes persistent peers whose newest activity is older than N days. Activity means registration or the latest journal record.<br>• `--purge` also deletes their journals.<br>• `--dry-run` reports without changing anything.<br>• Prints `no stale peers`, `pruned N: a, b`, or `would prune N: a, b`. | [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt) |
| `revoke <name> [--purge]` | `DELETE /api/peers/{name}?purge=true\|false`. The key stops working first. Then the helper stops and `<settings dir>/peers/<name>/` is deleted. The journal under `<state dir>/peers/<name>/` is kept unless `--purge`. Prints `revoked <name>`. | [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt) |
| `rotate <name>` | `POST /api/peers/{name}/rotate`. Writes a new `peer.key`, and the old key fails at once. Prints the key file's path. | same |
| `webhook set <name> <url> [--bearer-file F]` | `PUT /api/peers/{name}/webhook`.<br>• The URL must be `https://` to any host, or `http://` only to `127.0.0.1`, `[::1]` or `localhost`. It may not carry a user, a password, a query or a fragment.<br>• `--bearer-file` is made absolute. The daemon reads it once, and it must be non-empty and at most 4,096 bytes.<br>• Each set mints a new signing secret.<br>• Prints the URL, then `  secret file <path>`. | [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerWebhookRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerWebhookRoutes.kt); [WebhookUrl.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/webhook/WebhookUrl.kt) |
| `webhook clear <name>`; `webhook test <name>` | Clear runs `DELETE /api/peers/{name}/webhook` and prints `cleared`. Test runs `POST /api/peers/{name}/webhook/test`, which pushes the test body now. It prints `pushed, HTTP 200`, or `failed, HTTP N: detail`, or `failed, no HTTP answer: detail`. A failed push still exits 0. A peer with no webhook gets 409 and exits 1. | same |
| `limit <name> <per-minute> <burst>`; `limit <name> --default` | `PUT /api/peers/{name}/limit`. Sets the peer's own send bucket: `burst` sends at once, refilled at `per-minute`. Both must be whole numbers, or it is a usage error. The daemon accepts 1–600 a minute and a burst of 1–100; anything else is a 400 and exits 1. `--default` restores 60 a minute with a burst of 20. Prints `<name> sends R a minute, B at once`. | [PeerLimitCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerLimitCommand.kt); [PeerLimitRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerLimitRoute.kt); [PeerLimits.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerLimits.kt) |
| `send [--as <name>] [--id ID] [--pid P [--proc-start S]] [--json] <to> <text\|->` | `POST /api/peers/self/send` as the resolved peer (see [Identity](#identity-for-send-inbox-and-status)).<br>• **Arguments:** exactly one target and one text. A text of `-` reads all of stdin. The text may not be blank and may be at most 32,768 bytes (413 above that).<br>• **Another machine:** a target `<peer>@<machine>` naming another machine is answered `unavailable` (503, exit 5) with `<machine> takes no peer messages from this machine: share mode carried them between machines and is removed`, and nothing is sent. A bound peer's `sendTo` (`*` or the whole address) and send rate are checked first. A target naming this machine, by its host name or `localhost`, is a local send. See [Peers on other machines](peers-and-harnesses.md#peers-on-other-machines).<br>• **Target:** `<to>` is a registered peer (name, session id, seat or display name), a running session, or a live seatd seat. A target that matches none is 404. One that is ambiguous, not running, has no socket, or is the sender itself is 409. One outside the sender's `sendTo` is 403.<br>• **`--id`:** must match `^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`. It makes repeats idempotent: the same id, text and target answers the first send again with `"repeat": true` and sends nothing. The same id with another text or target is 409.<br>• **Pin:** `--pid` (a whole number) and `--proc-start` (only together with `--pid`) refuse the send with 409 if another process now holds the target.<br>• **Output:** prints the `msgId`. `--json` prints the daemon's whole answer on stdout, and on a refusal it prints the refusal body there too. | [PeerCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCommand.kt); [PeerArgs.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerArgs.kt); [PeerSendRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRoute.kt); [PeerSendRequest.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRequest.kt) |
| `inbox [--as <name>] [--after N] [--limit N] [--ack] [--json] [--follow]` | `GET /api/peers/self/inbox?after=N[&limit=N]`.<br>• `--after` defaults to 0. `--limit` must be at least 1. Without `--limit` the daemon's page size of 50 applies, and above 200 the daemon answers 400 (exit 1).<br>• Prints each record as `#seq  time  headline`, followed by its text indented.<br>• `--json` prints each page as one JSON line instead. With `--follow`, that includes the empty pages.<br>• `--ack` posts `{"through": next}` after each non-empty page.<br>• `--follow` polls every 2 s from the returned cursor until interrupted.<br>• The default is one read, with no acknowledgement. | [PeerReader.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerReader.kt); [PeerLines.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerLines.kt); [PeerSelfRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSelfRoutes.kt) |
| `status [--as <name>] <msgId> [--json]` | `GET /api/peers/self/sent/{msgId}`. Prints the send's outcome on the first line. The second line is either `no problem reported` or `<receipt status> (detail) at <time>`. `--json` prints the stored record instead. An id this peer never sent is 404 and exits 1. | [PeerReader.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerReader.kt); [PeerMailbox.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerMailbox.kt) |
| `codex attach [<thread>] [--cwd DIR] [--codex-home DIR] [--peer-name NAME] [--json] [--hook]` | `POST /api/peers/codex`. Makes a Codex thread the peer `codex-<thread>`, or the existing binding's name, or `--peer-name`.<br>• **Thread:** the argument, else `$CODEX_THREAD_ID`, else `$CODEX_SESSION_ID`, else the hook payload's session id. It must be a UUID and is lowercased. With no valid thread at a terminal it is a usage error. With piped stdin it is a no-op (exit 0).<br>• **Home:** `--codex-home`, else `$CODEX_HOME`, else `~/.codex`.<br>• **Cwd:** `--cwd`, else the payload's `cwd`, else the current directory.<br>• **Owner:** the Codex process found in this command's ancestry.<br>• **Refusals:** 409 when that home's app-server is not listening or has not loaded the thread. At most 64 threads can be peers at once.<br>• **Output:** prints `attached <name>` with `session id`, `key file`, `socket` and `owner codex pid N` (or `none found above`), or the answer with `--json`. Nothing goes to stdout in hook mode. | [PeerCodexCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCodexCommand.kt); [PeerCodexRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerCodexRoutes.kt); [CodexPeer.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/codex/CodexPeer.kt); [CodexPeers.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/store/CodexPeers.kt) |
| `codex detach [<thread>] [--purge] [--hook]` | `DELETE /api/peers/codex/{thread}?purge=true\|false`. Finds the thread the same way as attach and revokes its peer. The journal is kept unless `--purge`. Prints `detached <name>`, or nothing in hook mode. A thread with no binding is 404. | [PeerCodexCommand.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCodexCommand.kt); [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt) |
| `mcp` | Runs the `splice-peers` MCP server over stdio and takes no arguments; any argument is a usage error.<br>• It answers `initialize` and `tools/list` itself, with no credential.<br>• It forwards each `tools/call` to `POST /mcp/splice-peers` with the key of the peer that its own process ancestry owns. That is the nearest ancestor that owns exactly one harness or Codex-thread peer, with `CODEX_THREAD_ID` breaking a tie. A tool argument never chooses the peer.<br>• With no live owner, a call returns an `isError` result whose text is `{"status":"unavailable","reason":"…"}`.<br>• Its six tools are `list_peers`, `send_peer_message` (`to`, `text`, optional `id`), `peer_status` (`msgId`), `read_peer_session` (`to`, optional `since`, `capture`, `lines`), `stop_peer_session` (`to`) and `resume_peer_session` (`to`, optional `session`).<br>• It exits 0 when stdin closes. | [PeerMcpStdio.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerMcpStdio.kt); [PeerMcpTools.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerMcpTools.kt) |

### Identity for send, inbox and status

The peer verbs choose the peer to act as in this order. The first one that applies wins.

1. The nearest ancestor process (up to 16 levels up) that is the owner of exactly one registered peer.
2. `SPLICE_PEER_KEY_FILE`, which is read as the key file. The peer's name is `SPLICE_PEER_NAME`, or else the key file's folder name.
3. `SPLICE_PEER_NAME`, which reads `<settings dir>/peers/<name>/peer.key`.
4. `CODEX_THREAD_ID`, which names the peer `codex-<thread>`.

If one of these binds the session, `--as` can be left out. A `--as` that names a different peer is refused (exit 1) with `cross-peer impersonation is not allowed`. Naming the same peer by its name, seat, display name or session id is fine.

Outside a bound session, `--as <name>` is required, and the management key must be readable (an operator shell). The name can be a peer name, a session id, a seat or a display name. If you give no identity, the command exits 1. A missing key file is reported as `… is not a registered peer` and exits 1. [PeerCall.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCall.kt)

### Peer exit codes

| Code | Meaning |
|---|---|
| `0` | Done. Also returned for `--help`, for a hook with no thread id, and for a failed `webhook test` push. |
| `1` | Refused. The daemon answered non-2xx (other than 429, 502 or 503), the management or peer key could not be read, an impersonation was refused, or arguments were bad in hook mode. |
| `2` | Usage error. The usage line is printed on stderr. Hook mode never returns 2. |
| `3` | The daemon is not answering on the control port. Also returned when it stopped answering after the request went up, which is reported as `it may have run`, so a retried send can arrive twice. |
| `4` | Over the send rate (HTTP 429, with `Retry-After` seconds). |
| `5` | HTTP 502 or 503: the peer's helper or the target's socket failed, the helper is not running, or the peer services are not wired yet. A later try may pass. |

[ControlAsk.kt](../../integrations/daemon-client/src/main/kotlin/splice/daemonclient/command/ControlAsk.kt); [HarnessHook.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/hook/HarnessHook.kt)

### Peer JSON output

`--json` always prints the daemon's answer as one line on stdout. Refusal reasons go to stderr as `splice peer: <reason> (<status>)`. Fields shown with `null` can be `null`.

`list --json`. A seat-only entry adds `"source": "seatd"` and optionally `activity`, has no `limit`, and its `transport` is `native`, `native-pipe` or `session-only`. For a registered peer, `transport` is `helper`, `native`, `native-pipe` or `codex`, and `seat` appears only when known.

```json
{"peers":[{"name":"gary","peerId":"gary","displayName":"gary","transport":"helper","sessionId":"6f1c2e1a-0b7d-4a51-9a33-2c1d5e8f0a11","pid":41233,"alive":true,"socket":"/run/user/1000/cc-socks/41233.sock","sendTo":["*"],"limit":{"perMinute":60,"burst":20},"webhook":{"url":"https://hooks.example.com/gary","enabled":true,"lastOutcome":"pushed"},"inbox":{"total":3,"unread":1}}]}
```

`attach --json`, the register answer. `displayName` and `seat` appear only when set; `socket` and `pid` can be `null`.

```json
{"name":"claude-1a2b3c4d","peerId":"claude-1a2b3c4d","sessionId":"6f1c2e1a-0b7d-4a51-9a33-2c1d5e8f0a11","keyFile":"~/.config/splice/peers/claude-1a2b3c4d/peer.key","socket":null,"pid":51022}
```

`codex attach --json`. `owner` is the Codex pid, or `null`.

```json
{"name":"codex-0f8e7d6c-5b4a-4392-8170-6e5d4c3b2a19","sessionId":"0f8e7d6c-5b4a-4392-8170-6e5d4c3b2a19","keyFile":"~/.config/splice/peers/codex-0f8e7d6c-5b4a-4392-8170-6e5d4c3b2a19/peer.key","socket":"/run/user/1000/cc-socks/52001.sock","pid":52001,"owner":49110}
```

`prune --json`:

```json
{"retired":["claude-1a2b3c4d"],"pruned":["gary"],"dryRun":false,"purged":false}
```

`send --json`. `status` is `accepted` or `queued` (HTTP 202) or `delivered` (HTTP 200). `repeat` appears only on an idempotent repeat. A refusal body is `{"error":"…"}`, and an unavailable target also carries `"status":"unavailable","reason":"…"`.

```json
{"msgId":"8c1d2e3f-4a5b-4c6d-8e7f-90a1b2c3d4e5","status":"accepted","to":{"name":"walk-a","sessionId":"6f1c2e1a-0b7d-4a51-9a33-2c1d5e8f0a11"}}
```

`inbox --json`, one page. `items` are journal records as stored. They come in four kinds:

- `message`: `id`, `from`, `auth`, `text`, `bytes` and `receipt`.
- `receipt`: `origMsgId`, `status`, `detail` and `from`.
- `webhook`: `ref`, `outcome`, `httpStatus` and `attempts`.
- `codex`: `ref`, `id`, `outcome`, `turn` and `detail`.

Every record carries `v`, `seq`, `at` and `kind`. `from` has `check` (`registered` or `unregistered`) and optionally `name`, `sessionId`, `address`, `claimedName` and `replyTo`.

```json
{"items":[{"v":1,"seq":7,"at":1764400000000,"kind":"message","id":"8c1d2e3f-4a5b-4c6d-8e7f-90a1b2c3d4e5","from":{"name":"walk-a","sessionId":"6f1c2e1a-0b7d-4a51-9a33-2c1d5e8f0a11","check":"registered"},"text":"PONG","bytes":4,"receipt":"delivered"}],"next":7,"unread":1}
```

`status --json`:

- `outcome` is what the send itself recorded: `submitted`, `queued`, `delivered`, `refused` or `failed`.
- `status` maps the receipt (or the outcome) to `accepted`, `queued`, `delivered`, `unconfirmed` or `unavailable`.
- `receipt` is `null` until a receipt arrives.

```json
{"msgId":"8c1d2e3f-4a5b-4c6d-8e7f-90a1b2c3d4e5","to":{"name":"walk-a","sessionId":"6f1c2e1a-0b7d-4a51-9a33-2c1d5e8f0a11"},"at":1764400000000,"outcome":"submitted","status":"delivered","reason":null,"detail":null,"receipt":{"status":"delivered","detail":null,"at":1764400000420}}
```

[PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt); [PeerRegisterRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerRegisterRoute.kt); [PeerCodexRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerCodexRoutes.kt); [PeerSendRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRoute.kt); [PeerSelfRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSelfRoutes.kt); [PeerMailbox.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerMailbox.kt); [JournalRecords.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/journal/JournalRecords.kt)

### Peer hooks

Three commands can run as a Claude Code or Codex hook process: `splice peer attach`, `splice peer codex attach` and `splice peer codex detach`.

**Hook mode.** A command runs in hook mode when either of these holds:

- You pass `--hook`.
- Stdin is not a terminal and holds one JSON object with `hook_event_name` (or `hookEventName`), or with `session_id` (or `conversationId`, `sessionId`).

When stdin is not a terminal, these commands read it whole, so do not pipe other data into them. The payload's `session_id` and `cwd` fill in the thread or session seed and the working directory.

**What changes in hook mode:**

- Nothing is written to stdout. Codex adds stdout to the model's context and reads a JSON object there as a decision.
- Bad arguments exit 1 with `splice hook: invalid hook arguments` instead of 2, because both harnesses treat exit 2 as "block this turn".
- A missing thread id exits 0 with `splice hook: no session id; leaving the session alone`. This also applies whenever stdin is piped.
- Any code 2 becomes 0.

[HarnessHook.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/hook/HarnessHook.kt); [StreamDevice.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/hook/StreamDevice.kt)

| Installed by | File | Event | Command |
|---|---|---|---|
| `splice setup` / `splice setup --update`, opt-in (see [Codex hooks](peers-and-harnesses.md#codex-hooks-installed-and-migrated-by-setup)) | `$CODEX_HOME/hooks.json`, else `~/.codex/hooks.json` | `SessionStart`, `UserPromptSubmit` | `splice peer codex attach`, timeout 30 |
| same | same | `SessionEnd` | `splice peer codex detach`, timeout 3 |
| Claude Desktop's managed launcher, which passes the file as extra settings | `<state dir>/desktop-hooks.json` | `SessionStart` | `<install bin>/splice peer attach --hook` |

Sessions that splice itself launches do not need a hook. At launch the daemon registers the Claude Code process as `cc-<pid>` and adds the `splice-peers` server to its command line as `--mcp-config=…`, which runs `splice peer mcp`. [CodexPeerHooks.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/CodexPeerHooks.kt); [CodexHookCommands.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/CodexHookCommands.kt); [DesktopHooks.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopHooks.kt); [DesktopPrograms.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPrograms.kt); [PeersMount.kt](../../app/src/main/kotlin/splice/app/control/peer/PeersMount.kt)

### Internal peer host

**Internal host:** `peer-host --settings DIR --state DIR --build VERSION --registry DIR [--registry DIR]... [--runtime DIR]`. This is not a user command. The process entry hands it over before the CLI's verb table is consulted.

**How the daemon starts it.** The daemon runs `java -Xmx128m -XX:+UseSerialGC -cp <jar> splice.app.MainKt peer-host …` with every standard stream discarded. How it detaches depends on the system:

- Under a systemd unit (with `systemd-run` on `PATH`), it runs in `systemd-run --user --scope --quiet --unit=splice-peer-host-<n> --slice=<mcpSlice>`.
- Otherwise it runs under `setsid` when that is available.

**Arguments.** `--settings`, `--state`, `--build` and at least one `--registry` are required. `--registry` can be repeated. For any other flag given twice, the last value wins. A missing required flag exits 64.

**Sockets.** `--runtime` selects where peer sockets go: `<runtime>/cc-socks/<pid>.sock`, or `/tmp/cc-socks` on macOS when no runtime is given. It falls back to `/tmp/cc-socks-<uid>/<pid>.sock` when there is no runtime folder or the path would pass 103 bytes.

**Lifecycle.**

- The host holds `<state dir>/peer-host/host.lock` and writes `host.json` there.
- It waits up to 20 s for an older build's host to release the lock. It exits 0 if the lock stays held or the folder cannot be made owner-only.
- It serves each `peer-host/start/<name>` request for its build, checking every 250 ms.
- On SIGHUP, every peer re-reads its `peer.json`.
- It exits 10 s after its last peer ends.
- On SIGTERM or SIGINT it stops every peer, allowing up to 15 s.

One host serves every peer of a state folder and outlives daemon swaps. [Main.kt](../../app/src/main/kotlin/splice/app/Main.kt); [HelperLaunch.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/HelperLaunch.kt); [PeerHostRun.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerHostRun.kt); [PeerHostFiles.kt](../../features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerHostFiles.kt); [PeerSockets.kt](../../features/sessions/src/main/kotlin/splice/sessions/peer/helper/PeerSockets.kt)

## Team-server administration

`splice server <noun> <verb>` runs the operator's actions on a team server. Each verb is one call to the local daemon's loopback control port, using the management key. The daemon holds the server's keys, people, ledger and budgets, so a key you mint or revoke takes effect on the listener's next request. Setup and policy are on [Team Server Mode](team-server-mode.md#the-splice-server-commands). No verb writes `[server]` or starts and stops the listener: the console's Server page does that through [`/api/server/status`, `configure`, `start` and `stop`](#local-daemon-control-and-console), and importing a key by its hash is `POST /api/server/keys/import`. [ServerCommand.kt](../../features/server/src/main/kotlin/splice/server/command/ServerCommand.kt)

An `<owner-id>` is an email or a [plain owner ID](team-server-mode.md#owners-without-an-email). Import and `map_to_person` are [HTTP API operations](team-server-mode.md#key-format-and-import), not CLI verbs or flags.

How the verbs parse and print:

- **Parsing.** Flags can come in any order. Each one can appear only once, and a valued flag takes the next word as its value. An unknown flag, a repeated flag, a missing value, or a positional where none belongs is a usage error. So is a bare `splice server` or an unknown noun or verb. A usage error prints the usage line to stderr and exits 2.
- **Output.** Text goes to stdout. `--json` prints the daemon's whole reply as one line of JSON instead. Refusals go to stderr as `splice server: <reason> (<status>)`, so `--json | jq` never reads one.
- **Times.** Text output shows times on your terminal's clock.

Exit codes, shared with `splice peer` and `splice mod` ([ControlAsk.kt](../../integrations/daemon-client/src/main/kotlin/splice/daemonclient/command/ControlAsk.kt), [PeerCall.kt](../../features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerCall.kt)):

| Code | Meaning |
|---|---|
| 0 | Done. |
| 1 | Refused: the daemon answered 4xx or another non-2xx not listed below, or the management key is missing or unreadable. A daemon with no running server mode answers 409 (`this daemon runs no server: splice.toml has no [server]`, `server mode did not start on <listen>: <why>`, or `server mode is stopped` after a live stop through `POST /api/server/stop`). |
| 2 | Usage error. |
| 3 | No daemon answered on the control port. Also used when the daemon stopped after a request body went up, in which case the request may have run. |
| 4 | The daemon answered 429. |
| 5 | The daemon answered 502 or 503. |

| Subcommand | Arguments, defaults and effect | Source |
|---|---|---|
| `key create --person <owner-id> [--name NAME \| --device NAME] [--expires DURATION] [--json]` | Mints a key for the person and prints it once. Text output puts the key alone on line one, then `for <person> (<name>), expires <time>. This is the one time it is shown: splice keeps only its hash.` `--name` is one line of at most 64 characters with no control characters. `--expires` is 1 to 9 digits plus `s`, `m`, `h`, `d` or `w` (`12h`, `30d`, `8w`). There is no default name or expiry. A minted key reads `spk_<8 lowercase letters and digits>_<40 letters and digits>`, and its prefix is `spk_<8>`. `--device` mints a [device key](team-server-mode.md#a-key-for-your-own-other-machine) for a machine of the person's own: 1 to 63 lowercase letters, digits or hyphens, starting with a letter or digit, and it takes the place of `--name`. A device that already holds a live key is a 409 that names that key. A bad email, name, device or duration is a 400 (exit 1). Calls `POST /api/server/keys`. | [ServerKeyVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerKeyVerbs.kt); [ServerLines.kt](../../features/server/src/main/kotlin/splice/server/command/ServerLines.kt); [ServerApi.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerApi.kt); [ServerKeyFormat.kt](../../core/src/main/kotlin/splice/core/topology/ServerKeyFormat.kt); [ServerLedgerConfig.kt](../../core/src/main/kotlin/splice/core/topology/ServerLedgerConfig.kt) |
| `key list [--person <owner-id>] [--json]` | Lists every key, or one person's, with no secrets. The text table has the columns `PREFIX PERSON NAME SOURCE CREATED LAST USED STATE`. `STATE` is `live`, `live until <time>`, `expired <time>` or `revoked <time>`. `SOURCE` is `operator`, `signin`, `browser` or `import`. An invalid owner ID is a 400. Calls `GET /api/server/keys[?person=]`. | [ServerKeyVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerKeyVerbs.kt); [ServerLines.kt](../../features/server/src/main/kotlin/splice/server/command/ServerLines.kt); [ServerKeys.kt](../../features/server/src/main/kotlin/splice/server/profile/ServerKeys.kt) |
| `key revoke <prefix>` | Revokes one key and prints `revoked <prefix> of <person>`. An unknown prefix is a 404 (exit 1). Calls `DELETE /api/server/keys/{prefix}`. | [ServerKeyVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerKeyVerbs.kt) |
| `key revoke-person <owner-id>` | Offboarding: revokes every live key of the person. Prints `revoked N keys of <person>`, or `<person> holds no live key, so none was revoked`. Calls `DELETE /api/server/people/{person}/keys`. | [ServerKeyVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerKeyVerbs.kt) |
| `person set <owner-id> [--inflight N\|default] [--rpm N\|default] [--tpm N\|default] [--upstream NAME] [--team NAME] [--commands a,b\|all\|default]` | Sets the person's own settings from their next turn. You must give at least one flag. Settings you leave out stay as they are.<br>`--inflight` and `--rpm` take a whole number of 0 or more, where 0 means no cap at all and overrides `[server.limits]`.<br>`--tpm` must be 1 or more.<br>`default` for a cap or for `--commands` takes the person's own setting back, so `[server.limits]` or their team's list holds again.<br>`--upstream ""` removes the upstream preference; a name must be one of the server's upstreams.<br>`--team ""` puts the person back on their email domain's team.<br>`--commands all` lifts the restriction. A comma list must name commands from `[server].commands` and overrides the team's list.<br>A cap that is neither a whole number nor `default` is a usage error (exit 2). The daemon's other refusals are 400 (exit 1).<br>Prints `<person>: turns in flight …, turns a minute …, tokens a minute …, upstream …, team …, commands …`. Calls `PUT /api/server/people/{person}`. | [ServerPersonVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerPersonVerbs.kt); [PersonApi.kt](../../features/server/src/main/kotlin/splice/server/routes/PersonApi.kt); [CommandAccess.kt](../../features/server/src/main/kotlin/splice/server/routes/CommandAccess.kt) |
| `team set <team> --commands a,b\|default` | Sets the commands the team's people may use, for everyone without their own `--commands`. `default` takes the team's list back, so its people may use every command. A list must be non-empty and every name must be in `[server].commands`. `all` is not a wildcard here. Prints `team <team>: commands a, b`. Calls `PUT /api/server/teams/{team}`. | [ServerTeamVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerTeamVerbs.kt); [TeamApi.kt](../../features/server/src/main/kotlin/splice/server/routes/TeamApi.kt) |
| `usage rows [--since D \| --from T --to T] [--person <owner-id>] [--json]` | Raw ledger rows, oldest first, for one person or everyone.<br>`--since` takes a duration (as above) and ends now.<br>`--from` and `--to` take ISO-8601 instants. Either can be left out (defaults: the first row, and now). `from` is included and `to` is not.<br>With no window you get every row. `--since` with `--from` or `--to` is a 400 (exit 1).<br>The text columns are `AT PERSON DEVICE MODEL ROUTE STATUS OUTCOME TOKENS MS ROUNDS TOOL_CALLS TOOL_MS ENDED_BY_LIMIT`, where `TOKENS` is prompt/cached/completion and `-` is a value the row does not have.<br>Calls `GET /api/server/usage/rows`. | [ServerUsageVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerUsageVerbs.kt); [UsageLines.kt](../../features/server/src/main/kotlin/splice/server/command/UsageLines.kt); [UsageWindow.kt](../../features/server/src/main/kotlin/splice/server/ledger/UsageWindow.kt) |
| `usage report [--since D \| --from T --to T] [--by GROUP] [--format json\|csv\|md]` | Requests, errors, tokens and cost for the window, grouped by `person` (the default), `team` (the team at the time), `current-team`, `day`, `model`, `command` or `device`. Rows refused before they named a model or command are grouped under `(no model)` or `(no command)`.<br>The CLI asks the daemon for JSON and draws the format itself. The default is `md`.<br>`md` and `csv` print only the groups table, with the columns `key, requests, errors, client_gone, prompt_tokens, cached_tokens, completion_tokens, cost_usd, reference_cost_usd, ended_by_limit`. `json` prints the whole report.<br>An unknown `--format` is a usage error (exit 2). An unknown `--by` is a 400 (exit 1).<br>Calls `GET /api/server/usage`. | [ServerUsageVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerUsageVerbs.kt); [UsageApi.kt](../../features/server/src/main/kotlin/splice/server/ledger/UsageApi.kt); [UsageReport.kt](../../features/server/src/main/kotlin/splice/server/ledger/UsageReport.kt); [UsageTables.kt](../../features/server/src/main/kotlin/splice/server/ledger/UsageTables.kt) |
| `usage export --now` | Exactly that word, and nothing else. Copies the ledger to `[server.export]` now and waits up to 30 minutes for every hourly file to be written. Prints `exported N rows in H hourly files to <to>`. With no `[server.export]` `to` it is a 409 (exit 1). A failed write is a 502 (exit 5). Calls `POST /api/server/usage/export`. | [ServerUsageVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerUsageVerbs.kt); [UsageExport.kt](../../features/server/src/main/kotlin/splice/server/export/UsageExport.kt) |
| `budget set --person <owner-id> \| --team <name> [--daily-usd N\|none] [--monthly-usd N\|none] [--action block\|warn]` | Give exactly one of `--person` and `--team`; neither or both is a usage error. Limits are positive USD amounts.<br>A cap or action you leave out keeps its current value. A new budget needs at least one cap, and its action defaults to `block`. `warn` reports going over but does not block.<br>`none` takes a limit back; a budget left with no limit is removed. Bad values are 400 (exit 1).<br>Prints `<scope> <name>: daily …, monthly … USD, <action> when reached; spent today …, this month … USD (ok\|over)`. Calls `PUT /api/server/budgets`. | [ServerBudgetVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerBudgetVerbs.kt); [BudgetLines.kt](../../features/server/src/main/kotlin/splice/server/command/BudgetLines.kt); [BudgetApi.kt](../../features/server/src/main/kotlin/splice/server/budget/BudgetApi.kt) |
| `budget remove --person <owner-id> \| --team <name>` | Removes the budget, so a person is held to `[server.budgets]` again. Prints `<scope> <name>: budget removed`. A person or team with no budget is a 400 (exit 1). Calls `PUT /api/server/budgets`. | [ServerBudgetVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerBudgetVerbs.kt); [BudgetApi.kt](../../features/server/src/main/kotlin/splice/server/budget/BudgetApi.kt) |
| `budget list [--json]` | Every budget with what was spent against it. The text columns are `SCOPE NAME DAILY MONTHLY ACTION TODAY MONTH STATE`. Calls `GET /api/server/budgets`. | [ServerBudgetVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerBudgetVerbs.kt); [BudgetLines.kt](../../features/server/src/main/kotlin/splice/server/command/BudgetLines.kt) |
| `audit [--tail N] [--json]` | The newest audit entries, oldest first within the slice. `N` must be a positive whole number (otherwise exit 2). The daemon's default is 100, and it clamps the count to 1–2,000. Text output is one line per entry: `<ts>  <actor>  <action>  <target>`, or `no audit entries recorded yet`. Calls `GET /api/server/audit[?tail=N]`. | [ServerAuditVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerAuditVerbs.kt); [ServerAudit.kt](../../features/server/src/main/kotlin/splice/server/audit/ServerAudit.kt) |
| `backup --now [--json]` | `--now` is required. Takes a state snapshot to `[server.backup]` and prints `backed up N state file(s) to <to> (<key>)`. With no `to` it is a 409 (exit 1). A failed snapshot is a 502 (exit 5). Calls `POST /api/server/backup`. | [ServerBackupVerbs.kt](../../features/server/src/main/kotlin/splice/server/command/ServerBackupVerbs.kt); [ServerBackupStore.kt](../../features/server/src/main/kotlin/splice/server/backup/ServerBackupStore.kt) |

`--json` shapes. `key list --json` prints `{"keys":[row…]}`. `key revoke --json` is not offered. A key row looks like this:

```json
{
  "prefix": "spk_ab12cd34",
  "person": "alice@example.com",
  "name": "laptop",
  "source": "operator",
  "device": null,
  "created_at": "2026-11-29T15:00:00Z",
  "expires_at": "2026-12-29T15:00:00Z",
  "last_used_at": null,
  "revoked_at": null,
  "superseded_by": null
}
```

`key create --json` prints `{"key":"spk_ab12cd34_…", …row}`. `name`, `device`, `expires_at`, `last_used_at`, `revoked_at` and `superseded_by` are `null` when they don't apply.

`usage rows --json`:

```json
{
  "window": { "from": "2026-11-29T14:00:00Z", "to": "2026-11-29T15:00:00Z" },
  "rows": [
    {
      "at": "2026-11-29T14:03:11Z", "person": "alice@example.com", "team": "example.com",
      "device": "laptop-a1b2c3", "command": "claude-team", "model": "claude-opus-4-5",
      "route": "messages", "upstream": "gpu-1", "status": 200, "outcome": "ok",
      "prompt_tokens": 1200, "cached_tokens": 800, "completion_tokens": 300,
      "ttft_ms": 410, "duration_ms": 5200, "prefill_tps": null, "decode_tps": 61.5, "cost_usd": 0.0123,
      "rounds": 1, "tool_calls": 0, "tool_ms": 0, "ended_by_limit": null
    }
  ]
}
```

Notes on the row fields:

- `route` is `messages` or `chat_completions`.
- `outcome` is `ok`, `upstream_error`, `client_gone`, `refused`, `cut_off` or `splice_error`.
- These fields can be `null`: `team`, `model`, `upstream`, `ttft_ms`, `prefill_tps`, `decode_tps` and `cost_usd`.
- `rounds` is how many requests Splice sent the provider for this one: 1 for an ordinary turn, more when Splice answered a tool inside it, 0 when none was sent. The tokens and the cost are the sum of all of them. `tool_calls` is the calls Splice answered and `tool_ms` how long the turn waited for them. All three are `null` on a row written before they were recorded.
- `ended_by_limit` names the limit that ended the turn between two of those requests: `person_budget`, `team_budget`, `tokens_per_minute` or `provider_budget` (the provider's own daily budget). The turn was still answered, so `status` is 200 and `outcome` is `ok`. It is `null` for every other turn and on a row written before it was recorded. In `usage report`, `ended_by_limit` is how many of the group's turns ended that way; they are not in `errors`.

`usage report --format json`:

```json
{
  "window": { "from": "1970-01-01T00:00:00Z", "to": "2026-11-29T15:00:00Z" },
  "by": "person",
  "groups": [
    { "key": "alice@example.com", "requests": 42, "errors": 1, "client_gone": 0, "prompt_tokens": 50000,
      "cached_tokens": 30000, "completion_tokens": 9000, "cost_usd": 1.84, "reference_cost_usd": null,
      "ended_by_limit": 0 }
  ],
  "fixed": [ { "provider": "gpu-pool", "hours": 24.0, "cost_usd": 48.0 } ],
  "totals": { "cost_usd": 1.84, "fixed_usd": 48.0, "actual_usd": 49.84, "reference_cost_usd": null }
}
```

A `fixed` entry carries `"source": "external"` when an external cost meter reported it.

`budget list --json` prints `{"budgets":[…]}` with this row shape:

```json
{ "scope": "person", "name": "alice@example.com", "daily_usd": 20.0, "monthly_usd": null,
  "action": "block", "spent_today_usd": 3.1, "spent_month_usd": 40.2, "state": "ok" }
```

`audit --json` prints `{"entries":[{"ts","actor","action","target","details"?}]}`. `actor` is `control` for loopback calls, or the admin's email for listener calls. `action` is, for example, `key.create`, `key.revoke`, `key.revoke_person`, `key.import`, `person.set`, `team.set`, `budget.set` or `budget.remove`.

`backup --now --json` prints `{"to","key","files","taken_at"}`.

### Server sign-in from a laptop

`splice login <server>`, `splice login <server> --key-stdin` and `splice logout <server>` are described with their flags in [Sign-in and provider keys](#sign-in-and-provider-keys).

The server address is normalised to `scheme://host:port`. The key is stored owner-only (0600) at `<state>/server-logins/<scheme>-<host>_<port>.key`, next to a `.json` record. Each command linked from that server reads the key through its `apiKeyHelper`, so a fresh sign-in reaches a running session the next time Claude Code asks.

Exit codes:

- **2:** `--no-browser` with a server, a repeated flag, or `--discard` without `--label` (the top-level parse miss).
- **1:** `--key-stdin` without a server address, `--label` with a server, a word that is not an http(s) address, a refused sign-in or a refused key. These are printed as `splice login: <why>`.

## Mod commands

`splice mod` manages TypeScript mods on the local daemon; `splice mod list` also prints the other extensions the daemon has (modes and the capabilities of splice.toml), each with how it runs and where it is declared. It calls `/api/mods` with the management key, and the daemon accepts only the management key for install, switch and remove. Exit codes are those of `splice server` above. Usage errors print `usage: splice mod install <folder|tarball> [--link] | list | remove <name> | enable <name> [--accept] [--grant <capability>] | disable <name>` and exit 2. A mod name is `[a-z][a-z0-9]*`, at most 40 characters. See [TypeScript mods](modes-and-extensions.md#typescript-mods). [ModCommand.kt](../../features/mods/src/main/kotlin/splice/mods/command/ModCommand.kt); [ModLines.kt](../../features/mods/src/main/kotlin/splice/mods/command/ModLines.kt)

| `splice mod …` | Arguments, defaults and effect |
|---|---|
| `install <folder\|tarball> [--link]` | Makes the path absolute and sends `{"source", "link"?, "bunPath"?}`. `bunPath` is `SPLICE_BUN` if set, else the first `bun` on `PATH`.<br>The daemon checks `mod.json` and `hooks/hooks.json`. A folder or a tar file (plain or gzip, whatever its extension) is copied into splice state with SHA-256 hashes. With `--link`, a folder is used in place without hashing; `--link` refuses a tarball.<br>A new mod is enabled and started, and the reply waits until it settles. Installing under an existing name replaces that mod. A source inside the mod state folder, or one that contains it, is refused.<br>Prints the declared capabilities and the copy or link notice, plus `Mods run as you, not in a sandbox.` |
| `list` | One line per mod: `<name> <version>: enabled\|disabled`, then its state (`starting`, `running`, `restarting`, `stuck`, `failed`) and why, the last handler error, dropped events, pipe lines and log lines, the Bun version, any notices, and each capability it lacks with the command that grants it. Ends with the count of events dropped during a daemon handover, when there were any. No `--json`. |
| `enable <name> [--accept]` | Enables and starts the mod. If a copied mod's files changed, the daemon refuses with 409 (exit 1) unless you pass `--accept`, which re-hashes the files and re-reads `mod.json`. |
| `enable <name> --grant <capability>` | Grants a capability the mod uses and was not granted; `--grant` may be repeated. A running mod is not restarted. `<name>` may be a project mod's listed name. |
| `disable <name>` | Stops the mod and keeps it installed. Takes no flags. |
| `remove <name>` | Deletes the managed copy, or forgets a linked folder without touching it. Its data store (`<state>/mods/data/<name>`) and logs (`mods/<name>.log` and `.log.1` under splice's logs folder) stay on disk. When they exist, splice prints a ready-to-paste `trash '…'` command. |

## Plugin commands

`splice plugin` works offline, with no daemon. It lays and inspects the bundled Claude Code plugin `splice@skills-dir` and four standalone agent skills: `splice`, `splice-peer`, `splice-mods` and `splice-desktop-policy`. An install or uninstall also removes a skill folder that an earlier release laid under a name since retired (`splice-usage`, now `splice`), where it carries splice's marker. It never overwrites a folder it did not lay. splice recognises its own files by a `.splice-managed` marker or a sentinel in each `SKILL.md`, and a symlinked folder counts as yours. Exits 0 when done, 1 when a target failed, and 2 for a usage error. `splice install` (bare or `--all`) and `splice upgrade --aftercare` lay the same files, and `splice uninstall --all` removes them. [PluginCommand.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/PluginCommand.kt); [SplicePlugin.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/SplicePlugin.kt); [SplicePluginResources.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/SplicePluginResources.kt); [SplicePluginFiles.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/SplicePluginFiles.kt); [PluginInstallWiring.kt](../../features/launch/src/main/kotlin/splice/launch/plugin/PluginInstallWiring.kt); [CapabilityAftercare.kt](../../features/setup/src/main/kotlin/splice/setup/capability/CapabilityAftercare.kt)

| `splice plugin …` | Arguments, defaults and effect |
|---|---|
| `install [--dir <path> \| --dir=<path>]` | Without `--dir`: lays `~/.claude/skills/splice` and `~/.agents/skills/<skill>` for each of the four skills, writing only files that differ. With `--dir`: lays only the plugin, at `<path>/splice`, and no agent skills. For each target it prints `Installed …`, `… already up to date …` or `Skipped …: existing files are not managed by Splice`, then `In Claude Code, run /reload-plugins or start a new session to load splice@skills-dir.` |
| `uninstall [--dir <path> \| --dir=<path>]` | Removes only splice's listed files and any folders they leave empty. Same targets as `install`. |
| `status` | `Bundled skills: …`, then one line per default target: `<label>: installed\|outdated\|not installed\|user-owned\|error (<why>) (<dir>)`. Exits 1 if any target is in `error`. |
| `show [skill]` | Bare: lists the bundled skills. With a name: prints that skill's `SKILL.md`. An unknown name exits 2. |

## MCP commands

`splice mcp` is not on the root usage menu, but these verbs are registered. A bare `splice mcp` or an unknown verb prints the usage line and exits 2. `status`, `move`, `import` and `sync` read and write files directly and need no daemon. The registry is `<state>/mcp-registry.json`. See [MCP Hub and Sync](mcp-hub-and-sync.md#import-your-existing-mcp-servers). [McpServiceCommand.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/McpServiceCommand.kt); [McpHarnessCli.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/McpHarnessCli.kt); [McpHarnessCliArgs.kt](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/McpHarnessCliArgs.kt); [McpUserRegistry.kt](../../integrations/storage/src/main/kotlin/splice/storage/mcp/McpUserRegistry.kt); [McpHarness.kt](../../core/src/main/kotlin/splice/core/mcp/McpHarness.kt)

| Invocation | Arguments, defaults and effect |
|---|---|
| `splice mcp status [--json]` | Takes no other words (otherwise exit 2). Lists splice's active MCP servers with their transport (the entry's `type`, else `http` for a URL, else `stdio`), the connected harnesses (remembered from the last sync), the harnesses detected on this machine, and the servers found in harness configs that are not yet active. Always exits 0. |
| `splice mcp move` | Imports every server found in Claude Code, Claude Desktop, agy and Codex that splice does not have, then syncs every harness detected here.<br>Prints `Moved N MCP server(s) into Splice.`, one line per server with the app it came from, and then what `sync` prints. Exits 1 if the registry could not be written or any harness failed.<br>`--offer` asks first and says nothing when there is nothing to move; with `--show` it only prints the command. `install.sh` uses both. |
| `splice mcp import [--from SOURCE[,SOURCE]...]... [--server NAME]...` | Imports harness registrations into the registry.<br>Sources (case-insensitive, repeatable, comma lists accepted): `claude-code` or `claude`, `claude-desktop` or `desktop`, `agy` or `antigravity`, `codex`, or `all`. The default is all four, and `manual` is refused.<br>A repeated `--server` keeps only those names; a blank name is a usage error.<br>Servers found under the same name are imported once.<br>Prints `Imported N MCP server(s) into Splice MCP (<file>):` and one line per server, or `No matching MCP servers found to import.` (exit 0). A registry write failure exits 1. |
| `splice mcp sync [--to HARNESS[,HARNESS]...]... [--import]` | Harnesses: `claude` (also `claude-code` and `claude-desktop`), `codex`, `agy` (also `antigravity`), or `all`, case-insensitive.<br>Without `--to`, splice syncs to the connected harnesses, or failing those the detected ones. If there are none it prints `No target harnesses found…` and exits 0.<br>`--import` first imports from every source.<br>Prints `Synced N MCP server(s) (H hosted via Splice MCP):` and `  <harness>: ok\|failed - <detail>`. Exits 1 if any harness failed. |
| `splice mcp stdio NAME` | The stdio bridge Claude Desktop starts. Takes exactly one non-blank name that does not start with `-`. It looks the server up in splice's own plan: a hosted server goes through splice's `/mcp/<name>` with the MCP access key, a server the daemon answers for Desktop goes through the control port, and a user URL server goes to its own URL and headers, with `${VAR}` and `${VAR:-default}` expanded. It then bridges stdin and stdout to streamable HTTP, or to legacy SSE for `type: "sse"`. Its messages go to stderr and never carry a header value or key. Exits 1 when the server is not active, is a stdio server, or a header cannot be sent; 0 or 1 by whether the bridge reached the server; 2 for a usage error. See [the stdio bridge](mcp-hub-and-sync.md#claude-desktop-gets-splices-servers-through-a-stdio-bridge). [McpStdioCommand.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/McpStdioCommand.kt); [McpStdioTargets.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/stdio/McpStdioTargets.kt) |
| `splice mcp install NAME --script FILE [--command COMMAND] [--codex-home DIR]` | Registers a regular file. The command defaults to `bun` and receives the script's absolute path as its only argument. |
| `splice mcp install NAME --launch-file FILE [--codex-home DIR]` | Reads a JSON descriptor with a non-blank `command` and an `args` array of strings. Optional: `cwd` (an existing directory) and `env` (a map of strings). An invalid descriptor or a separate `--command` exits 2. |
| `splice mcp install NAME --endpoint URL [--codex-home DIR]` | Registers an existing HTTP MCP server. This form accepts no launch flags. |

Rules for [installing a service](mcp-hub-and-sync.md#install-name):

- **Name.** Use 1–128 ASCII letters, digits, underscores or hyphens, without a leading hyphen. A name identifies one service across restarts and reinstalls.
- **Parsing.** Flags are strict pairs after `install NAME`. Repeated, unknown or unpaired flags exit 2. URLs must use `http` or `https` and have a host.
- **Codex home.** Splice uses `--codex-home`, then the saved home for this name, then `CODEX_HOME`. With none set, native refresh uses an existing `~/.codex` directory.
- **Storage.** Splice writes `<state>/mcp-services/NAME.json` (0600). Before replacing a changed registration it saves `NAME.json.bak-<12 hex>`. A write failure exits 1.
- **Refresh.** After saving, splice calls `POST /api/mcp/services/refresh` with the management key and waits up to 90 s. A successful refresh exits 0. With no daemon or key it exits 0 and the next boot picks up the registration. Other failures exit 1; the registration remains saved. Retry the same install.

[McpServiceRequestParser.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/McpServiceRequestParser.kt); [McpServiceRegistration.kt](../../features/setup/src/main/kotlin/splice/setup/mcp/McpServiceRegistration.kt); [McpServiceRegistry.kt](../../integrations/claude-code/src/main/kotlin/splice/client/mcp/McpServiceRegistry.kt)

`splice mcp status --json`:

```json
{
  "servers": [ { "name": "github", "transport": "http" } ],
  "connected_harnesses": [ "agy", "codex" ],
  "detected_harnesses": [ "agy", "claude", "codex" ],
  "available_to_import": [ { "name": "fs", "source": "claude-code", "transport": "stdio" } ]
}
```

`source` is `claude-code`, `claude-desktop`, `agy` or `codex`. The harness values are `claude`, `codex` and `agy`.

## Installed launchers and internal process entry points

### `splice-launch` dispatcher

`splice-launch` is a POSIX `sh` script. It is the physical file behind every installed command link (`claudex`, `claude-grok`, `splice`, `claude-splice`, a wrapped `claude`). It needs `curl` and a Java 21 `java`. It does no JSON work itself: it reads the daemon's answer in a line form. Its handshake markers are `SPLICE_SHIM_VERSION="shim-43"` and `SPLICE_GATEWAY_VERSION="0.7.3"`. Both are checked against the running daemon and the installed jar. Source: [splice-launch](../../app/src/main/dist/bin/splice-launch).

**Which command it runs as.** The command is `SPLICE_HEAD`, else the basename it was invoked as. A bare `splice-launch` becomes `claudex`.

| Command name | What happens |
|---|---|
| `splice` | The admin command. Every `splice ...` runs `java -jar <jar> ...`, `splice launch claude` and `splice launch claude-desktop` included. |
| `splice login ...` | Runs `login <args>` in the jar. If the arguments hold exactly one positional word (not counting `--label NAME` and `--discard`), that word is first recorded as a `login` launch for that command. |
| any head, door or remote command, `claude-splice` | Normal launch (below). Arguments after the name are Claude Code's. |
| `<command> login [args...]` (not `claude`, not `claude-splice`) | No daemon is contacted. It records the login and runs `java -jar <jar> login <command> [args...]`, so `claudex login --label work` runs `splice login claudex --label work`. |
| plain `claude` (the wrapped one) | It first checks which HOME owns the launcher, using `splice-launch-owner.json` beside the real launcher. If the launcher belongs to another HOME, it runs the real Claude Code named by that HOME's state link `claude-unwrapped` unwrapped, and warns `another HOME's wrapped claude is running Claude Code unwrapped`. Otherwise it launches through the daemon. If the launch cannot be routed, it prints the reason and the one line that runs Claude Code without splice, and exits 1. It never runs Claude Code unwrapped on its own. |
| `SPLICE_CLAUDE_SETTINGS` | If a command inherits an unreadable `~/.claude/settings.json`, choose `last` for the last good settings or `none` to run without the shared permissions and hooks. The latter changes other active sessions using the same command too. A terminal also offers to open the file for repair. |
| `SPLICE_NONINTERACTIVE=1` | No launch questions. Use the last good settings with a warning; without a copy the command exits 4 unless you explicitly chose `none`. If several native executables are found after a wrap record is lost, the first runs and the others are listed; the decision isn't saved. |

**Normal launch, in order.**

1. Resolve the state directory, control port, jar and Java (inputs below).
2. If a config edit makes the file unreadable, the launcher can still use this installation’s running version with its existing settings. It warns and names `splice check-config --fix`. It never stops or starts a daemon on that path. If the `splice.service` user unit exists and owns this HOME, the launcher starts the daemon through the unit. If the daemon runs a different release it restarts the unit and waits. Before it stops a stale daemon it asks the new jar to run `check-config`. Exit 3 means a refused `splice.toml`, and the running daemon is left up. Any other non-zero result also keeps it up.
3. If the unit does not own this HOME, or this shell selects a daemon of its own because any of `SPLICE_CONFIG`, `XDG_CONFIG_HOME`, `SPLICE_JAR`, `SPLICE_SHARE_DIR`, `SPLICE_STATE_DIR`, `CLAUDEX_STATE_DIR`, `SPLICE_CONTROL_PORT`, `CONTROL_PROXY_PORT` or `CONTROL_PORT` is set, it starts a detached daemon JVM itself. A state, port or `XDG_CONFIG_HOME` value that only repeats what the unit already uses selects nothing, so `splice restart` works from a Claude session. Its output goes to `<state>/../logs/daemon-boot.log`, owner-only and rolled once at 1 MiB. A version mismatch prints the last 15 boot-log lines and exits 1.
4. It warns, without blocking, when the daemon expects a different shim marker, and when `splice.toml` changed since the daemon booted (`splice restart`).
5. It posts `POST /launch/<command>` on the control port. The body is form-urlencoded, `Accept: text/x-splice-launch`, with the management key as bearer. A 529 is retried up to 8 times, waiting 0.2, 0.4, 0.8, 1.6 s and then 2 s each. Any other answer must start with `splice-launch 1`, or the launch fails with the daemon's words.
6. It applies the recipe and `exec`s the argv, so Claude Code is the terminal's foreground process. Any failure above is one line on stderr and exit 1. Otherwise the exit status is the launched program's.

**Request fields the shell sends.**

| Field | Value |
|---|---|
| `arg` | Repeated, one per caller argument, byte for byte. |
| `cwd` | The physical working directory. |
| `launch` | The shell's pid, which `exec` keeps. |
| `dangerouslySkipPermissions` | `true` only when `CLAUDEX_DANGEROUSLY_SKIP_PERMISSIONS=1`, else `false`. |
| `inheritedConfigDir` | The caller's `CLAUDE_CONFIG_DIR` when it is set, even if empty. |
| `noProxy` | `NO_PROXY`, or `no_proxy` when both are set. |
| `label` | One `NAME=value` per exported `SPLICE_LABEL_<NAME>`. |
| `modsOff` | `SPLICE_MODS_OFF`. |
| `noHold` | `SPLICE_NO_HOLD`. |

**Recipe records.** The recipe is one record per line. A value's backslash, newline and carriage return are written `\\`, `\n` and `\r`. The shell refuses a recipe with no `end` line or no `A` line.

```text
splice-launch 1
U ANTHROPIC_API_KEY
E ANTHROPIC_BASE_URL=http://127.0.0.1:3096/...
A /path/to/claude
A --model
A some-model
W a warning for the person
end
```

| Record | Meaning |
|---|---|
| `U name` | Unset an environment variable. |
| `E name=value` | Export it. A name that is not a plain identifier is skipped with a warning. |
| `A arg` | One argv word. The first is the program to run. |
| `W text` | One warning, printed as `splice: <text>`. |
| `end` | Last line. |

Three environment variables get special handling:

- **`MAX_THINKING_TOKENS`:** a non-empty value from the caller wins over the recipe's.
- **`ANTHROPIC_CUSTOM_HEADERS`:** merged with the caller's headers. The launcher drops its own earlier planted headers and keeps `x-splice-wrapper`.
- **`ANTHROPIC_AUTH_TOKEN`:** dropped before the recipe applies when it is `splice-lan`, the management key, the turn key, or the hash of a key that `splice rotate-key` retired. A token you set yourself is kept.

**Claude Code subcommands.** When the first caller argument is one of these, the recipe's environment applies. The recipe's flags are not put in front, the real Claude Code binary runs with your argv exactly as given, and no session is recorded. They are not `splice` verbs.

`agents`, `attach`, `auth`, `auto-mode`, `doctor`, `gateway`, `import`, `install`, `logs`, `mcp`, `plugin`, `plugins`, `purge`, `respawn`, `rm`, `setup-token`, `stop`, `kill`, `ultrareview`, `update`, `upgrade`.

**Client flags the recipe builder reads.**

- Bare `-c` or `--continue` resolves to this head's newest session in the current directory. If there is none, a new session starts with a warning.
- A named resume (`-r ID`, `--resume ID`, `-r=ID`, `--resume=ID`, `-rID`) can resolve a session name, or continue from a cross-head copy. A bare `-r` leaves the picker to Claude Code.
- A caller's `--effort LEVEL` or `--effort=LEVEL` stops the configured effort being injected. Otherwise the head's effort is passed as `--effort` for `low`, `medium`, `high`, `xhigh` and `max`. For `none` and `minimal` the recipe sets `CLAUDE_CODE_EFFORT_LEVEL=unset` instead.
- For `claude-splice`, `--profile NAME` and `--profile=NAME` are splice's own words. They are taken out before Claude Code sees the rest, and `--` ends splice's words. Giving it twice, or with no name, is refused with HTTP 400 and exit 1. `splice launch claude` reads its own `--profile` in the jar (a repeat or empty name exits 2 there) and starts `claude-splice` with `--profile <name>` in front.

Sources: [LaunchRecipeLines.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/LaunchRecipeLines.kt), [LaunchRoutes.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/LaunchRoutes.kt), [LaunchEffort.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/LaunchEffort.kt), [LaunchResume.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/LaunchResume.kt), [SideBySideLaunch.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/SideBySideLaunch.kt), [HeadBoundedContinue.kt](../../integrations/claude-code/src/main/kotlin/splice/client/resume/HeadBoundedContinue.kt), [InstallLinker.kt](../../features/launch/src/main/kotlin/splice/launch/install/InstallLinker.kt).

**Paths, port and JVM inputs.**

| Input | Behavior |
|---|---|
| `HOME` | A blank value falls back to the account's passwd home. The launcher leaves your `HOME` alone for the program it starts. |
| `SPLICE_SHARE_DIR` | Default `~/.local/share/splice`. |
| `SPLICE_JAR` | Default `<share>/splice.jar`. A missing jar fails with `jar not found ... (run: splice install, or set SPLICE_JAR)`. |
| `SPLICE_JAVA` | First choice for the Java that runs splice. Else `<share>/java` when it is executable (the link `install.sh` lays). Else `java` on PATH. Only splice's own JVM uses it. |
| State directory | `SPLICE_STATE_DIR`, then `CLAUDEX_STATE_DIR`, then `~/.splice/state`. An existing `~/.claude-codex/state` is adopted only when the new directory is absent, or when it has no `mgmt-key` and the old one does. |
| Control port | `SPLICE_CONTROL_PORT`, then `CONTROL_PROXY_PORT`, then `controlPort` in `<state>/config.json`, then `[daemon].control_port` in `SPLICE_CONFIG` (else `$XDG_CONFIG_HOME` or `~/.config`, then `splice/splice.toml`), then 3096. Empty env values are skipped. |
| `SPLICE_SUPERVISOR_UNIT` | Default `splice.service`. |
| `SPLICE_UNIT_WAIT_SECONDS` | Default 30. Non-numeric values use 30. How long a start or restart through the unit waits for `/health`. |
| `SPLICE_HANDOVER=off` | Disables shell handover supervision. Otherwise, when systemd hands the shell its sockets (`LISTEN_FDS`, `LISTEN_PID`), the shell stays the unit's main process. Each daemon then runs as its child, and `SIGHUP` starts the next daemon beside it. |
| `SPLICE_JVM_OPTS` | The daemon's JVM options. A set value replaces the default. The default is `-XX:+UseG1GC <bounds> -XX:MinHeapFreeRatio=20 -XX:MaxHeapFreeRatio=40 -XX:GCTimeRatio=4 -XX:G1PeriodicGCInterval=60000`. `<bounds>` is `-Xms1536m -Xmx16g -XX:G1HeapRegionSize=32m` when usable memory is at least 22,369,622 KiB, otherwise `-Xms512m -XX:MaxRAMPercentage=75`. Usable memory is RAM, or the container or cgroup limit if lower. The launcher always adds `-Djdk.console=java.base`, `-Duser.home`, `-XX:+ExitOnOutOfMemoryError` and `-XX:+HeapDumpOnOutOfMemoryError`. The daemon itself then points the heap dump at `<state>/splice-oom.hprof` and writes a rolling GC log (`<state>/../logs/gc.log`, 5 files of 20 MB), in the state it resolved from `splice.toml`, so no second JVM starts to find them. |
| `SPLICE_CLI_JVM_OPTS` | Options for every non-daemon command. Default: `-Xmx4g` when usable memory is at least 16 GiB, otherwise none. A set but empty value removes the default. |
| `CLAUDEX_DANGEROUSLY_SKIP_PERMISSIONS=1` | Sets `dangerouslySkipPermissions=true` in the request. Any other value is false. |
| `SPLICE_LOGIN_ORIGIN=hook` | Marks the recorded launch as a hook launch. Otherwise `other`. |
| `SPLICE_LABEL_*`, `SPLICE_MODS_OFF`, `SPLICE_NO_HOLD` | Passed to the daemon as above. |
| `SPLICE_LAUNCH_FUNCTIONS_ONLY` | Internal. When non-empty, the script defines its functions and runs none (used by tests). |

When the control port the launcher resolves is the same port as a `splice.service` that belongs to another HOME, it refuses and tells you to set `SPLICE_CONTROL_PORT` to an isolated port.

### Generated shims and wrappers

| Entry point | Argument handling and purpose | Source |
|---|---|---|
| `<state>/desktop-credential` | Owner-only (0700) `sh` script. Takes no arguments (it never forwards `"$@"`). It runs `SPLICE_STATE_DIR=<state> exec java -jar <jar> desktop credential`, so it holds no key. It is Desktop's `inferenceCredentialHelper`. | [DesktopPrograms.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPrograms.kt) |
| `<state>/desktop-launch <command> [args...]` | Owner-only `sh` script for a managed `processWrapper`. It does not call `splice desktop launch`. It restores the Desktop key (`<state>/desktop-key`) as `AWS_BEARER_TOKEN_BEDROCK`, `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN` only when `CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST=1` and the launch's base URL is this splice's `/door` or `/desktop` on loopback and the recorded control port. With seatd it also sets `SPLICE_STATE_DIR`, `SPLICE_CONTROL_PORT` and `SPLICE_FOREGROUND_OWNER`. It then runs `<share>/seatd/<seatd-version>/seatd-pipe --program desktop --harness-map <state>/desktop-harnesses.json --extra-settings <state>/desktop-hooks.json <command> [args...]` when that executable exists. If the seatd companion is not installed, it runs `<command> [args...]` as given. | [DesktopPrograms.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPrograms.kt), [desktop-launch.sh](../../features/desktop/src/main/resources/desktop-launch.sh), [DesktopShell.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopShell.kt) |
| `<state>/desktop-mcp NAME [args...]` | Owner-only script. It runs `<state>/desktop-mcp-relay`, a Perl relay, for a server the daemon answers itself. Otherwise, or with `SPLICE_MCP_BRIDGE=java`, it runs `java -jar <jar> mcp stdio "$@"`, the stdio bridge to any other MCP server of yours. Laid only when profile sync needs a bridged server. | [DesktopPrograms.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPrograms.kt) |
| `<state>/desktop-hooks.json` and `<door-login-dir>/splice-desktop-foreground.sh <start\|end>` | Laid with `desktop-launch`. The JSON (0600) is the extra Claude Code settings passed to the pipe: `SessionStart` (resume hook, `splice peer attach --hook`), the door login hooks, and `PreToolUse` and `PostToolUse` entries that run the foreground script. The script (0700) posts the phase to `http://127.0.0.1:<port>/hooks/foreground/<key>?phase=<phase>` with the turn auth header file and always exits 0. | [DesktopHooks.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopHooks.kt), [desktop-foreground.sh](../../features/desktop/src/main/resources/desktop-foreground.sh) |
| `~/.local/lib/splice/gemini/claude [args...]` | Antigravity shim, mode 0755. It is laid by `splice install` with no argument or `--all`, by `splice setup --update`, and by upgrade aftercare. A failure to lay it only prints a warning. `install.sh` does not write it itself. With the seatd companion installed, it runs `seatd-pipe --agy "$@"`. A missing companion on a Gemini Code selection triggers discovery, consented repair or setup guidance, never a Claude fallback. For project hosts and other pass-through launches it handles `--stands-in-for[=]<path>` by running that original program with the remaining arguments. If that flag is absent it searches `PATH` for the real `claude`. It skips itself and the splice launcher (using the state's `claude-head-wrap.json` binary instead), then tries `~/.local/bin/claude`. If none is found it prints `splice: the Gemini shim could not find the Claude Code executable it replaces` and exits 127. | [GeminiShim.kt](../../features/launch/src/main/kotlin/splice/launch/install/GeminiShim.kt), [gemini-fallback.sh](../../features/launch/src/main/resources/gemini-fallback.sh), [InstallCommand.kt](../../features/launch/src/main/kotlin/splice/launch/install/InstallCommand.kt) |
| `claude-splice` | `splice install` links `~/.local/bin/claude-splice` to the launch shim, the same way `splice` is linked. It runs as command `claude-splice`: Claude Code on the door, started by the shim with no JVM hop, no seat and no availability check. `splice launch claude` is the launch that reads the seat flags. `splice uninstall` removes it. | [SetupLaunchers.kt](../../features/setup/src/main/kotlin/splice/setup/wizard/SetupLaunchers.kt), [InstallLinker.kt](../../features/launch/src/main/kotlin/splice/launch/install/InstallLinker.kt) |
| Claude (Splice) desktop launcher | Offered by `splice setup` and `splice setup --update` (pre-selected on macOS when Claude Desktop is installed) and created on macOS by `splice desktop on`, `splice launch claude-desktop`, and `splice upgrade --aftercare` when Desktop is active. Linux writes `${XDG_DATA_HOME:-~/.local/share}/applications/ai.torad.claude-splice.desktop` with `Exec=<bin>/splice launch claude-desktop %U`. macOS writes `/Applications/Claude (Splice).app` when `/Applications` is writable (falling back to `~/Applications/Claude (Splice).app` and migrating a Splice-managed user-folder copy), whose script runs `exec <bin>/splice launch claude-desktop "$@"`. Each carries a "managed by splice" marker. A launcher you wrote yourself at that path is left alone, and `splice uninstall` removes only marked ones. | [SideBySideLaunchers.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/SideBySideLaunchers.kt) |
| `java -cp <jar> splice.codemode.CodeModeWorker [host]` | Legacy GraalJS reference worker. Accepts no argument or exactly `host`; anything else fails with `Unknown code-mode worker mode`. Both enter the same length-prefixed binary protocol on stdin and stdout. In qualification tests it runs from the non-shipping reference jar assembled for `:app:codeModeReferenceTest`; production releases carry no GraalJS engine and run the native host below. | [CodeModeWorker.kt](../../integrations/codemode/src/testFixtures/kotlin/splice/codemode/CodeModeWorker.kt), [CodeModeHostLauncher.kt](../../integrations/codemode/src/testFixtures/kotlin/splice/codemode/host/CodeModeHostLauncher.kt) |
| `codex-code-mode-host` (Windows: `.exe`) | Private bundled worker, not a PATH command. Splice unpacks the platform binary from the jar into a 0700 temp folder, checks its SHA-256 against the pinned manifest (release `0.179.0`), and starts it as `codex-code-mode-host --listen grpc+stdio://`, so the endpoint uses process streams and no port. It inherits the environment minus nine Codex-restricted variables. Splice passes no other flags. | [NativeHostArtifact.kt](../../integrations/codemode/src/main/kotlin/splice/codemode/nativehost/NativeHostArtifact.kt), [NativeHostReadiness.kt](../../integrations/codemode/src/main/kotlin/splice/codemode/nativehost/NativeHostReadiness.kt), [NativeHostLaunch.kt](../../integrations/codemode/src/main/kotlin/splice/codemode/nativehost/NativeHostLaunch.kt) |

**Desktop bridge argv.** What the Code-tab wrapper reads from Claude Code's words under `splice desktop launch` is listed with [`splice desktop`](#claude-desktop-splice-desktop).

**Internal parity runner.** The probe runner lives in its own executable `codemode-probes.jar` and is entered through `splice.codemode.probes.CodeModeProbeMainKt <tail>`; it is not part of the production jar or normal help. It requires exactly one of these tails. An argument miss throws, and there is no default mode. Output goes to stdout as JSON, and diagnostics go to stderr. Sources: [CodeModeProbeMain.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeProbeMain.kt), [CodeModeParityProbe.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeParityProbe.kt).

| Tail | Effect |
|---|---|
| `<reference-host-path>` (exactly one word, not starting with one of the fixture flags) | Runs the framed worker-parity protocol on stdin and stdout, with 4-byte little-endian length frames up to 64 MiB. It spawns the bundled native host only if the executable's SHA-256 equals the digest of the supplied reference file, else `Candidate native host identity differs`. It writes `{"type":"parity/identity","nativeHostPid":N}` to stderr. |
| `--installed-settings <nonce>` | Prints one JSON line, shown below. |
| `--current-core-fixture <nonce>` | Reads JSON lines on stdin and writes `{"nonce","id","result"}` per line. Operations are `exec_arguments`, `wait_arguments`, `tool_search_arguments`, `catalog_wait`, `model_metadata` and the code-mode core probe set. The nonce is not validated. |
| `--format-fixture <nonce>` | The nonce must be 32 lowercase hex characters. Reads JSON lines (`kind`, `content`, `cellId`, `error`, `maxOutputTokens`, `wallMillis`, `supportsOriginal`) and writes `{"nonce","input","content"}` per line. |
| `--gateway-fixture <case> <nonce> <state-dir> <phase>` | Runs a gateway history fixture and prints one JSON line. Cases: `history.append-only`, `history.restart`, `history.replay-is-not-steering`, `history.real-steering`, `history.cleared-results`. Phase: `single`, `write` or `read`. The nonce must be 32 lowercase hex characters. Exactly four words follow the flag. |
| `--native-gateway-fixture <case> <nonce> <state-dir> <reference-host-path>` | Runs a gateway fixture on the real native worker, verified by the reference host's digest. Cases: `runtime.current-scenario`, `runtime.deferred-search`, `runtime.head-settings`, `runtime.failed-tool-output-write`, `runtime.failed-tool-output-read`, `runtime.session-store`, `runtime.wait-suffix`. The nonce must be 32 lowercase hex characters. |

```json
{"nonce":"0123456789abcdef0123456789abcdef","controlPort":3096,"supervisorUnit":"splice.service"}
```

```json
{"schema":1,"caseId":"history.append-only","nonce":"0123456789abcdef0123456789abcdef","phase":"single","pid":12345,"scope":"production-provider-components","observed":{}}
```

A native gateway fixture prints `schema`, `caseId`, `nonce`, `pid`, `scope`, `retentionPerConversation`, `posted` and `outcome` for the session-store and wait-suffix cases. The other native cases print the shapes their own probes define. Probe sources: [CodeModeGatewayProbe.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeGatewayProbe.kt), [CodeModeGatewayNativeProbe.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeGatewayNativeProbe.kt), [CodeModeGatewayNativePlan.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeGatewayNativePlan.kt), [CodeModeParityCore.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeParityCore.kt), [CodeModeParityFormat.kt](../../integrations/codemode-probes/src/main/kotlin/splice/codemode/probes/CodeModeParityFormat.kt).

### Optional Linux x86-64 MCP binaries

| Binary | Argument surface and runtime behavior | Source |
|---|---|---|
| `splice-mcp-holder <socket> <command> [args...]` | Two required positional words: a Unix socket path, shorter than 108 bytes, and the server executable, which `execvp` resolves on `PATH`. The holder has no switches; every remaining word goes to the child. The child inherits the holder's environment and stderr. Its stdin and stdout are pipes that the holder joins to the socket, so the server outlives a daemon restart. The holder runs in its own session and ignores SIGHUP. It creates the socket owner-only, replacing any old file at that path, removes it on exit, and also listens on `<socket>.control`. Exit codes: 2 with fewer than two arguments; 127 when the server cannot start; 126 when the socket cannot be bound; 143 on SIGTERM, after passing it to the server; otherwise the server's own status (128 + signal if it was killed). | [Holder.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/holder/Holder.kt); [HolderProtocol.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/holder/HolderProtocol.kt) |
| `splice-mcp-front --hub DIR --control-port PORT [--port PORT] [--resume FILE]` | `--hub` (`<state>/mcp-hub`) and a numeric `--control-port` are required.<br>The argv is read in strict pairs from the first word, so each flag needs its value right after it. Unknown pairs and an unpaired last word are ignored, and the last value wins for a repeated flag.<br>The front adopts systemd's socket (fd 3) when `LISTEN_FDS=1` and `LISTEN_PID` is its own pid. Otherwise it binds `127.0.0.1:<--port>`; there is no default port.<br>`--resume` is internal: an in-place upgrade re-runs the binary with it to read `<hub>/front-exec.json`. If that file can't be read, the front starts its listener the ordinary way.<br>It reads the MCP bearer from `<hub>/access-key` (owner-only, 64 lowercase hex) and the management key from `<state>/mgmt-key`. Logs go to stderr prefixed `splice-mcp-front:`.<br>Exit codes: 2 for a missing or invalid required flag; 3 with no listening socket; 0 after SIGTERM or SIGINT, once calls in flight finish or 10 s pass. | [Main.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/front/Main.kt); [Upgrade.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/lifecycle/Upgrade.kt); [Io.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/io/Io.kt) |

**Units.** `splice install --all` lays three units on Linux: `splice-mcp-front.socket`, `splice-mcp-front.service` and `app-mcp.slice`.

- **Socket:** `ListenStream=127.0.0.1:3095` with `Accept=no`.
- **Service:**
  - It runs `--hub ${SPLICE_MCP_HUB} --control-port ${SPLICE_MCP_CONTROL_PORT}`.
  - Its built-in defaults are `%h/.claude-codex/state/mcp-hub` and `3096`. `EnvironmentFile=-%h/.config/splice/mcp-front.env` overrides them, and `splice init` and `splice install --all` write that file.
  - It also sets `ExecReload=/bin/kill -USR2 $MAINPID`, `MemoryMax=128M`, `Restart=always`, `RestartSec=1` and `UMask=0077`.
- **Slice:** `MemoryHigh=12G`, `MemoryMax=16G` and `MemorySwapMax=4G`.

A running front keeps the values it started with. A changed `mcp-front.env` takes effect at the next start of the service, and that restart drops every session's MCP connection. [splice-mcp-front.socket](../../features/lifecycle/src/main/resources/splice/lifecycle/hub/splice-mcp-front.socket); [splice-mcp-front.service](../../features/lifecycle/src/main/resources/splice/lifecycle/hub/splice-mcp-front.service); [app-mcp.slice](../../features/lifecycle/src/main/resources/splice/lifecycle/hub/app-mcp.slice); [McpFrontEnv.kt](../../app/src/main/kotlin/splice/app/McpFrontEnv.kt); [HubUnits.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/hub/HubUnits.kt)

**In-place upgrade.** `systemctl --user reload splice-mcp-front.service` sends USR2. The front keeps serving every session and waits for a moment when no call is in flight, so a long call delays only the upgrade. It then saves its state and the descriptor handoff and re-runs the binary with `--resume`. The pid, the listening socket, the session connections and the holder links all carry over. If anything fails, the old code keeps running and the front logs why. `splice upgrade` and `install.sh` reload a running front after swapping the pair.

**Packaging.** The two programs are Kotlin/Native Linux x86-64 builds and are installed only as a pair beside `splice.jar`. At boot the daemon uses the hub only when all of these hold: the machine is Linux x86-64, both binaries are executable, and `systemctl --user is-system-running` reports `running` or `degraded`. Otherwise it logs the first reason that failed and hosts MCP servers in-process. [build.gradle.kts](../../integrations/mcp-hub/build.gradle.kts); [McpHubGate.kt](../../integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubGate.kt); [McpHubWiring.kt](../../app/src/main/kotlin/splice/app/McpHubWiring.kt); see [The hub: front and holders](mcp-hub-and-sync.md#the-hub-front-and-holders).

### Repository-only Desktop sandbox

`desktop-sandbox` is internal repository tooling. It is not a `splice` verb, an installed binary or a Desktop shim. Run it with `bun tools/desktop-sandbox/main.ts <command>`; no arguments, `help`, `-h` or `--help` print the usage text. It runs on Linux only, and `xvfb` or `Xephyr`, `xdotool`, `ffmpeg`, `dbus-run-session`, `java` and `/usr/lib/claude-desktop/claude-desktop` must be installed. It runs the installed Claude Desktop against a private daemon with a private display, D-Bus session, HOME, `XDG_*` and `CLAUDE_CONFIG_DIR`. It uses free loopback ports for the control and head ports.

- **Jar:** it uses `SPLICE_JAR` if that file exists. Otherwise it looks for `app/build/libs/app-all.jar`, which `:app:shadowJar` writes.
- **Machine-wide managed settings:** Claude Code and Desktop read `/etc/claude-code` and `/etc/claude-desktop` at fixed paths that no variable moves, so the sandbox cannot hide them with its environment. When either folder exists, the sandbox starts Desktop inside a private mount namespace (`bwrap`) where both are empty, and points splice's own reads of them at empty files inside the root. Without `bwrap` it prints `sandbox warning:` naming the folders Desktop will read, and goes on. It never changes those folders.
- **Root:** every command accepts `--root DIR` or `--root=DIR`, and the last one wins. The root is stripped from the arguments before they are read, so `splice ... --root` cannot pass that flag through. The default root is `<tmp>/splice-desktop-sandbox`. The root is canonicalized through symlinks, and the command refuses `/`, your home, or any path that contains or sits inside `~/.claude`, `~/.splice`, `~/.local/share/keyrings`, `$XDG_CONFIG_HOME/{Claude,Claude-3p,splice}`, or the `CLAUDE_CONFIG_DIR`, `SPLICE_STATE_DIR` or `SPLICE_CONFIG_DIR` values. The message starts `sandbox refused:`. State is kept in `<root>/sandbox.json`.
- **Failures:** any error prints its message to stderr and exits 1.

| Subcommand | Arguments, defaults and effect |
|---|---|
| `start [--watch] [--no-app]` | Creates the root's folders (0700), starts Xvfb (or a nested Xephyr window with `--watch`), a daemon on a generated `splice.toml` with one `sandbox` head, and, unless `--no-app`, Desktop. It prints the `sandbox.json` object: `root`, `display`, `displayPid`, `displayStart`, `controlPort`, `headPort`, `daemonPid`, `daemonStart`, `desktopPid` (null with `--no-app`), `desktopStart`, `jar` and `watch`. Each `…Start` is when that process began, so that a stop never ends another program that got its number. |
| `shot [PATH]` | Captures the display with `ffmpeg` and prints the absolute path. Default is `<root>/shot-<timestamp-ms>.png`. |
| `click <x> <y>` | Moves the pointer and clicks button 1. Both coordinates are required. |
| `type <text>` | Types the remaining words joined by spaces. Text is required. |
| `key <keysym>` | Sends one X key symbol, for example `Return`. |
| `splice [args...]` | Runs `java -jar <jar> <args>` in the sandbox environment (60-second limit) and exits with its status. |
| `relaunch` | Stops Desktop and starts it again in the running sandbox. Prints `relaunched desktop pid=<pid>`. |
| `stop [--clean]` | Stops Desktop, the daemon and the display, then prints `stopped`. `--clean` also deletes the root. |
| `check` | Runs an unattended round: start without the app, post `/api/desktop/on` with `replace_default: true` (`--model claude-sandbox--sandbox-model` using the host runtime on PATH), launch Desktop, wait up to 90 seconds for it to ask the sandbox door, take a screenshot, stop Desktop and run `splice desktop off`. It prints `step:` lines and `PASS`. Without `--root` it uses a fresh temp root and removes it afterward. With `--root` it keeps the root. |

Sources: [main.ts](../../tools/desktop-sandbox/main.ts), [paths.ts](../../tools/desktop-sandbox/lib/paths.ts), [runtime.ts](../../tools/desktop-sandbox/lib/runtime.ts).

## Bootstrap installer and release package

`install.sh` is a Bash script, not `splice install`. It takes one argument, `--check` (below); there is no other option and no `--help`, and any other arguments are ignored. Its inputs are environment variables. It is run as `./install.sh` from a checkout or as `curl -fsSL https://splice.torad.ai/download/install.sh | bash`. It runs with `set -euo pipefail`, so `HOME` must be set. Linux, WSL2 and macOS are supported. Native Windows shells (MINGW, MSYS, Cygwin) get WSL2 guidance and exit 1, and any other platform exits 1. A checkout is detected only when `settings.gradle.kts` sits beside the script. Source: [install.sh](../../install.sh).

**`--check [--json]`** prints what installing that release would change on this machine, and installs nothing: `curl -fsSL https://splice.torad.ai/download/install.sh | bash -s -- --check`. It downloads the release's jar into a temp folder, checks it against `sha256sums.txt`, runs that jar's own `splice upgrade --check` (with `--json`, `splice upgrade --check --json`) and removes the folder. The share folder and the command folder are not touched. It is how to see the plan of a release before upgrading to it: the release that is installed cannot print the plan of one it has not seen. What the script itself says goes to stderr, so stdout is what the release answered, and the exit code is the release's. It needs a Java 21+ on the machine and does not download one; with none it says so and exits 1. `SPLICE_VERSION`, `SPLICE_RELEASE_BASE_URL` and `SPLICE_JAR` name the release as they do for an install; in a checkout it needs `SPLICE_JAR`.

| Input | Default and effect |
|---|---|
| `SPLICE_SHARE_DIR`, `SPLICE_BIN_DIR` | Artifact directory (default `~/.local/share/splice`) and link directory (default `~/.local/bin`). They are passed on to the jar's `init`, `install --all` and `doctor`, with `-Duser.home=$HOME`. |
| `SPLICE_JAR`, `SPLICE_SHIM` | An explicit jar is copied in. A matching launcher is then taken from `SPLICE_SHIM`, or the first of `<jar dir>/splice-launch`, the checkout's launcher or `<share>/splice-launch` whose shim marker and release both match the jar. If none match, the matching `splice-launch` is downloaded for the jar's own version. With no `SPLICE_JAR` in a checkout, the installer runs `./gradlew -q :app:shadowJar` (plus the two hub binaries on Linux x86-64) and copies `app/build/libs/app-all.jar`. Outside a checkout it downloads. A jar built on one machine holds only that machine's code-mode host unless it was built with `-Psplice.allPlatforms=true`. Before anything is replaced the installer asks the jar (`check-code-mode`): where `splice.toml` has code mode on and the jar lacks this machine's host, it prints the reason and the fix and installs nothing; with no provider using code mode yet, it installs and says what the jar lacks. |
| `SPLICE_VERSION`, `SPLICE_RELEASE_BASE_URL` | In download mode the base is `SPLICE_RELEASE_BASE_URL` (trailing `/` removed). Otherwise it is `https://splice.torad.ai/download/v<version>` (leading `v` optional), else `.../latest`. The installer downloads `sha256sums.txt`, then this platform's jar (`splice-linux-amd64.jar`, `splice-linux-aarch64.jar` or `splice-darwin-aarch64.jar`) if the sums list it. Otherwise it takes `splice.jar`, which an Intel Mac always does. The `splice-launch` launcher is downloaded as a separate asset. The Linux x86-64 hub pair is downloaded too, if listed. |
| `SPLICE_JAVA`, `JAVA_HOME`, `PATH` | The first Java 21 or newer wins. Candidates, in order: `SPLICE_JAVA`, `<share>/java`, `java` on PATH (a Mac's `/usr/bin/java` is skipped), `$JAVA_HOME/bin/java`, `/usr/libexec/java_home -v 21+`, then `/usr/lib/jvm`, `/Library/Java/JavaVirtualMachines`, Homebrew openjdk, SDKMAN, `~/.jdks`, mise and asdf. With none, it downloads Temurin `jdk-21.0.13+9` (a JRE, about 50 MB) into `<share>/runtime`, checks its pinned SHA-256, and links the chosen Java at `<share>/java`. The java on PATH is never changed. No JRE is offered on Alpine/musl or for CPUs Temurin does not build. |
| `SPLICE_NO_JAVA_DOWNLOAD=1` | Never download Java. A checkout build without `SPLICE_JAR` also never downloads, because it needs a JDK. The installer then prints the package-manager fix (default off) and exits 1 if Java 21+ is still missing. |
| `SPLICE_NONINTERACTIVE=1` | Skip installer prompts. Prompts require both stdin and stdout to be terminals. |
| `SPLICE_SEATD=yes` or `no` | Install seatd or skip the download, overriding the saved choice. |
| `SPLICE_DOWNLOAD_STALL_S` | Seconds without data before a try ends (default 60). Each file is downloaded with `curl -C -` resume and a 30-second connect timeout. A try that ends is resumed, and the install exits 1 after 3 tries in a row that get no further. An HTTP error (curl exit 22 or 37) exits 1 at once. |
| `SPLICE_CONFIG`, `XDG_CONFIG_HOME` | Only used to find `splice.toml` before `init`, to choose between `splice setup` and `splice setup --update` in the closing hint, and to decide whether to offer a daemon restart. |

**What it does, in order.**

1. **Checks.** It checks the platform, then prints a ✓ or ✗ line for Java, `curl` and `claude`. A missing `curl` or `claude` is counted and reported but does not stop the install. On a terminal it offers to run each fix, defaulting to no.
2. **Obtain.** It obtains Java, the jar and the launcher, and for Linux x86-64 the `splice-mcp-holder` and `splice-mcp-front` pair. Both hub files must be present, or neither is installed.
3. **Verify downloads.** Every downloaded file must match `sha256sums.txt`, or the install exits 1. No runtime `gh` or GitHub API calls are made.
4. **Check the pair.** The candidate jar must print `splice <release>` for `version`. Its `shim-version` and release must match the launcher's `SPLICE_SHIM_VERSION` and `SPLICE_GATEWAY_VERSION` markers, or the install exits 1 before changing anything. A launcher older than `shim-26` is refused when the chosen Java is neither `SPLICE_JAVA` nor the java on PATH. The candidate's boot check reports parts that are off. A terminal offers to fix `splice.toml` and check again. A failed boot check prevents activation. The installer settles the optional seatd download under the install lock.
5. **Commit.** It backs up any existing jar and launcher, then replaces `<share>/splice.jar` (0644) and `<share>/splice-launch` (0755) together. It then moves in the hub pair (0755), copying the old pair aside first. If the hub pair cannot be moved, none is kept, and splice keeps MCP in-process.
6. **Link.** It runs `splice init`, then `splice install --all`. `install --all` links all free names, asks about conflicts, lays the Antigravity shim, and on Linux writes service units only if Splice owns the `splice` command.
7. **Reload and re-check.** It reloads `splice-mcp-front.service` with `systemctl --user reload` if that unit is active. It then fails the install if `<bin>/splice` is missing or dangling.
8. **Record.** It writes `<share>/managed-install` (content `install.sh`, which lets the daemon's auto-update replace this install). It keeps a pristine copy under `<share>/releases/<version>/` and sets `releases/current`. The previous release becomes `releases/previous`, the target of `splice upgrade --rollback`. Failing to keep the copy only warns.
9. **Doctor.** It runs `splice doctor`. Its findings are printed as next steps and never fail the install.
10. **Daemon restart.** When a `splice.toml` and a jar already existed and the terminal is interactive, it asks `[Y/n]` whether to restart the running daemon with `splice restart`. A daemon that is already running otherwise keeps the old build until restarted.
11. **Next step.** It prints the next command (`splice setup`, or `splice setup --update` if a config existed) and says to add `<bin>` to PATH if it is missing.

**Rollback and exit codes.** Exit 4 from `install --all` means a command was left out; the installer keeps the other links. A failed commit, a failed `init` or `install --all`, or a missing `splice` link restores the previous jar, launcher and hub pair, prints `... previous installation restored` and exits 1. If the restore itself fails, the backups are kept and the exact `mv` and `rm` commands to finish by hand are printed. A blocked configuration repair or failed seatd download requiring an answer off a terminal exits 4. A normal finish exits 0, even if `doctor` or the seatd offer reported something. Nothing in the script reports success before `<bin>/splice` exists.

**Release package.** `:app:stageRelease` stages `dist/` from the shadow jar, which Gradle builds as `app/build/libs/app-all.jar` from `splice.app.MainKt`. It refuses a jar that lacks any of the four platforms' pinned native code-mode hosts, or that carries legacy GraalJS runtime entries. The version, the release tag and `bun.lock` must agree. Each jar must print `splice <version>`. Each platform jar must hold only its own platform's native host. The staged set is, in this order:

- `splice.jar`, the jar of all four platforms' native code-mode hosts: `linux-amd64`, `linux-aarch64`, `darwin-aarch64`, `windows-amd64`.
- The four platform jars `splice-linux-amd64.jar`, `splice-linux-aarch64.jar`, `splice-darwin-aarch64.jar` and `splice-windows-amd64.jar`, each holding only that platform's native code-mode host.
- `splice-launch`, `install.sh`, `splice-mcp-holder`, `splice-mcp-front`.
- `LICENSE`, `THIRD_PARTY_NOTICES.md`, `THIRD_PARTY_LICENSES.txt`, `PROVENANCE.md`.
- `bom.cdx.json` and `dependency-licenses.json`.
- The four required seatd archives named in `tools/release/seatd.json`. Set `SPLICE_SEATD_ASSETS` to their directory before staging.
- `sha256sums.txt`, written last over the staged files in that order.

The installer, launcher and hub pair are 0755. Everything else is 0644. The platform-jar list describes jar payloads, not `install.sh` support for native Windows.

[release.yml](../../.github/workflows/release.yml) runs automatically on a merge to `prod`. Its steps, in order:

1. Resolve the version from `SPLICE_GATEWAY_VERSION` in the launcher and check `releases.json` + git tags.
2. Run the repository gate (`ci.yml`) in parallel with bundle assembly.
3. Build the jar, place the committed qualified hub pair (`bun tools/release hub place`), fetch the reviewed seatd archives, stage the bundle, and accept it (`bun tools/release accept --with-seatd`).
4. Check each hub binary's hash against `tools/release/mcp-hub.sha256`.
5. In the `prod`-only GitHub Environment, verify the transferred checksums and attest the checksums + CycloneDX SBOM for `splice.jar`.
6. Publish the verified bundle and updated `releases.json` directly to Cloudflare R2 (`splice.torad.ai/download`) via `bun tools/release publish "$RESOLVED_VERSION" --dist dist`.
7. Verify `releases.json` and `sha256sums.txt` live on `splice.torad.ai/download`, then create the `v<version>` git tag at the exact released commit (no GitHub Release).

The files are served directly from `splice.torad.ai/download`. The `bun tools/release` verbs are `accept`, `beta`, `hub`, `local`, `notes`, `promote`, `publish`, `seatd` and `verify`. It exits 0 on success, 1 when a check said no, and 2 for an unknown verb or no verb. Sources: [build.gradle.kts](../../app/build.gradle.kts), [IsolatePlatforms.kt](../../build-logic/src/main/kotlin/splice/release/IsolatePlatforms.kt), [index.ts](../../tools/release/index.ts), [seatd.json](../../tools/release/seatd.json), [release.yml](../../.github/workflows/release.yml).

## HTTP API

Choose the listener first: the same path on another listener can require a different credential. Braces name path parameters; query strings are optional unless noted.

Probe the local daemon without a key, then read a keyed route with the management key:

```bash
curl -fsS http://127.0.0.1:3096/health
curl -fsS -H "Authorization: Bearer $(cat ~/.splice/state/mgmt-key)" \
  http://127.0.0.1:3096/api/accounts/availability
```

Installs made before v0.4.0 keep the management key at `~/.claude-codex/state/mgmt-key` (see [Keys and the control plane](console-and-sessions.md#keys-and-the-control-plane)).

### Listeners and credentials

| Listener | Bind and default | When present |
| --- | --- | --- |
| Local daemon control, console and local inference door | HTTP `127.0.0.1:3096`. The port comes from `[daemon].control_port`, or from the `controlPort` knob when that key is absent (`SPLICE_CONTROL_PORT` or `CONTROL_PROXY_PORT` set it). One socket serves all three. | Always, once the daemon boots. It binds the port itself, or serves a listening socket that a socket manager handed over. Sources: [Knob.kt](../../core/src/main/kotlin/splice/core/config/Knob.kt), [Topology.kt](../../core/src/main/kotlin/splice/core/topology/Topology.kt), [ControlListen.kt](../../app/src/main/kotlin/splice/app/control/ControlListen.kt), [ControlEngine.kt](../../app/src/main/kotlin/splice/app/control/engine/ControlEngine.kt). |
| Individual head | HTTP `127.0.0.1:<port>`, from `[heads.<key>].port`. There is no listener per provider by default: a fresh topology declares no heads. When you add a head, splice picks the first free port at or above 3099. The legacy `port` (Codex, `CODEX_PROXY_PORT`) and `grokPort` (`GROK_PROXY_PORT`) knobs default to 3099 and 3100. They are not universal bindings. | One socket per started head. A head can also serve a socket that was handed over. Sources: [HeadConfig.kt](../../core/src/main/kotlin/splice/core/topology/HeadConfig.kt), [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt), [AddPortChoice.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddPortChoice.kt), [Knob.kt](../../core/src/main/kotlin/splice/core/config/Knob.kt). |
| Server mode | **No default port.** You set `[server].listen = "host:port"` explicitly (`0.0.0.0:3443`, `[::]:3443`, a host name). It is plain HTTP unless `[server]` names both `tls_cert` and `tls_key` (PEM, with the key unencrypted PKCS#8), in which case it serves HTTPS itself. | A separate listener, only when `listen` parses and the listener opens. A failure to open is logged, every `splice server` verb then answers 409 with the reason, and the rest of the daemon keeps serving. On Linux under `splice.service`, when the host is an IP literal, `splice restart` lays `splice-server.socket` (`FileDescriptorName=server`) and the daemon adopts that socket, so a handover keeps accepting while the old daemon drains. With a host name, the listener binds its own address. `splice listeners` lists it as role `server`. [ServerConfig.kt](../../core/src/main/kotlin/splice/core/topology/ServerConfig.kt); [DaemonServer.kt](../../app/src/main/kotlin/splice/app/server/DaemonServer.kt); [RestartTopology.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/RestartTopology.kt); [ListenerSockets.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/units/ListenerSockets.kt); [SocketHandoff.kt](../../app/src/main/kotlin/splice/app/SocketHandoff.kt) |
| Native MCP front | HTTP `127.0.0.1:3095` through `splice-mcp-front.socket`. A front you start by hand binds `127.0.0.1:<--port>` and has no default port. | Only while the front is running or socket-activated. Harness sync points MCP entries at `http://127.0.0.1:3095/mcp/` only while a front answers there, and at `http://127.0.0.1:<control port>/mcp/` otherwise. [splice-mcp-front.socket](../../features/lifecycle/src/main/resources/splice/lifecycle/hub/splice-mcp-front.socket); [Main.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/front/Main.kt); [McpHarnessSharing.kt](../../integrations/mcp/src/main/kotlin/splice/mcp/harness/McpHarnessSharing.kt) |

**Local control auth.** The control port reads only `Authorization: Bearer <key>`. It never reads `x-api-key`. Each route names one door:

- **Operator**: the management key or the console key.
- **Session**: the operator keys or a launched session's turn key.
- **MCP**: the operator keys or the MCP access key.
- **Management key only**: the management key and nothing derived from it.
- **Peer**: that peer's own key. The management key gets 403 `{"error":"use the peer's own key"}`, and any other key gets 401.
- **Open**: no bearer.

A refused bearer gets 401 `{"error":"unauthorized"}`. Every request, open rows included, first passes the Host check. A `Host` header that names anything other than `127.0.0.1`, `localhost` or `[::1]` (any port) gets 403 `{"error":"splice serves loopback names only (127.0.0.1, localhost, [::1])"}` before routing. A request with no `Host` is admitted. A handler that throws is answered with a 500 that names the failure, and the failure is written to the daemon log. Sources: [ControlGuard.kt](../../app/src/main/kotlin/splice/app/control/mount/ControlGuard.kt), [ConsoleKey.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleKey.kt), [LoopbackHost.kt](../../core/src/main/kotlin/splice/core/auth/LoopbackHost.kt), [RouteFailure.kt](../../app/src/main/kotlin/splice/app/control/api/RouteFailure.kt).

**What mounts, and in what order.** `/health` registers first. The capability mounts register next, in this order:

1. Fleet and logs.
2. Lifecycle.
3. Add.
4. Configuration.
5. Usage, which also registers performance, retention and status line.
6. Accounts.
7. Turns.
8. Trace.
9. Sessions.
10. Teams.
11. Projects.
12. Manager.
13. Diagnostics.
14. Models.
15. Launch.
16. The console pilot, the modes switches, mods, server-mode administration and the Gateway page's routes.
17. Desktop.
18. Retirement.
19. Console.

Some rows depend on daemon services:

- **Peer routes** mount only when the daemon has both a session registry and a peer store.
- **MCP routes** mount only when the daemon hosts MCP.
- **Mode-declared routes** register last, after a check against every path already taken: a conflicting claim leaves the affected mode off and names the path.
- **Session, team, project and history routes** need the session registry. The daemon always wires one, so they are always mounted on a daemon; a control server built without a registry leaves them out.
- **Late-wired services.** Several routes are always mounted, but their backing service is wired after the bind. Until it is wired, they answer 503 with an error naming what is missing.

Sources: [ControlServer.kt](../../app/src/main/kotlin/splice/app/control/ControlServer.kt), [ControlMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ControlMount.kt), [ControlSessions.kt](../../app/src/main/kotlin/splice/app/ControlSessions.kt).

### Local daemon: control and console

Unless marked otherwise, every route in this section uses **operator** auth. Errors are JSON `{"error": "<sentence>"}` unless a row says otherwise.

**Probes and browser bootstrap.**

| Method and path | Purpose, auth and reply | Source |
| --- | --- | --- |
| `GET /health` | **Open.** Daemon liveness. When applicable, `switchedOff` lists part, reason, line, setting and inert, and `switchedOffWarning` gives a launch warning. See the body below the table. | [ControlEngine.kt](../../app/src/main/kotlin/splice/app/control/engine/ControlEngine.kt); [ControlHealthReport.kt](../../app/src/main/kotlin/splice/app/control/api/ControlHealthReport.kt) |
| `GET /`, `HEAD /` | **Open.** A request whose `Accept` names `text/html` is redirected to `/accounts.html`. Any other client gets `text/plain` `splice`. | [ConsoleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleMount.kt) |
| `GET /{asset...}` | **Open.** Serves console files by plain name: `.html`, `.css`, `.js`, `.svg` and `.png` at the top level, under `brand/` and `fonts/` (fonts are `.woff2`). It also serves the reply reader's `.html`, `.css` and `.js` directly under `reply-view/`. Files come from the jar, or from `SPLICE_CONSOLE_DIR` when that names an absolute folder. Replies carry `Cache-Control: no-store`, `Referrer-Policy: no-referrer` and `X-Content-Type-Options: nosniff`. The pages are Accounts, Activity, Gateway, Providers, Server, Sessions, Settings and Teams; they carry no data and read the keyed routes. Redirects keep the query: `/reply-view` and `/reply-view/` go to `/reply-view/index.html`, `requests.html` and `usage.html` to `activity.html`, `models.html` to `providers.html`, and `compare.html` to `providers.html?open=compare`. Anything else returns 404 with an empty body. | [ConsoleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleMount.kt) |
| `POST /api/console/code` | Mints a single-use browser sign-in code: `{"code": "<64 hex>"}`. The code is valid for 2 minutes. At most 64 codes are open at once, and minting past that drops the oldest. `no-store`. `splice console` calls this. | [ConsoleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleMount.kt); [ConsoleKey.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleKey.kt) |
| `POST /api/console/key` | **Open** (the page holds no key yet). Body `{"code": "..."}`. Returns `{"key": "<console key>"}`, which is never the management key. Otherwise 401 `{"error":"that sign-in code is spent, expired or unknown"}`. The first trade spends the code, even when it was too late. A code minted before a key rotation opens nothing. `no-store`. | [ConsoleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleMount.kt); [ConsoleKey.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsoleKey.kt) |

The `/health` body uses these fields; the ones marked optional appear only when they have something to say:

```json
{
  "ok": true,
  "version": "0.7.0",
  "wantShimVersion": "shim-33",
  "pid": 41234,
  "heads": 2,
  "readyHeads": 2,
  "failedHeads": 0,
  "topologyDigest": "9f2c…",
  "topologyStale": false,
  "mcpHub": "on"
}
```

| Field | Meaning |
| --- | --- |
| `ok`, `version`, `wantShimVersion` | Always present. `version` is the daemon's version; `wantShimVersion` is the launch shim version this daemon expects. |
| `heads`, `readyHeads`, `failedHeads` | Always present. Configured heads, running heads and heads whose start failed. `readyHeads + failedHeads` equals `heads` once boot settles. |
| `topologyDigest`, `topologyStale` | Always present. The digest of the configuration the daemon runs, and whether `splice.toml` on disk has changed since boot. |
| `pid`, `launcher` | Optional. The serving process, and the marker of a launcher that supervises it. |
| `turnPathStalled` | Optional. Array of heads whose turn path stalled. |
| `clientVersionWarning` | Optional. A warning about the connected client's version. |
| `failedHeadReasons` | Optional. `{head: reason}`. |
| `quotaResetAtEpochSeconds` | Optional. `{head: epoch seconds}`. |
| `quotaFull` | Optional. `{head: {window, resetsAtEpochSeconds}}`. |
| `heldTurns` | Optional. `{head: [{untilEpochSeconds?, login, cause, heapBytes}]}`. |
| `refusingHeads` | Optional. `{head: {reason, refusedInRow, sinceEpochMillis}}`. A refusing head does not change `ok`. |
| `mcpHub`, `mcpHubOffReason` | Optional. `mcpHub` is `on` or `off`; the reason appears only when it is off. |

**Console pilot.** These rows serve `splice console <action>` and the open console tab.

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `POST /api/console/pilot` | Queues one order for the tab you looked at last. The body is a JSON object with a non-blank `action`, at most 64 KiB. Returns 200 with the page's own answer. Returns 400 for a bad body, 409 when no tab has asked in the last 30 s, and 504 when no answer came back in 25 s. The 504 says whether the order may have run. | [ConsolePilotMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConsolePilotMount.kt); [ConsolePilot.kt](../../app/src/main/kotlin/splice/app/control/ConsolePilot.kt) |
| `GET /api/console/pilot/next` | The tab's long poll. `tab` is required: letters, digits and `-`, at most 64 characters. `focused=1` marks the tab focused. The request is held up to 20 s, then returns 200 with the order or 204 with nothing. 400 for a bad `tab`. | same |
| `POST /api/console/pilot/answer` | The page's answer. The body carries the order's `id`. Returns `{}`, or 404 when no order is waiting on that id. | same |
| `POST /api/console/pilot/focus`, `POST /api/console/pilot/leave` | `?tab=`: records focus, or removes the tab. Both return `{}`. | same |

**Fleet and logs.**

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/status` | `{"registry": [{"key", "label", "authKind", "family"}]}` for every managed head. `family` comes from the declared roster and is null when that roster is not wired. | [FleetMount.kt](../../app/src/main/kotlin/splice/app/control/mount/FleetMount.kt) |
| `GET /api/heads` | `{"heads": [...]}`, each head's status. A launchable head whose command cannot start a session also carries `cannotStart` and, when there is a fix, `cannotStartFix`. | [FleetMount.kt](../../app/src/main/kotlin/splice/app/control/mount/FleetMount.kt); [HeadOperations.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/heads/HeadOperations.kt) |
| `POST /api/heads/{head}/{action}` | `action` is `start`, `stop` or `restart`. Stop and restart return the head's status object; any other action gets 400 `{"error":"unknown action"}`. | [HeadRoutes.kt](../../app/src/main/kotlin/splice/app/control/api/fleet/HeadRoutes.kt); [HeadOperations.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/heads/HeadOperations.kt) |
| `GET /api/logs` | The whole daemon log's tail, with no head filter: `{"path", "lines": [...]}`. `tail` defaults to 200 and is clamped to 1–10,000. | [FleetMount.kt](../../app/src/main/kotlin/splice/app/control/mount/FleetMount.kt) |
| `GET /api/logs/{head}` | One head's log lines: `{"key", "path", "lines": [...]}`. Same `tail` rule. | [FleetMount.kt](../../app/src/main/kotlin/splice/app/control/mount/FleetMount.kt); [HeadOperations.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/heads/HeadOperations.kt) |

**Daemon lifecycle.**

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `POST /api/daemon/shutdown` | Returns 202 `{}`, then drains and stops the daemon. A standalone restart sends `?standalone=<pid>` (empty when unknown); a managed generation or mismatched PID answers 409 instead. | [LifecycleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt) |
| `POST /api/daemon/restart` | Restarts after any compaction in flight. `now=1` (or `true`) skips the wait. `wait=1` (or `true`) waits for every compaction. Combining the two is a 400. A newly disabled part returns 422 with `would_switch_off` and a `go_ahead` query string. Repeat `leave_out=<part>` once per accepted part. A `splice.toml` the next daemon could not boot is a 422, and so are systemd sockets it would refuse, such as the team server's on an address `[server] listen` no longer names; `splice restart` from a terminal lays those again. A refused restart is 409, or 503 when nothing could bring the daemon back. Accepted: 202 `{"status": "draining" \| "waiting", "compactions"?: n, "hands_over": bool, "drain_ms"?: n}`. | [LifecycleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt); [DaemonRoutes.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/restart/DaemonRoutes.kt) |
| `GET /api/daemon/restart` | The same shape, with `status` set to `idle`, `waiting` or `draining`. | same |
| `POST /api/daemon/retire` | A successor started beside this daemon asks it to hand over. Returns 202 `{}`, or 503 when this daemon cannot hand over. | [LifecycleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt) |
| `POST /api/daemon/compactions/hold` | Holds new compactions. `ms` is required, 1–3,600,000. `heads=a,b` limits the hold to those heads. Returns `{"held_ms", "heads": [...]}`. 400 for a bad `ms` or an unknown head. | same |
| `POST /api/mgmt-key/rotate` | Replaces the management key and everything derived from it. Returns `{"replaced": true, "key_file", "retired_keys", "turn_header", "mcp_access", "pages_removed": [...]}`, never a key. 503 when this daemon cannot replace its key. | [LifecycleMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LifecycleMount.kt); [LifecyclePorts.kt](../../app/src/main/kotlin/splice/app/control/LifecyclePorts.kt) |
| `GET /api/upgrade` | Current upgrade information. 503 when unwired. | [UpgradeRoute.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRoute.kt) |
| `POST /api/upgrade` | Starts `splice upgrade` out of process. The body is `{"to": "v0.7.0", "rollback": false}`, both optional; an empty body means the latest release. To answer a question retry the original body with `"with":"set_aside"`, `"with":"unchecked"` or `"with":"leave_out_broken"`. Returns 202 `{}`, 400 for a bad body, 409 when an upgrade is already running, and 500 when it could not start. | [UpgradeRunRoutes.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRunRoutes.kt) |
| `GET /api/upgrade/run` | `{"run": null}` before any run, otherwise a run with `args`, `state`, `started_at_epoch_millis`, `output`, the closing message `said` and the option `choice` to send as `with`. A lost run has no closing message. | same |
| `POST /api/upgrade/check` | A fresh release check: `{"state", "latest", "read_at_epoch_millis", "reason"}`. Returns 409 while a check runs and 429 just after one. | [UpgradeCheckRoutes.kt](../../features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCheckRoutes.kt) |

**Configuration and provider setup.**

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/config` | `{"effective", "layers": {"defaults", "toml", "perHead", "file", "env", "runtime"}, "knobs", "paths": {"config", "state", "logs"}}`. `?head=<key>` folds that head's overrides into `effective`; an unknown key gives the global view. Secrets are redacted. | [ConfigurationMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConfigurationMount.kt); [ConfigRoutes.kt](../../features/configuration/src/main/kotlin/splice/configuration/knobs/ConfigRoutes.kt) |
| `PATCH /api/config` | The body is an object of knob to scalar, and `null` removes a value. Returns `{"applied", "rejected", "restart_required": [...], "persisted": "state/config.json" \| null, "not_persisted"?}`. 400 for a body that is not an object. With `?head=<key>` the values go to that head's overrides in `splice.toml` instead. | same |
| `POST /api/topology/remove-lines` | `{"parts":["daemon.typo"]}` removes only unknown or retired lines. Returns `backup_path` and `switched_off`. Known or changed parts are refused. | [TopologyRoutes.kt](../../features/configuration/src/main/kotlin/splice/configuration/topology/TopologyRoutes.kt) |
| `GET /api/topology`, `PUT /api/topology` | Reads or saves the topology through the one `splice.toml` writer. | [ConfigurationMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConfigurationMount.kt); [TopologyRoutes.kt](../../features/configuration/src/main/kotlin/splice/configuration/topology/TopologyRoutes.kt) |
| `GET /api/heads/retired` | Removed heads whose data is retained. | [ConfigurationMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ConfigurationMount.kt); [HeadRemoval.kt](../../app/src/main/kotlin/splice/app/head/HeadRemoval.kt) |
| `GET /api/heads/{key}/removal`, `DELETE /api/heads/{key}` | Preview, or perform, a head's removal. The preview counts the `requests` and `sessions` that stay readable; one that could not be counted is null, with the reason in `requests_unread` or `sessions_unread`. A head a session runs on answers 409 `{"error": "in use", "live_sessions": [...], "anyway": string}`; `?anyway=true` removes it, and those sessions lose it when splice next restarts. | same |
| `GET /api/add/profiles` | Provider setup profiles. | [AddMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AddMount.kt); [AddRoutes.kt](../../features/onboarding/src/main/kotlin/splice/onboarding/AddRoutes.kt) |
| `POST /api/add` | Opens a setup draft. | same |
| `GET /api/add/{id}`, `DELETE /api/add/{id}` | Polls, or discards, the draft. | same |
| `POST /api/add/{id}/login`, `DELETE /api/add/{id}/login` | Starts, or cancels, the draft's sign-in. | same |
| `POST /api/add/{id}/verify`, `POST /api/add/{id}/save` | Verifies or saves the draft. Saving restarts the daemon through the same restart decision as `POST /api/daemon/restart` without `now`. | same |
| `GET /api/models` | The control plane's model and command roster, including the door's catalog when the door is open. The catalog here is every model discovered: the Gateway serving modes do not filter it. This is not the inference discovery response. | [ModelsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ModelsMount.kt); [ModelsRoute.kt](../../features/models/src/main/kotlin/splice/models/roster/ModelsRoute.kt) |
| `GET /api/models/local` | Local model runtimes found on this machine. | [ModelsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ModelsMount.kt) |
| `GET /api/doctor`, `POST /api/doctor/fix/{id}` | The doctor's findings, read in process. The POST applies one fix. | [DiagnosticsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/DiagnosticsMount.kt); [DoctorRoute.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/DoctorRoute.kt) |
| `POST /api/playground` | Runs one playground request against a head and model. | [DiagnosticsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/DiagnosticsMount.kt); [PlaygroundRoute.kt](../../features/diagnostics/src/main/kotlin/splice/diagnostics/playground/PlaygroundRoute.kt) |

**Accounts and provider credentials.** These rows are registered on every daemon: the display-name store lives in the state folder, which is always present. Ktor prefers literal segments, so `login`, `switch`, `ask`, `reset` and `accounts/{label}` win over the `{action}` catch-all.

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/auth` | Per-head auth state. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt); [AuthStatusRoutes.kt](../../features/accounts/src/main/kotlin/splice/accounts/status/AuthStatusRoutes.kt) |
| `GET /api/accounts` | The full roster: accounts, logins, pools and quota. `provider_pools[provider].single_login` distinguishes a single login from a selectable pool even if providers share a credential. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt) |
| `GET /api/accounts/availability` | What can serve right now, per provider and per account, from the gateway's picker and the credentials its provider runtimes can select. The shape is below. `splice accounts --json` uses the same shape. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt); [AccountsAvailabilityBuilder.kt](../../app/src/main/kotlin/splice/app/control/api/AccountsAvailabilityBuilder.kt); [AccountAvailabilityJson.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AccountAvailabilityJson.kt) |
| `POST /api/auth/{head}/login`, `GET /api/auth/logins` | Starts a sign-in, or lists the sign-ins in progress. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt) |
| `GET /api/auth/{head}/login/{id}`, `DELETE /api/auth/{head}/login/{id}` | Polls, or cancels, a sign-in. A native Claude sign-in is answered by the Claude handler first. | same |
| `POST /api/claude-logins/{place}/login` | Starts a native Claude sign-in for a login location. | same |
| `POST /api/auth/{head}/login/{id}/code` | Submits the native Claude sign-in code. | same |
| `GET /api/auth/{head}/order`, `PUT /api/auth/{head}/order` | Reads, or sets, the account order. | same |
| `POST /api/auth/{head}/switch`, `DELETE /api/auth/{head}/switch` | Pins an account, or removes the pin. | same |
| `POST /api/auth/{head}/ask` | Releases an account from its remembered refusal, so a later turn tries it again. | same |
| `GET /api/auth/{head}/resets`, `POST /api/auth/{head}/reset` | Lists quota-reset options, or spends one. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt); [LimitResetRoutes.kt](../../features/accounts/src/main/kotlin/splice/accounts/pool/LimitResetRoutes.kt) |
| `DELETE /api/auth/{head}/accounts/{label}`, `PATCH /api/auth/{head}/accounts/{label}` | Removes, or relabels, an account. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt) |
| `PUT /api/accounts/names/{ref}` | Sets an account's display name. This stores a label only, never a credential. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt); [AccountNameRoute.kt](../../features/accounts/src/main/kotlin/splice/accounts/pool/AccountNameRoute.kt) |
| `POST /api/auth/{head}/{action}` | `refresh` refreshes a refreshable login: `{"ok", "head", "note"?}`. Any other action returns `{"ok": false, "note": "not supported in-process"}`. | [AuthStatusRoutes.kt](../../features/accounts/src/main/kotlin/splice/accounts/status/AuthStatusRoutes.kt) |
| `GET /api/keys`, `PUT /api/keys/{name}`, `DELETE /api/keys/{name}` | Lists the status of provider API keys, sets one, or unsets one. These are not server-mode user keys. | [AccountsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt); [KeyRoutes.kt](../../features/accounts/src/main/kotlin/splice/accounts/keys/KeyRoutes.kt) |

#### Account availability JSON

`GET /api/accounts/availability` returns this shape (representative values):

```json
{
  "version": 1,
  "default_model": "claude-codex--gpt-6.2-sol",
  "providers": [
    {
      "provider": "codex",
      "status": "available",
      "open_accounts": 1,
      "total_accounts": 1,
      "ready_models": ["claude-codex--gpt-6.2-sol"],
      "held_models": [],
      "earliest_reset_epoch_seconds": null,
      "reason": "1 of 1 login open (primary, 5h 42%, 7d 18%)",
      "accounts": [
        {
          "label": "primary",
          "name": null,
          "kind": "chatgpt-oauth",
          "plan": "pro",
          "available": true,
          "partial": false,
          "status": "available",
          "unavailable_reason": null,
          "available_models": ["claude-codex--gpt-6.2-sol"],
          "held_models": [],
          "five_hour_used_percent": 42.0,
          "seven_day_used_percent": 18.0,
          "earliest_reset_epoch_seconds": null
        }
      ]
    },
    {
      "provider": "grok",
      "status": "exhausted",
      "open_accounts": 0,
      "total_accounts": 1,
      "ready_models": [],
      "held_models": [{ "model": "claude-grok--grok-4", "resets_at_epoch_seconds": 1796940000 }],
      "earliest_reset_epoch_seconds": 1796940000,
      "reason": "0 of 1 login open · provider limit, resets Dec 10, 4:00 PM CST",
      "accounts": []
    }
  ],
  "available_models": ["claude-codex--gpt-6.2-sol"],
  "unavailable_providers": [
    {
      "provider": "grok",
      "status": "exhausted",
      "earliest_reset_epoch_seconds": 1796940000,
      "reason": "0 of 1 login open · provider limit, resets Dec 10, 4:00 PM CST"
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `version` | Schema version, currently `1`. |
| `default_model` | The model the terminal `claude` starts on. Present only when `claude` runs on the door and the door names a starting model. |
| `providers[]` | One entry per provider in the gateway's lineup, in its order, then each provider the gateway left out for want of a sign-in (status `unauthenticated`). |
| `provider` | The gateway provider's name. |
| `status` | See the status table below. |
| `open_accounts`, `total_accounts` | Accounts that can serve now (status `available` or `partial`), and all accounts on the route. Both are null when the provider exposes no account standing. |
| `ready_models` | Models at least one open account can serve. These are the gateway's model IDs, after its serving policy. |
| `held_models[]` | `{model, resets_at_epoch_seconds}` for each model no open account can serve, with the earliest future reset (or null). |
| `earliest_reset_epoch_seconds` | For `exhausted` and `partial`, the earliest future reset across accounts and held models. Otherwise the earliest account reset, or null. |
| `reason` | A sentence for people: `"<open> of <total> logins open"` plus the cause. Times are in the daemon machine's zone. Do not parse it. |
| `accounts[]` | One entry per login the provider's gateway runtime can select. |
| `accounts[].label`, `name`, `kind`, `plan` | The login's label, its display name, its auth kind (such as `chatgpt-oauth`) and its plan. Each can be null. |
| `accounts[].available`, `partial` | `available` is true for status `available` or `partial`; `partial` is true only for `partial`. |
| `accounts[].unavailable_reason` | Why the account cannot serve, or null. |
| `accounts[].available_models`, `held_models` | The account's own model lists, with the same meaning as the provider's. |
| `accounts[].five_hour_used_percent`, `seven_day_used_percent` | The current window readings, or null when there is none. |
| `available_models` | The union of `ready_models` over providers whose status is `available` or `partial`. |
| `unavailable_providers[]` | `{provider, status, earliest_reset_epoch_seconds, reason}` for every provider known not to be usable; an `unknown` provider is not listed. |

| Status | Provider | Account |
| --- | --- | --- |
| `available` | At least one open account, and no candidate model is held. | Signed in, and nothing is held. |
| `partial` | At least one open account, but some models are held on every open account. | Some models are held, and others still serve. |
| `exhausted` | No open account, or every candidate model is held. | The gateway's pool holds it, or every candidate model is held. A full reading alone is not a hold. |
| `unknown` | The gateway lists the provider but cannot observe its accounts; the counts are null. | (not used) |
| `unauthenticated` | No accounts, or every account is unauthenticated. Also used for a provider the door left out for want of a sign-in. | No credential, an owner block, an expired token, or an auth exclusion. |

Sources: [AccountAvailability.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AccountAvailability.kt), [GatewayAvailability.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/GatewayAvailability.kt), [AccountAvailabilityModels.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AccountAvailabilityModels.kt), [AvailabilityReasonText.kt](../../features/accounts/src/main/kotlin/splice/accounts/availability/AvailabilityReasonText.kt).

**Turns, compaction, capture and trace.**

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/compact` | Compaction statistics for every head. | [TurnsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TurnsMount.kt) |
| `GET /api/compaction/instructions` | The compaction instructions that apply. `head` is required, and an unknown head is a 400 that names it. | [TurnsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TurnsMount.kt); [CompactionInstructionsRoute.kt](../../features/turns/src/main/kotlin/splice/head/compact/CompactionInstructionsRoute.kt) |
| `GET /api/heads/{head}/capture`, `PUT /api/heads/{head}/capture` | Reads or sets full-body capture for one head. The PUT body is `{"enabled": bool, "retention_days"?: int, "max_body_chars"?: int}`, written to that head's overrides in `splice.toml`. `enabled` applies to the next request; changing the other two reports `restart_required`. | [CaptureRoutes.kt](../../features/turns/src/main/kotlin/splice/head/wire/CaptureRoutes.kt) |
| `GET /api/heads/{head}/turns/live` | The head's live turns. 400 for an unknown head; 503 while the live-turn registry is unwired. | [LiveTurnsRoutes.kt](../../features/turns/src/main/kotlin/splice/head/turn/LiveTurnsRoutes.kt) |
| `POST /api/heads/{head}/turns/{id}/stop` | Stops one live turn. Returns `{}`, or 404 when that turn has ended. | same |
| `POST /api/heads/{head}/holds/try-now` | The longest-held turn on each held login probes at once; `login=<key>` limits it to one login. Returns `{"probed": n}`, or 404 when nothing is held. | [HoldTryNowRoute.kt](../../app/src/main/kotlin/splice/app/control/HoldTryNowRoute.kt); [LiveTurnsRoutes.kt](../../features/turns/src/main/kotlin/splice/head/turn/LiveTurnsRoutes.kt) |
| `POST /api/heads/{head}/sessions/{session}/interrupt` | Interrupts the running code-mode cells of one conversation, those of scripts its Claude Code session runs itself included. A tool call such a script already started finishes in the session. The body must be exactly `{"conversation_key": "<string>"}`. Returns `{"head", "session", "conversation_key", "cells": [{"cell_id", "terminated", "failure"}]}`. The status is 200 when every cell terminated cleanly and 409 otherwise. Also 400 for a bad body, 409 when the head is not running or has no code-mode control, and 404 when the head and session own no such conversation. | [CodeModeInterruptRoute.kt](../../app/src/main/kotlin/splice/app/control/codemode/CodeModeInterruptRoute.kt) |
| `GET /api/heads/{head}/trace` | The head's kept turns. `turn` selects one; `view=outline` returns its outline. Retired heads can still be read. | [TraceMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TraceMount.kt); [TraceRoute.kt](../../features/turns/src/main/kotlin/splice/head/trace/TraceRoute.kt) |
| `GET /api/heads/{head}/trace/document` | One document or section of a kept turn, selected by `turn`, `record`, `section`, `path` and `offset`. | same |
| `GET /api/heads/{head}/trace/search` | Searches kept trace data with `q`, `since` and `limit`. | same |
| `GET /api/heads/{head}/wire` | The wire tap's recent upstream records. `last` sets how many. | [TraceMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TraceMount.kt); [WireRoutes.kt](../../features/turns/src/main/kotlin/splice/head/wire/WireRoutes.kt) |
| `GET /api/heads/{head}/trace/kept`, `DELETE /api/heads/{head}/trace/kept` | Counts, or deletes, the configured head's kept trace files. | [TraceMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TraceMount.kt); [TraceDeleteRoutes.kt](../../features/turns/src/main/kotlin/splice/head/wire/TraceDeleteRoutes.kt) |

**Usage, budgets and retention.**

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/usage`, `POST /api/usage/probe` | Reads usage and quota, or probes it now. | [UsageMount.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageMount.kt) |
| `GET /api/economics` | Aggregated request economics. The header `x-splice-read-pending: 1` asks for the answer while the read caches are still warming. | [UsageReadRoutes.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageReadRoutes.kt) |
| `GET /api/budgets`, `PUT /api/budgets` | Reads, or changes, budget settings, with spending against them. | [UsageMount.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageMount.kt); [BudgetRoutes.kt](../../features/usage/src/main/kotlin/splice/usage/budgets/BudgetRoutes.kt) |
| `GET /api/alerts`, `PUT /api/alerts`, `POST /api/alerts/test` | Reads or updates notification settings, or sends a test notification. | [UsageMount.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageMount.kt); [AlertRoutes.kt](../../features/usage/src/main/kotlin/splice/usage/alerts/AlertRoutes.kt) |
| `GET /api/history`, `PUT /api/history` | Reads (optionally with `days`), or saves, the retention window. | [HistoryWiring.kt](../../app/src/main/kotlin/splice/app/control/usage/HistoryWiring.kt); [HistoryRoutes.kt](../../features/turns/src/main/kotlin/splice/head/perf/HistoryRoutes.kt) |
| `DELETE /api/kept/turns` | Deletes kept turn statistics. | [HistoryWiring.kt](../../app/src/main/kotlin/splice/app/control/usage/HistoryWiring.kt) |
| `GET /api/kept/stores`, `DELETE /api/kept/stores/{name}` | Lists, or clears, one of `transcript_copies`, `compaction_summaries` and `code_mode`. 503 when the state paths are not wired. | [HistoryWiring.kt](../../app/src/main/kotlin/splice/app/control/usage/HistoryWiring.kt); [StoreKeptRoutes.kt](../../app/src/main/kotlin/splice/app/control/kept/StoreKeptRoutes.kt) |
| `GET /api/mcp/memory` | Memory used by MCP processes and holders. Always registered on a daemon. | [UsageReadRoutes.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageReadRoutes.kt) |

**Performance.** One mount registers all of these. When the telemetry service is missing, each answers `{"schema_version": 1, "status": "unsupported", "reason": "performance_unavailable"}` with status 422; `GET /api/perf/metrics` answers 503 instead.

Other refusals use the same body, and its `status` sets the HTTP code: `busy` 409, `error` 400, `unsupported` 422, `expired` 410. Exhausted memory budgets answer 429, a query deadline 503, and an I/O failure 500.

The query rows share one parser:

- **Filters:** `head`, `model`, `transport`, `outcome`, `session`, `project`, `account`, `local`, `compact`, `streaming`, `silence_ms`, `queued_ms`, `resumed`, `started_over`, `unattributed`, `test`.
- **Selectors:** `from` and `until` in epoch milliseconds; `window` set to `1m`, `5m`, `15m`, `1h`, `5h`, `24h` (default) or `7d`; `source` set to `auto` (default), `live`, `history`, `evidence` or `legacy`; `contract=1`; `cursor`; `page_size` from 1 to 1,000 (default 200); `objective`.

An unknown or repeated parameter is a 400.

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/perf` | The raw performance tail. `tail` defaults to 200, at most 2,000. | [UsageMount.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageMount.kt) |
| `GET /api/perf/summary` | An aggregate summary. Without `contract` it accepts only `window`. With `contract=1` it takes the shared query. Any other selector without the contract is a 422 `selector_requires_contract_1`. | [UsageMount.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageMount.kt); [PerfQueryRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfQueryRoutes.kt); [PerfLegacyParameters.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfLegacyParameters.kt) |
| `GET /api/perf/turns` | Individual turn rows. Without `contract` it takes the legacy filters: `head`, `since`, `n`, `from`, `until`, `model`, `outcome`, `session`, `project`, `account`, `local`, `compact`, `silence_ms`, `queued_ms`, `resumed`, `started_over`, `test`, `unattributed`, `time_zone`, `order`, `usage`, `peak` and `ask`. Each `ask` is another question of the same rows: it takes these filters except `head`, `since`, `time_zone` and `ask`, each at most once. With `contract=1` it returns paged rows (`cursor`, `page_size`). | [UsageReadRoutes.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageReadRoutes.kt); same |
| `GET /api/perf/price` | Price information. | [UsageReadRoutes.kt](../../app/src/main/kotlin/splice/app/control/usage/UsageReadRoutes.kt) |
| `GET /api/perf/schema`, `GET /api/perf/series`, `GET /api/perf/diagnose`, `GET /api/perf/observations` | Metric definitions, a time series, a diagnosis, and paged observations (`cursor`, `page_size`). All four take the shared query. | [PerfMount.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfMount.kt); [PerfQueryRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfQueryRoutes.kt); [PerfQueryParser.kt](../../features/usage/src/main/kotlin/splice/usage/perf/query/PerfQueryParser.kt) |
| `GET /api/perf/runtime`, `GET /api/perf/export/status`, `GET /api/perf/instrumentation/status` | Runtime counters, exporter state and instrumentation state. | [PerfMount.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfMount.kt) |
| `GET /api/perf/metrics` | The local Prometheus exposition, as `text/plain; version=0.0.4; charset=utf-8`. Returns 404 when the exporter is disabled and 503 when it is unavailable. | [PerfMetricsRoute.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfMetricsRoute.kt) |
| `GET /api/perf/profiles/capabilities` | What the profiler can do here. | [PerfProfileRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileRoutes.kt) |
| `GET /api/perf/profiles`, `POST /api/perf/profiles` | Lists runs, or starts one. The body is `{"profiler": "jfr" \| "native", "mode": "cpu" \| "wall" \| "alloc" \| "lock", "durationSeconds": 1–300}`, defaults `jfr`, `cpu` and `60`. Other keys are a 400 `invalid_profile_request`. | [PerfProfileRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileRoutes.kt); [PerfProfileInput.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileInput.kt) |
| `GET /api/perf/profiles/{id}`, `POST /api/perf/profiles/{id}/stop`, `GET /api/perf/profiles/{id}/artifact` | The status of one run, stopping it, or downloading its artifact. `id` is a lowercase UUID, otherwise 400. The artifact answers 429 while every reader is busy and 410 once expired. | [PerfProfileRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfProfileRoutes.kt) |
| `GET /api/perf/objectives`, `PUT /api/perf/objectives` | Reads, or sets, performance objectives. | [PerfSettingsRoutes.kt](../../app/src/main/kotlin/splice/app/control/perf/PerfSettingsRoutes.kt) |
| `GET /api/perf/alerts/status`, `GET /api/perf/alerts` | Performance-alert state, or its history. History takes only `from` and `until`; anything else is 400 `invalid_alert_parameters`. | same |

**Sessions, teams, projects and manager.** `GET /api/sessions/{id}/live` and `POST /api/teams/{id}/end` are registered on every control server. Every other row needs the session registry, which a daemon always has. There is deliberately no `GET /api/teams/{id}`.

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/sessions` | Live and gone sessions. When `gone=<mark>` repeats the gone-rows mark the client holds, unchanged gone rows are left out. | [SessionsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/SessionsMount.kt) |
| `GET /api/sessions/history` | Searches or pages past sessions (`query`, `cursor`, `limit`). | same |
| `GET /api/sessions/{id}/live` | A `text/event-stream` that sends `hello` at once, then every event of the session's turns. It stays open until the client leaves and accepts no input. 503 while the reply hub is unwired. | [SessionsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/SessionsMount.kt); [LiveRoute.kt](../../features/turns/src/main/kotlin/splice/head/live/LiveRoute.kt) |
| `GET /api/sessions/{id}/transcript` | Pages a transcript (`cursor`, `limit`, `before`). | [SessionsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/SessionsMount.kt) |
| `POST /api/sessions/{id}/message` | Delivers a note to a live session's inbox. The body is `{"text": "..."}` and the reply is 202. | [SessionNoteRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/note/SessionNoteRoute.kt) |
| `GET /api/sessions/fallbacks`, `PUT /api/sessions/{id}/fallback`, `DELETE /api/sessions/{id}/fallback` | Lists (`{"sessions": {id: model}}`), sets (body `{"model": "..."}`) or clears the model a session falls back to while its own is held. 503 when unwired. | [SessionFallbackRoute.kt](../../app/src/main/kotlin/splice/app/control/mount/fallback/SessionFallbackRoute.kt) |
| `POST /api/sessions/{id}/say` | Types into the session's pane. The body is `{"text": "...", "clear"?: bool}`. Only a session splice can reach in a terminal can be driven; any other is refused in words. | [SessionsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/SessionsMount.kt); [SessionDrive.kt](../../features/sessions/src/main/kotlin/splice/sessions/http/SessionDrive.kt) |
| `POST /api/sessions/{id}/answer` | Answers the choice the session shows. The body is `{"choice": n, "label"?: "...", "asked"?: "...", "panel"?: [...]}`, where `asked` and `panel` are the ones the session's `/screen` answered; a label, an `asked` or a `panel` that no longer matches the screen is refused. | same |
| `POST /api/sessions/{id}/stop` | Stops the current turn only. | same |
| `GET /api/sessions/{id}/screen` | The terminal view and the prompt choices it offers. | same |
| `POST /api/sessions/{id}/end` | Ends the session. Without `{"confirm": true}` it refuses when the session would lose work: a running turn, background work or unsent text. Confirmed, that work stops. | [SessionEnd.kt](../../features/sessions/src/main/kotlin/splice/sessions/end/SessionEnd.kt) |
| `POST /api/sessions/{id}/continue` | To move explicitly, send `{"head":"door","model":"<selector>"}` with a served, non-Desktop-only `models[].selector` from `GET /api/gateway`. The current gateway model returns `{"unchanged":true}` without a restart. Existing `{"head":"<command>","model":"<id>"}` requests still work (`model` optional for legacy commands). A local gateway terminal that Splice cannot drive returns `model_command` for the open session. An active turn returns 409 with `owner` and `stop_turn`. Send both back with the destination to interrupt that turn, or include only `owner` when retrying on idle. If the client exits, send `"owner":"ended"` to resume in a new terminal only if no replacement is running. A script can request `stop:true` at the outset to stop the current foreground turn. For an unsent prompt, `clear:true` with the returned `draft` clears only those exact words. The console retains the choice while the tab stays open. Identical requests in flight share the outcome. | [SessionContinue.kt](../../features/sessions/src/main/kotlin/splice/sessions/http/moves/SessionContinue.kt) |
| `POST /api/sessions/{id}/relaunch` | Relaunches the session in its own pane, on the command and model it runs on, resumed. A 409 with `when_idle` and `owner` preserves ongoing work. Retry with `?owner=<encoded owner>` when ready to relaunch only that client. | same |
| `GET /api/kept/edges`, `DELETE /api/kept/edges` | Lists, or clears, kept activity edges. | [SessionsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/SessionsMount.kt) |
| `GET /api/kept/labels`, `DELETE /api/kept/labels` | Lists, or clears, kept session labels. | same |
| `GET /api/teams`, `PUT /api/teams`, `PUT /api/teams/{id}` | Lists teams, creates one (honours an `Idempotency-Key` header), or replaces one. | [TeamsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TeamsMount.kt); [TeamsRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/http/teams/TeamsRoutes.kt) |
| `PUT /api/teams/{id}/sessions`, `PUT /api/teams/{id}/slots/{slot}/instructions` | Binds sessions to slots, or writes a slot's instructions. | same |
| `POST /api/teams/{id}/archive`, `POST /api/teams/{id}/restore` | Archives, or restores, a team. | same |
| `POST /api/teams/{id}/end` | Ends every started member as its own End would, and keeps the team. Takes the same `confirm` body as a session's end. | [TeamsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/TeamsMount.kt) |
| `GET /api/teams/{id}/chat`, `GET /api/teams/{id}/activity` | Team chat or activity for one day: `day` is a UTC date, while `from` and `to` give the caller's own day. | same |
| `GET /api/teams/{id}/economics` | The team's economics. | same |
| `POST /api/teams/{id}/slots/{slot}/start`, `POST /api/teams/{id}/slots/{slot}/stop` | Starts a member on the saved model or stops its turn. A gateway slot uses `"head":"door"` and `"model":"<selector>"`; a model edit takes effect at the next start. | same |
| `POST /api/teams/{id}/slots/{slot}/answer` | Answers the member's current choice: `{"choice": n, "label"?: "...", "asked"?: "...", "panel"?: [...]}`, checked against the screen as a session's answer is. | same |
| `GET /api/teams/{id}/slots/{slot}/screen` | The choices the member's client is showing. | same |
| `GET /api/projects`, `GET /api/projects/{id}/files` | Lists projects, or reads one project's file view. | [ProjectsMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ProjectsMount.kt) |
| `GET /api/manager` | The splice manager's state. | [ManagerMount.kt](../../app/src/main/kotlin/splice/app/control/mount/ManagerMount.kt); [ManagerSession.kt](../../features/sessions/src/main/kotlin/splice/sessions/manager/ManagerSession.kt) |
| `POST /api/manager/start` | Starts or resumes the manager. Send `{"head":"door","model":"<selector>"}` for the gateway or `{"head":"<command>"}` for a legacy head. A live manager is reused. | same |

**Launch, hooks and status line.** The `/api/claude-head`, `/api/desktop`, `/api/claude` and retirement rows are documented with the Desktop and door routes.

| Method and path | Purpose, auth and reply | Source |
| --- | --- | --- |
| `POST /launch/{head}` | **Operator.** The launch shim calls this to get the exec recipe for a command. The body is JSON (`args`, `cwd`, `inheritedConfigDir`, `launch`, `dangerouslySkipPermissions: "true"` to opt in, plus the shim's ambient fields) or form-encoded. A `[remote.claude]`, the door and a configured remote command are tried before a local head. A retired command gets 409. An ambiguous name gets 409. An unknown command gets 404. A head that is not running gets 503. A login-guard refusal gets 409. | [LaunchMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LaunchMount.kt); [LaunchRoutes.kt](../../features/launch/src/main/kotlin/splice/launch/recipe/LaunchRoutes.kt) |
| `POST /hooks/resume/{head}` | **Session.** The SessionStart hook reports the attached session and its resume. | [LaunchMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LaunchMount.kt); [ResumeHookRoute.kt](../../features/launch/src/main/kotlin/splice/launch/resume/ResumeHookRoute.kt) |
| `POST /hooks/foreground/{head}` | **Session.** The client hook reports the foreground owner. | [ForegroundHookRoute.kt](../../features/launch/src/main/kotlin/splice/launch/resume/ForegroundHookRoute.kt) |
| `POST /hooks/scripts/{run}` | **Session.** The script mod asks for a GPT script's next step, hands in finished tool calls, or stops it. Answers 404 for a script this daemon does not hold. | [ClientScriptRoute.kt](../../app/src/main/kotlin/splice/app/control/codemode/ClientScriptRoute.kt) |
| `POST /hooks/speed/{head}` | **Session.** The hook reports the client's speed choice (`/fast`, `/ultrafast`). The route is always registered; it answers 404 when the daemon has no speed service. | [LaunchMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LaunchMount.kt); [SpeedHookRoute.kt](../../features/launch/src/main/kotlin/splice/launch/speed/SpeedHookRoute.kt) |
| `GET /statusline/{head}`, `POST /statusline/{head}` | **Session.** Renders the session's status line. A request with no `Authorization` header at all gets 200 `text/plain` `splice updated: relaunch this session for its status line` and no data. A wrong key is still a 401. | [StatuslineMount.kt](../../app/src/main/kotlin/splice/app/control/usage/StatuslineMount.kt); [StatuslineRoute.kt](../../features/usage/src/main/kotlin/splice/usage/statusline/StatuslineRoute.kt) |

**Desktop, the `claude` lane and local client setup.**

All rows use **operator** auth and are always registered. Rows that need the daemon's opened door answer **503** `{"error": "splice desktop: the door opens once the daemon's heads are up"}` until it opens. A refused act answers `{"error": "<reason>; nothing was changed"}`. A missing seatd is explained in `said`, not a refusal. A successful act answers the area's full state document plus `"said"` (what changed) and `"default_from"` (`"<model> (<rule>)"`, or `null`).

| Method and path | Purpose, body and replies | Source |
| --- | --- | --- |
| `GET /api/desktop` | The `splice desktop --json` document. 503 before the door opens. | [DesktopRoutes.kt](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt); [DesktopService.kt](../../features/desktop/src/main/kotlin/splice/desktop/DesktopService.kt) |
| `POST /api/desktop/on` | Body `{"model"?: string, "replace_default"?: true, "door"?: string}`. 200 with state, `said` and `default_from`. With `door`, Claude (Splice) is put on that machine's door through the relay: 400 for an address that names no door or with `replace_default`, 502 when that door does not answer, each with nothing changed. 409 when no provider is in the door, the chosen model left, or Desktop's library can't take splice's configuration (for example, a managed configuration decides). 400 when `model` isn't in the door. | [DesktopRoutes.kt](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt); [DesktopSwitch.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSwitch.kt) |
| `POST /api/desktop/off`, `POST /api/desktop/rotate-key` | No body. 200 with state, `said` and `"default_from": null`. | [DesktopSwitch.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSwitch.kt) |
| `POST /api/desktop/publish` | Rewrites the model list and policy into every Desktop library on the door, including side-by-side profiles, without fetching providers again. 200 `{"ok": true}`; 500 naming each library that could not be written, with why; 503 before the door opens. | [DesktopRoutes.kt](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt); [DaemonDesktop.kt](../../app/src/main/kotlin/splice/app/desktop/DaemonDesktop.kt) |
| `GET /api/desktop/policy`, `PATCH /api/desktop/policy` | GET: `{groups: [{id, title, keys: [{key, label, description, type, options? or min/max?, default, effective, override, overridden}]}], locked, overrides_error, ignored, restart_required}`. PATCH body `{"<key>": value or null}`: `null` puts a key back to splice's default. `codeDefaultPermissionMode` accepts `default` as an alias of `manual`. The response adds `published` (configuration count), `applied` (saved and reset keys) and `keys` (rejection reasons, if any). 400 for a malformed request or no accepted keys; 409 when the overrides file can't be read; 500 when it can't be saved; 503 before Desktop is wired. Answers carry `Cache-Control: no-store`. | [DesktopPolicyRoutes.kt](../../app/src/main/kotlin/splice/app/control/api/desktop/DesktopPolicyRoutes.kt); [DesktopPolicySettings.kt](../../features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPolicySettings.kt) |
| `GET /api/desktop/harnesses`, `PATCH /api/desktop/harnesses` | Which program each Desktop model family runs on. GET: `families: [{family, title, description, harness, enabled, set_by, toggleable, choices, default: {harness, enabled}, providers, …}]`, plus `file`, `overrides_error`, `ignored` and `restart_required`. PATCH body `{"<family>": {"harness"?: id, "enabled"?: bool} or null}` writes `<state>/desktop-harnesses.json`. 400 for an unknown family, harness or field (plus `families`); 409 when the file can't be read; 500 when it can't be written; 503 before Desktop is wired. | [DesktopHarnessRoutes.kt](../../features/desktop/src/main/kotlin/splice/desktop/harness/DesktopHarnessRoutes.kt); [DesktopHarnessRouteOps.kt](../../features/desktop/src/main/kotlin/splice/desktop/harness/DesktopHarnessRouteOps.kt) |
| `GET /api/claude` | The `splice claude --json` document. 503 before the door opens. | [DesktopService.kt](../../features/desktop/src/main/kotlin/splice/desktop/DesktopService.kt) |
| `POST /api/claude/door` | Body `{"model"?: string}` (an empty string means none). 200 with the `claude` state, `said` (including the linking result) and `default_from`; 400 when the model isn't in the door. | [DesktopRoutes.kt](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt); [ClaudeLane.kt](../../features/desktop/src/main/kotlin/splice/desktop/lane/ClaudeLane.kt) |
| `POST /api/claude/retire`, `POST /api/claude/restore` | Body `{"heads": ["<command-or-key>", …]}` or `{"all": true}`, exactly one of them, and optionally `"anyway": true`. Always 200 `{"ok": bool, "said": [string, …]}`; `ok` is false when any named head stayed as it was. | [RetirementMount.kt](../../app/src/main/kotlin/splice/app/retire/RetirementMount.kt); [HeadRetirement.kt](../../app/src/main/kotlin/splice/app/retire/HeadRetirement.kt) |
| `GET /api/claude/heads` | How each head launches now, without launching anything: `{"lane"?: "door" or "head", "heads": [{key, command, folder, gateway, retired}]}`. | [HeadRetirement.kt](../../app/src/main/kotlin/splice/app/retire/HeadRetirement.kt) |
| `GET /api/claude-head` | Returns `mode`, `resolves_to`, `shim_path`, `real_path` and `settings_problem`. If the real program cannot be resolved, also returns `problem` and `found` (candidate paths). | [LaunchMount.kt](../../app/src/main/kotlin/splice/app/control/mount/LaunchMount.kt); [ClaudeHeadRoutes.kt](../../features/launch/src/main/kotlin/splice/launch/wrap/ClaudeHeadRoutes.kt) |
| `POST /api/claude-head/use` | `{"path":"…"}` selects a runnable Claude Code for the wrap. Returns the updated status. | [ClaudeHeadRoutes.kt](../../features/launch/src/main/kotlin/splice/launch/wrap/ClaudeHeadRoutes.kt) |
| `POST /api/claude-head/wrap`, `POST /api/claude-head/unwrap` | Swap plain `claude` on `PATH` for splice's launcher, or back. Writes nothing in `~/.claude`. 200 `{}` for wrap or `{"said":"…"}` for unwrap; 409 `{"error"}` when refused. `wrap` answers 503 when there is no `claude` head and `claude` isn't on the door. | [ClaudeHeadRoutes.kt](../../features/launch/src/main/kotlin/splice/launch/wrap/ClaudeHeadRoutes.kt) |

**Peer messaging.** [PeersMount.kt](../../app/src/main/kotlin/splice/app/control/peer/PeersMount.kt).

**When it is mounted.** These routes exist only when the control server has both a session registry and a peer store. The daemon always builds the store from `<settings dir>/peers/`. Until the daemon wires the helper supervisor and the journal, routes that need them answer 503 with `peer messaging is not available in this build` or `this peer's helper is not running` ([ControlServer.kt](../../app/src/main/kotlin/splice/app/control/ControlServer.kt), [PeersWiring.kt](../../app/src/main/kotlin/splice/app/peer/PeersWiring.kt)).

**Auth.** Rows marked **peer** admit only a key that begins `splp_` and belongs to a registered peer. The management key gets 403 `use the peer's own key`, and any other bearer, the console key included, gets 401 ([ControlGuard.kt](../../app/src/main/kotlin/splice/app/control/mount/ControlGuard.kt)). Every other row is **operator**.

**Refusals.** A refusal body is `{"error":"…"}`. An unknown peer name is 404 `no peer has that name`.

| Method and path | Auth | Body, query and answer | Source |
| --- | --- | --- | --- |
| `POST /api/peers` | operator | Body `{"name", "cwd"?, "sendTo"?: [..], "owner"?: {"pid","procStart","pidDomain"}, "displayName"?, "seat"?, "nativeInbox"?, "harness"?}`. Returns 201 for a new peer, 200 for a repeat, with the register answer shown in [Peer JSON output](#peer-json-output). 400 for a bad shape, name, cwd or scope, or an owner that is not live. 409 for a taken or reserved name. | [PeerRegisterRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerRegisterRoute.kt) |
| `GET /api/peers`; `GET /api/peer/list` (alias) | operator | Retires dead-owner peers, then returns `{"peers":[…]}`. It lists this machine's peers and sessions only. | [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt); [TailnetPeerRows.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/TailnetPeerRows.kt) |
| `POST /api/peers/locate` | operator | Body `{"to"}`. Where a send from a shell to that target goes: `{"where":"here"}` when something on this machine answers to it, 404 when nothing here could, 400 for a bad body. The `{"where":"machine",...}` answer is not given in this build, because no other machine lists a session. | [PeerSendRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRoute.kt) |
| `POST /api/peers/prune` | operator | Body `{"staleDays"?: N, "purge"?: bool, "dryRun"?: bool}`. Returns `{"retired","pruned","dryRun","purged"}`. 400 when `staleDays` is below 1. | same |
| `POST /api/peers/codex` | operator | Body `{"thread","home","cwd","peerName"?,"owner"?:{"pid","procStart","pidDomain"}}`. Returns 201 for a new or changed binding, 200 for an unchanged one: `{"name","sessionId","keyFile","socket","pid","owner"}`. 400 for a bad shape. 409 when the app-server cannot reach the thread, when there are already 64 threads, or on a name conflict. | [PeerCodexRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerCodexRoutes.kt) |
| `DELETE /api/peers/codex/{thread}?purge=true` | operator | Revokes the thread's peer. Returns `{"revoked","purged"}`. 404 when the thread has no binding. | [PeerManagementRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerManagementRoutes.kt) |
| `DELETE /api/peers/{name}?purge=true` | operator | Revokes the peer. Returns `{"revoked","purged"}`. `purged` is true only when the journal was deleted. | same |
| `POST /api/peers/{name}/rotate` | operator | Returns `{"keyFile"}`. The old key fails at once. | same |
| `PUT /api/peers/{name}/limit` | operator | Body `{"perMinute","burst"}` or `{"default": true}`. Returns `{"name","limit":{"perMinute","burst"}}`. 400 outside 1–600 a minute or a burst of 1–100. | [PeerLimitRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerLimitRoute.kt) |
| `PUT /api/peers/{name}/webhook` | operator | Body `{"url","bearerFile"?}`, where `bearerFile` is an absolute path. Returns `{"url","secretFile","bearer": bool}`. 400 for a URL or bearer file that is refused. | [PeerWebhookRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerWebhookRoutes.kt) |
| `DELETE /api/peers/{name}/webhook` | operator | Returns 200 with `{}`. | same |
| `POST /api/peers/{name}/webhook/test` | operator | Returns 200 with `{"outcome":"pushed"\|"failed","httpStatus","detail"?}`. 409 when the peer has no webhook. | same |
| `POST /api/peers/self/send`; `POST /api/peer/send` (alias) | peer | Body `{"to","text","id"?,"pid"?,"procStart"?}`. Returns 200 when delivered, 202 when accepted or queued: `{"msgId","status","to":{"name","sessionId"},"repeat"?}`. A `to` naming another machine (`<peer>@<machine>`) is 503 `unavailable`, and nothing is sent. Refusals: 400, 403 (outside `sendTo`), 404, 409, 413 (more than 32,768 bytes), 429 with `Retry-After`, 502, 503. | [PeerSendRoute.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRoute.kt); [PeerSendRequest.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSendRequest.kt) |
| `GET /api/peers/self/inbox?after=N&limit=N&kinds=a,b` | peer | `after` must be at least 0 (default 0). `limit` is 1–200 (default 50). `kinds` is a subset of `message,receipt,webhook,codex` (default all). Returns `{"items","next","unread"}`. | [PeerSelfRoutes.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerSelfRoutes.kt) |
| `POST /api/peers/self/inbox/ack` | peer | Body `{"through": seq}` with seq at least 0. Returns `{"read": cursor}`. | same |
| `GET /api/peers/self/sent/{msgId}`; `GET /api/peer/status/{msgId}` (alias) | peer | Returns the sent record (see [Peer JSON output](#peer-json-output)). For a Desktop Project chat whose receipt has not come back, `receipt.source` says how the message got there: `desktop` when its command started, `inbox` when the chat acknowledged it. 404 when this peer sent no message with that id. | same |
| `POST /mcp/splice-peers` | peer | JSON-RPC MCP over HTTP for the six `splice-peers` tools. 403 `unavailable` unless the peer has a live owner and is a Codex thread or an auto-subscribed harness peer. It is mounted with the peer routes, ahead of the generic `/mcp/{name}`. | [PeerMcpTools.kt](../../features/sessions/src/main/kotlin/splice/sessions/peercontrol/PeerMcpTools.kt) |

**MCP on the control listener.** [McpMount.kt](../../app/src/main/kotlin/splice/app/control/mount/McpMount.kt) registers these rows when the daemon has an MCP host. The daemon always builds one at boot ([ControlPlane.kt](../../app/src/main/kotlin/splice/app/ControlPlane.kt)), so every row is registered in a running daemon. The `/api/mcp/hub/*` rows are always registered too. When the hub cannot run on this machine, each of them answers `503 {"error":"the MCP hub is off on this machine: <reason>"}` ([McpHubCalls.kt](../../integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubCalls.kt)). Every `/api/mcp*` row takes **operator** auth. `/mcp/{name}` takes **MCP** auth: the MCP access key, the management key or the console key ([ControlGuard.kt](../../app/src/main/kotlin/splice/app/control/mount/ControlGuard.kt)). Handlers: [McpRoutes.kt](../../integrations/mcp/src/main/kotlin/splice/control/mcp/McpRoutes.kt), [McpHubRoutes.kt](../../integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubRoutes.kt), [McpAccessRoutes.kt](../../app/src/main/kotlin/splice/app/control/api/mcp/McpAccessRoutes.kt), [McpHarnessRoutes.kt](../../app/src/main/kotlin/splice/app/control/api/mcp/McpHarnessRoutes.kt), [McpReplacements.kt](../../integrations/mcp/src/main/kotlin/splice/control/mcp/McpReplacements.kt).

| Method and path | Auth | Purpose and reply |
| --- | --- | --- |
| `GET /api/mcp` | operator | Host state: `hosting`, `servers` by name (hosted rows have `eligible: true`, `hosted`, `sessions`, and optionally `rss_bytes`, `last_activity`, `started_at`, `last_error`; pass-through rows have `eligible: false` and `reason`), `sources.servers` (the census), and `plans` (what Claude Code would load for each running session's folder). |
| `POST /api/mcp/access-key/rotate` | operator | Body `{"header_files":["/abs/path", …]}`. Rotates the MCP access key, then rewrites the auth headers of entries in those files that point at `http://127.0.0.1:<control port>/mcp/` or `:3095/mcp/`. Reply: `{"rotated":true,"access_key_file","files":[{"file","matched_headers","updated","backup_file"?,"error"?}]}`. The reply is 500 if any file failed; the rotation still stands. `previous_key` in the body is a 400. |
| `POST /api/mcp/access-key/headers` | operator | Retries the header rewrite without rotating. Body `{"header_files":[…],"previous_key":"<64 hex>"}`. A missing, malformed or still-active `previous_key` is a 400. Same reply, with `rotated: false`. |
| `POST /api/mcp/services/refresh` | operator | Refreshes all installed services and native Codex entries. Returns `200 {"ok":true,"registered":false}` with no registrations or no refresher wired, or `200 {"ok":true,"registered":true}` on success. A failed start or native update returns 503 with `ok:false` and `error`. |
| `POST /api/mcp/{name}/test` | operator | Probes the server with `initialize`: `{"ok","started","round_trip_ms","tools"?,"error"?,"kind"?}`. |
| `GET /api/mcp/{name}/replacement` | operator | `{"phase":"serving\|draining\|replacing\|stopped","pid","active_requests","unsettled_request_ids","backend_state_transfer"}`, or 404 `MCP server is not running`. |
| `POST /api/mcp/{name}/drain`, `POST /api/mcp/{name}/resume` | operator | Pause or reopen admission to the child. Same reply, or 404. `resume` is a 503 while a replacement runs. |
| `POST /api/mcp/{name}/replace` | operator | Starts the currently configured command, checks the live sessions' protocol and capabilities, then retires the old child. On refusal: 503 with the reason, the old child keeps its sessions, and admission stays paused. |
| `GET /api/mcp/harnesses` | operator | The harness registration snapshot the console reads. It never contains credentials, headers, env maps or raw URLs. |
| `POST /api/mcp/harnesses/import` | operator | Body `{"sources"?:[…],"servers"?:[…]}`. Reply `{"ok":true,"imported","names","state"}`. An unknown source is a 400; a registry write failure is a 500. |
| `POST /api/mcp/harnesses/sync` | operator | Body `{"harnesses"?:[…],"import"?:false}`. 200 when every harness synced, 500 otherwise. 400 for `unknown MCP harness` or `no target harnesses detected`. |
| `POST /api/mcp/hub/resolve`, `/attest`, `/start`, `/listing`, `/roots` | operator | Callbacks from the native front: resolve a route, attest a holder, start a holder, publish a `tools/list`, record a roots request. |
| `POST /api/mcp/hub/replacement/pin/acquire`, `…/pin/confirm`, `…/pin/release` | operator | Front callbacks that pin a route during a holder replacement. |
| `POST /api/mcp/hub/replacement/start`, `…/retire`, `…/commit`, `…/rollback`, `…/exit` | operator | Front callbacks: start the candidate, retire the old holder, commit or roll back, report an exit. |
| `POST /mcp/{name}` | MCP | Streamable HTTP: one JSON-RPC message in, JSON out. A `tools/call` that has no answer after a second is answered as an event stream instead, if the client accepts `text/event-stream`: that call's own progress, a `: ping` every 15 s, then the answer as its last `event: message`. `initialize` returns `Mcp-Session-Id`. A body that is not UTF-8 is a 400 with a JSON-RPC error. |
| `GET /mcp/{name}` | MCP | Event stream: `: open`, then `event: message` frames, with a `: ping` every 15 s. 405 for a server the daemon answers itself (an mcp mode); 400 for an unsupported `MCP-Protocol-Version`; 404 `session not found`. |
| `DELETE /mcp/{name}` | MCP | Ends the session: 200, or 404 for no such session, or 400 for a bad protocol version. Always 200 for a server the daemon answers itself. |

**Mods on the control listener.** [ModsMount.kt](../../app/src/main/kotlin/splice/app/mods/ModsMount.kt) and [ModHandoverMount.kt](../../app/src/main/kotlin/splice/app/mods/ModHandoverMount.kt) are always registered. Reads accept the **operator** keys. Install, switch, remove and handover accept the **management key only**; the console key gets a 401. Before the daemon has loaded its mods, every route answers 503. Errors are `{"error":"…"}`: 400 for bad input, 404 for an unknown mod, 409 for a conflict (changed files without `accept`), 500 when the files cannot be updated.

| Method and path | Auth | Purpose and reply |
| --- | --- | --- |
| `GET /api/mods` | operator | `{"mods":[row…]}`: the TypeScript mods sorted by name, then every other extension the daemon has: its modes by name (each the row of `GET /api/modes`), the archives of the projects it serves now, and the capabilities of splice.toml in file order. Every row has `id`, `extension` (`mod`, `mode` or `capability`), `runtime` (`ts`, `builtin`, `jar`, `http` or `mcp`), `runs` and `declared` (`where`, `text`, and `path`, `table` and `project` where it has them). `handoverDropped` is present when a daemon handover dropped events. |
| `GET /api/mods/{name}` | operator | One TypeScript mod's row, or 404. A mode or a capability is not found by this route. |
| `POST /api/mods` | management key | Body `{"source":"/abs/path","link"?:false,"bunPath"?:"/abs/bun"}`; no other keys are accepted. 201 with the row. The reply comes after the new mod has settled. |
| `PUT /api/mods/{name}` | management key | Body `{"enabled":true,"accept"?:false,"grant"?:["watch-turns"]}`; `accept` and `grant` need `enabled: true`. `grant` adds to what the mod was granted and, alone, does not restart a running mod. 200 with the row, whose `granted` lists its capabilities and `missing` what it uses and lacks. |
| `DELETE /api/mods/{name}` | management key | `{"name","linked"}`. |
| `POST /api/mods/handover` | management key | Internal: a retiring daemon hands its undelivered mod events (at most 64 per batch) to the next one. 204; 400 for an invalid batch; 503 when the runner is not taking batches. |
| `POST /api/mods/handover/call` | management key | Internal: a retiring daemon sends the next one a project tool's call made in an answer it is still finishing. The next daemon waits up to 30 s for the project's mods, runs the call once however often it is sent, and answers `{text, error}`; `503` while its mods do not run |

A mod row is the `mod.json` manifest's fields plus `runtime`, `enabled`, `linked`, `source`, `hashChecked`, `state` (`starting`, `running`, `restarting`, `stuck`, `failed` or `disabled`), `failed`, `dropped`, `bunPath`, `droppedByEvent`, `droppedTransport`, `droppedLogLines` and `restartsInWindow`. Some fields appear only sometimes:

- `linkedPath` and `linkNotice` appear on a linked mod.
- `why`, `pid` and `lastError` appear when they apply.
- `notice`, `bunVersion`, `served`, `refused` and `declaredNotServed` appear once the mod has loaded.

**Modes.** The two core rows are always registered. A mode's own routes are registered for every mode the daemon found, whether or not the mode is switched on. They use **operator** auth and register after every other route. A path already taken leaves the affected mode off. When the modes have not loaded, the core rows answer 503 `{"error":"this daemon has not loaded its modes"}` and no mode route is registered. A mode route parses its body as JSON (400 when it is not JSON). It passes the first value of each query parameter. It answers with the status and JSON the mode returns, or 500 naming the exception the mode threw. The routes below are the ones the in-tree modes declare. An installed external mode can declare more. See [Modes](modes-and-extensions.md#modes).

| Method and path | Purpose and reply | Source |
| --- | --- | --- |
| `GET /api/modes` | `{"modes": [row…]}`, every mode found, sorted by name. The row is shown below the table. | [ModesMount.kt](../../app/src/main/kotlin/splice/app/modes/ModesMount.kt); [ModeRows.kt](../../features/modes/src/main/kotlin/splice/modeshost/ModeRows.kt) |
| `PUT /api/modes/{name}` | Writes a mode's switch and returns the mode's row as it is now. Switching an `mcp` mode also republishes Claude Desktop's configuration. A refusal carries its own status and `{"error"}`. | [ModesMount.kt](../../app/src/main/kotlin/splice/app/modes/ModesMount.kt); [ModeSwitch.kt](../../features/modes/src/main/kotlin/splice/modeshost/ModeSwitch.kt) |
| `GET /api/suggested-tasks` | `ccdsession`: `{"tasks": [...]}`, optionally for one `session`. | [CcdSessionRoutes.kt](../../modes/ccdsession/src/main/kotlin/splice/modes/ccdsession/CcdSessionRoutes.kt) |
| `POST /api/suggested-tasks/{task_id}/claim` | `ccdsession`: claims a task. The body is `{"surface": "..."}`, default `unknown`. Returns `{"task"}`. Errors: 400 `invalid_task_id` (the id must be `task_` plus 8 hex digits), 409 `in_flight` or `not_pending`, 404 `not_found`. | same |
| `POST /api/suggested-tasks/{task_id}/resolve` | `ccdsession`: records an `outcome`, with `session_id` when a session was started. Returns `{"task"}`. Errors: 400 (`body_required` or the outcome's error), 404 `not_found`. | same |
| `GET /api/chapters` | `ccdsession`: `{"chapters": [...]}`, optionally for one `session`. | same |
| `GET /api/modes/gather/last` | `gather`: what the last workspace scan recorded, `{"session", "project", "brief_bytes", "files_scanned", "matched_files", "manifests_found": [...], "docs_found": [...], "elapsed_ms", "outcome": "added" \| "pass"}`. It holds counts and file names only, never file contents. `session=<id>` asks for that session's scan, and 404 `{"error": "no gather record for session <id>"}` when it has none. With no `session` and no scan yet it answers `{"last": null}`. | [GatherMode.kt](../../modes/gather/src/main/kotlin/splice/modes/gather/GatherMode.kt); [GatherRecord.kt](../../modes/gather/src/main/kotlin/splice/modes/gather/GatherRecord.kt) |
| `GET /api/template/said` | `template`: `{"session", "said": [...]}`. `session` is required; without it the route answers 400. | [TemplateMode.kt](../../modes/template/src/main/kotlin/splice/modes/template/TemplateMode.kt) |
| `GET /api/visual/view` | `visual`: `{"html", "meta"}` for the view resource named by `uri`. 404 for a view the manifest does not declare. | [VisualView.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualView.kt); [VisualMode.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualMode.kt) |
| `GET /api/visual/pages/{id}` | `visual`: a kept page, `{"html", "title", "height"?}`. 404 for an id the mode does not keep. | [VisualPages.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualPages.kt) |
| `GET /api/visual/feeds/{name}` | `visual`: `{"name", "found", "updated", "data"}`, or `{"name", "found": false}` for a feed not held. 400 for a bad name. | [VisualFeeds.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualFeeds.kt) |
| `PUT /api/visual/feeds/{name}` | `visual`: writes a feed; `splice feed` calls this. The body is the value as strict UTF-8 JSON: not `null`, and at most 64 KiB compact. The name is a letter or digit followed by up to 39 letters, digits, `-` or `_`. Returns `{"said", "name", "updated", "bytes"}`. Errors: 400 for a bad name, a missing body, a non-strict value or `null`; 413 for a value over 64 KiB. Feeds live in memory, and a 65th feed drops the one written longest ago. | [VisualFeeds.kt](../../modes/visual/src/main/kotlin/splice/modes/visual/VisualFeeds.kt); [ModeRouteCall.kt](../../features/modes/src/main/kotlin/splice/modeshost/ModeRouteCall.kt) |

A mode row, as `GET /api/modes` lists it and `PUT /api/modes/{name}` returns it:

| Field | Meaning |
| --- | --- |
| `name`, `summary`, `kind` | The manifest's name and summary, and `door` or `mcp`. |
| `display_name` | The name the console shows. The in-tree modes have fixed names: `ccdsession` is Claude Desktop Sessions, `tableapp` Interactive Tables, `visual` Visual Stage, `gather` Context Gatherer, `template` Door Mod Template and `templateapp` MCP App Mod Template. Any other name is split into words at `_`, `-`, spaces and lower-to-upper case changes, each word capitalised, with common acronyms (`MCP`, `UI`, `API`, `CLI`, `URL` and others) in capitals. |
| `is_template` | True for `template` and `templateapp`, the starter templates. |
| `external` | Present, and true, only for a mode loaded from an installed mod archive rather than built into splice. |
| `server` | The MCP server name. `server_taken` appears on an `mcp` mode only, true when one of your own MCP servers already has that name (the mode is then not served). |
| `prompt` | Whether the mode carries a prompt (`prompt.md`). |
| `lifecycle_only` | True when the mode declares no tools and no UI resources and acts only through its hooks. Such a mode never enters a session's tool list. |
| `tools` | `[{name, offered_as, description, _meta?}]`. |
| `resources` | `[{uri, name, mimeType, _meta}]`. |
| `hooks` | `[{moment, timeout_s, on_failure: "open" \| "closed", order, worker}]`. `worker` is `"in-process"`, `{"kind": "http", "url"}` or `{"kind": "mcp", "server", "tool"}`. |
| `callers_off`, `on_for` | The callers (`door`, `head`, `desktop`) the manifest keeps the mode off for, and the ones it turns it on for. |
| `on` | `{"value", "from"}`: on for every head, and where that came from (`manifest`, `splice.toml`, `head` or `never`). |
| `callers`, `heads` | `{<caller or head>: {"on", "from"}}`. |

The console's Settings page lists these as **Splice Mods**; see [Modes](modes-and-extensions.md#modes) and [A request-lifecycle-only mode](modes-and-extensions.md#a-request-lifecycle-only-mode).

**Server-mode administration on loopback.** [ServerMount.kt](../../app/src/main/kotlin/splice/app/control/server/ServerMount.kt); [ServerModeRoutes.kt](../../app/src/main/kotlin/splice/app/control/server/ServerModeRoutes.kt); [ServerLedgerRoutes.kt](../../app/src/main/kotlin/splice/app/control/server/ServerLedgerRoutes.kt); [ServerModeReplies.kt](../../app/src/main/kotlin/splice/app/control/server/ServerModeReplies.kt). These **operator** routes are registered whatever `[server]` says. This is a separate surface from the remote listener's `/server/api/*`, and `splice server` uses only these routes. The console's Server page uses them too.

*Setting up, starting and stopping.* [ServerLifecycleRoutes.kt](../../app/src/main/kotlin/splice/app/control/server/ServerLifecycleRoutes.kt); [ServerLifecycleBodies.kt](../../app/src/main/kotlin/splice/app/control/server/ServerLifecycleBodies.kt); [ServerConfigureRequest.kt](../../app/src/main/kotlin/splice/app/control/server/ServerConfigureRequest.kt); [ServerCommandCatalog.kt](../../integrations/topology/src/main/kotlin/splice/topology/ServerCommandCatalog.kt); [DaemonServer.kt](../../app/src/main/kotlin/splice/app/server/DaemonServer.kt). These four answer whether or not server mode is running. They read `splice.toml` from disk at each request, check only the `[server]` findings, and start or stop the listener inside the running daemon, without a restart. Errors are `{"error":"…"}`; a configuration refusal adds `"findings":[{"path","message"}]`. See [Team Server Mode](team-server-mode.md).

| Method and path | Body, reply and status codes |
| --- | --- |
| `GET /api/server/status` | Always 200, also when server mode is off. Reply: `{"enabled", "running", "reason", "listen", "tls", "tls_cert", "tls_key", "commands", "admins", "drain_seconds", "drain_max_seconds", "key_prefix", "backup_configured", "eligible_commands", "ineligible_commands", "state", "dynamic_upstreams", "config_path"}`.<br>`enabled` is whether `splice.toml` declares `[server]`. `reason` is null while running; otherwise it says why not: `splice.toml` does not parse, the server is configured but stopped (or failed to start, with the cause), or it is not configured yet. `tls` is true when both `tls_cert` and `tls_key` are set. `listen` is null when blank.<br>`eligible_commands` is `[{name, provider, dialect, kind: "head" \| "provider", auth_kind}]`, each head command and each provider no head runs that a team may be served. `ineligible_commands` has the same fields plus `reason`: a personal plan login (licensed for one person), the reserved name `server`, an undeclared provider, a command two heads share, or a command that collides with another provider's name.<br>`state` is null unless server mode runs with `[server.state]`; then it is `{"state": "up" \| "starting" \| "off", "until", "message", "last_error", "last_checked"}`. `dynamic_upstreams` names the `[server.upstreams]` keys, sorted. |
| `POST /api/server/configure` | Body `{"listen", "commands": [...], "admins"?: [...], "tls_cert"?, "tls_key"?, "drain_seconds"?, "start"?}`. `listen` is a `host:port`; `commands` is required, an array of command names. `admins` left out keeps the current list. `tls_cert` and `tls_key` left out keep their value, and `null` or `""` clears it. `drain_seconds` left out or `null` keeps its value. `start` defaults to true. The rest of `[server]` and of `splice.toml` is kept.<br>The new `[server]` is checked and written through the one `splice.toml` writer; with `start`, server mode then starts (or restarts) on it.<br>200 `{"configured": true, "started", "running", "restart_required", "reason", "listen"}`. A start that could not happen in this daemon is still a 200, with `started: false` and the `reason`.<br>400 for a body of the wrong types, or with `findings` for a `[server]` the checks refuse. 500 when `splice.toml` on disk does not parse (nothing is written). 503 when this control plane has no `splice.toml` writer. |
| `POST /api/server/start` | No body. Starts server mode from the `[server]` in `splice.toml`, or restarts it when it already runs (the old listener drains first).<br>200 `{"started", "running", "restart_required", "reason", "listen"}`. `restart_required: true` with `started: false` means this daemon cannot start it live: `restart splice to start team server mode`.<br>400 when `[server]` has no `listen`, or with `findings`. 409 with `error` when the listener failed to open. 500 when `splice.toml` does not parse. 503 when server mode is not wired into this control plane. |
| `POST /api/server/stop` | No body. Drains and closes the listener; the daemon keeps running. 200 `{"stopped": true, "running": false, "reason"}`, where `reason` is null, or `server mode is not running` when there was nothing to stop. 409 with `error` if it is still running. 503 when not wired. A stop lasts until the next start or daemon restart: a daemon that boots with `[server]` in `splice.toml` starts it again. |

*Keys, people, usage and budgets.* [ServerModeRoutes.kt](../../app/src/main/kotlin/splice/app/control/server/ServerModeRoutes.kt); [ServerLedgerRoutes.kt](../../app/src/main/kotlin/splice/app/control/server/ServerLedgerRoutes.kt). After auth, these answer 409 `{"error":"this daemon runs no server: splice.toml has no [server]"}`, `server mode did not start on <listen>: <why>` or `server mode is stopped` when server mode is not running. Refusals are `{"error":"…"}`. The bodies and replies are the ones shown under [Team-server administration](#team-server-administration).

| Method and path | Body or query, and reply |
| --- | --- |
| `GET /api/server/keys[?person=<email>]` | `{"keys":[row…]}`. A non-email `person` is a 400. |
| `POST /api/server/keys` | `{"person","name"?,"expires"?}` returns 201 `{"key", …row}`. |
| `POST /api/server/keys/import` | Admits an existing key by its hash, the same as the listener's [`POST /server/api/keys/import`](#remote-server-mode-listener): body `{"person","prefix","hash","expires_at"?,"revoked_at"?,"team"?,"device"?,"name"?}`, 201 with the row plus `team`, 400 for invalid input, 409 for a hash or prefix that already exists. The audit actor is `control`. There is no `splice server` verb for it. |
| `DELETE /api/server/keys/{prefix}` | 200 with the row, or 404. |
| `DELETE /api/server/people/{person}/keys` | `{"person","revoked":N}`. |
| `PUT /api/server/people/{person}` | `{"inflight"?,"rpm"?,"tpm"?,"upstream"?,"team"?,"commands"?:"all"\|[…]}` returns `{"person","inflight","rpm","tpm","upstream","team","commands"}`, with `null` for unset values. A setting sent as `null` is taken back. |
| `PUT /api/server/teams/{team}` | `{"commands":[…]\|null}` returns `{"team","commands"}`. `null` takes the team's list back. |
| `GET /api/server/upstreams` | `{"upstreams":[{"provider","name","url","healthy","inflight"}],"state"?:{"state":"up\|starting\|off","until","message","last_error","last_checked"}}`. `state` is present when `[server.state]` is configured. |
| `GET /api/server/audit[?tail=N]` | `{"entries":[…]}`, default 100, clamped to 1–2,000. |
| `POST /api/server/backup` | `{"to","key","files","taken_at"}`. 409 with no `[server.backup].to`; 502 on failure. |
| `GET /api/server/usage/rows?since=\|from=&to=[&person=]` | `{"window","rows"}`. |
| `GET /api/server/usage?since=\|from=&to=[&by=][&format=json\|csv\|md]` | JSON report by default. `csv` is `text/csv; charset=utf-8` and `md` is `text/markdown; charset=utf-8`. |
| `POST /api/server/usage/export` | `{"to","rows","hours","written"}`. 409 when no export is configured; 502 on failure. |
| `GET /api/server/budgets` | `{"budgets":[…]}`. |
| `PUT /api/server/budgets` | `{"scope":"person\|team","name","daily_usd"?,"monthly_usd"?,"action"?:"block\|warn"}` returns the budget row. A limit sent as `null` is taken back; a budget left with none is removed and answers `{"scope","name","removed":true}`. |

#### Gateway model serving

These **operator** routes back the console's Gateway page. They choose which of each provider's models the gateway lists, and set the starting models and reasoning defaults. Every reply is JSON with `Cache-Control: no-store`. Until the door is open, each route answers 503 `{"error":"splice gateway: the door opens once the daemon's providers are up"}`. Sources: [GatewayMount.kt](../../app/src/main/kotlin/splice/app/control/gateway/GatewayMount.kt), [GatewayPatchParser.kt](../../app/src/main/kotlin/splice/app/control/gateway/GatewayPatchParser.kt), [GatewaySnapshot.kt](../../app/src/main/kotlin/splice/app/control/gateway/GatewaySnapshot.kt), [GatewayModelPolicy.kt](../../features/models/src/main/kotlin/splice/models/catalog/GatewayModelPolicy.kt), [LatestModelSelector.kt](../../features/models/src/main/kotlin/splice/models/catalog/LatestModelSelector.kt).

**Serving modes.** Each provider has one, stored owner-only in `<state>/gateway-models.json` as `{"version": 1, "providers": {"<key>": {"mode", "enabled_ids", "disabled_ids"}}}`. A provider with no entry is `latest`.

- **`latest`** (the default) lists the newest model of each family. A family is the model ID without its version numbers, date stamps and preview tags, so variants such as `-mini` or `-codex` stay families of their own. Models the provider pins, assigns to tier slots, or (on a provider without a login) declares by hand are also listed unless explicitly disabled.
- **`all`** lists every model the provider reports.
- **`none`** hides every model.

`enabled_ids` adds models to `latest`; `disabled_ids` hides models in `latest` or `all` and takes precedence. Newly discovered models can still appear. A legacy `custom` list becomes `latest` with the named models enabled, or `none` for an empty list.

The serving mode filters what the gateway lists: `GET /door/v1/models` for both keys, the model list of `splice claude` and `GET /api/claude`, and Claude Desktop's picker. It does not filter routing: a request that names a model left off the list still runs, so open sessions and scripts on an older model keep working. A change applies at once, with no restart, and republishes Claude Desktop's configuration.

| Method and path | Body, reply and status codes |
| --- | --- |
| `GET /api/gateway` | 200 with the snapshot below. |
| `PATCH /api/gateway/models` | Sets serving modes, in one of three body forms. When several are present, `preset` wins over `providers`, which wins over `provider`.<br>`{"provider": "<key>", "mode": "all" \| "latest" \| "none", "enabled_ids"?: [...], "disabled_ids"?: [...]}` sets one provider.<br>`{"providers": {"<key>": {"mode", "enabled_ids"?, "disabled_ids"?}, ...}}` sets several.<br>`{"preset": "all" \| "latest", "provider_keys"?: [...]}` sets the providers named in `provider_keys`, or, with no `provider_keys`, all of them: `latest` then clears every entry, and `all` sets every provider in the door, Desktop-only and signed-out ones included.<br>Mode words are case-insensitive. Overrides are arrays of strings; IDs lose any tier suffix and are stored sorted and without repeats. Setting `latest` without overrides removes the provider's entry.<br>200 with the snapshot plus `"applied": true`. 400 `{"error"}` for a body that is not an object, no `provider`, `providers` or `preset`, an unknown mode, a `preset` other than `all` or `latest`, `custom` without `enabled_ids`, or a list that is not all strings. 500 when `gateway-models.json` cannot be written. |
| `POST /api/gateway/refresh` | No body. Asks every provider for its live model list now and republishes the catalog.<br>200 with the snapshot plus `"refreshed": true`. 500 `{"error"}` when the refresh fails. |
| `PATCH /api/gateway/defaults` | A non-empty object with any of these keys:<br>`terminal_starting_model`: string or `null`. The model the terminal's `claude` starts on, without changing its lane; `null` or `""` goes back to the default rule.<br>`desktop_starting_model`: string or `null`. Claude Desktop's starting model; its configuration is republished when Desktop is on.<br>`effort`: string or `null` (`null` clears it). The `effort` knob, which takes a restart.<br>`reasoning_summary`, `show_reasoning`: strings, for the `summary` and `showReasoning` knobs.<br>`replay_reasoning`, `mirror_reasoning`: booleans, for `replayReasoning` and `mirrorReasoning`. splice pins `mirrorReasoning` to false whatever is sent.<br>The knobs are written as [`PATCH /api/config`](#local-daemon-control-and-console) writes them, then the terminal model, then the Desktop model.<br>200 with the snapshot plus `"applied": true`, `"restart_required": [<knob>...]` and, when the values could not be saved, `not_persisted`.<br>400 for an empty object, an unknown key (`unknown gateway default <key>`), or a value of the wrong type. 400 `{"error": "one or more gateway defaults were rejected", "rejected": {"<knob>": "<why>"}}` when a knob value is invalid: the valid knobs are still applied, and the starting models are not. 400 with the door's reason for a starting model it cannot start on. |

The snapshot:

```json
{
  "door_url": "http://127.0.0.1:3096/door",
  "control_port": 3096,
  "total_discovered_models": 14,
  "total_served_models": 6,
  "terminal": { "lane": "door", "starting_model": "…", "starting_model_selector": "…", "starting_model_label": "…", "starting_from": "…", "door_available": true },
  "desktop": { "enabled": true, "mode": "app", "mode_said": "…", "starting_model": "…", "starting_model_selector": "…", "starting_model_label": "…", "seatd_installed": true, "seatd_version": "…", "managed_policy_status": "current", "managed_policy_detail": "…", "restart_pending": false },
  "defaults": { "effort": null, "effort_options": ["none", "minimal", "low", "medium", "high", "xhigh", "max"], "effort_restart_required": true, "reasoning_summary": "detailed", "reasoning_summary_options": ["detailed", "concise", "auto", "none"], "show_reasoning": "text", "show_reasoning_options": ["text", "thinking", "off"], "replay_reasoning": true, "mirror_reasoning": false, "mirror_reasoning_locked": true },
  "providers": [
    { "key": "codex", "label": "ChatGPT", "family": "openai", "auth_kind": "…", "account_status": "ready", "account_detail": "Ready", "desktop_only": false, "mode": "latest", "total_count": 9, "served_count": 3, "latest_ids": ["…"],
      "left_out_fields": [ { "field": "…", "turns": 12 } ],
      "models": [ { "id": "…", "label": "…", "selector": "…", "gateway_id": "…", "served": true, "is_latest": true, "context_window": 400000 } ] }
  ],
  "door_models_preview": [ { "id": "…", "display_name": "…", "description": "…" } ]
}
```

- `terminal.lane` is `door` or `head`. `desktop.mode` is `off`, `standard`, `app` or `other`, and `enabled` is true for `standard` and `app`.
- `managed_policy_status` is `current`, `partial` (the wrapper is set but the merge policy needs updating), `missing` or `unreadable`; see [`splice desktop wrapper`](#claude-desktop-splice-desktop).
- `providers` lists the door's providers, then the ones only Desktop runs (`desktop_only: true`), then the signed-out ones. `account_status` is `ready`, `quota_full` (`account_detail` names the full `5h` or `7d` window) or `needs_signin`. A signed-out provider has no models. `left_out_fields` lists the request fields its turns ran without because splice does not know them, with the turns since the daemon started, most first; it is empty when there are none and absent on a signed-out provider.
- Each model's `id` is its ID without a tier suffix; `served` says whether the provider's serving mode lists it, and `is_latest` whether `latest` would.
- `door_models_preview` is the list the terminal key's `GET /door/v1/models` returns now.

### Local inference door and per-head listeners

**Local door aliases on the control port.** `/door/v1/…` and `/desktop/v1/…` register the same three routes and serve the same door. `/desktop` is the older path, kept for Desktops set up before the door had two callers.

**Authentication.**
- A caller presents either the **Desktop key** (`<state>/desktop-key`) or the **terminal key** (`<state>/terminal-key`), as `Authorization: Bearer <key>` or `x-api-key: <key>`.
- When `Authorization` is present it decides, and `x-api-key` is ignored.
- No other key (management, console, turn) opens these routes.

**Admission and refusals.**
- The terminal key is always admitted. The Desktop key is admitted only while Desktop is on: `splice desktop on`, or a side-by-side launch.
- With no door open on this control plane, any caller gets **401**. The daemon opens the door before it binds the control port, so its own callers don't see this.
- Every refusal the door itself makes is **400** in Anthropic's error shape: no key it holds, the Desktop door off, no provider in the door, a body that isn't JSON, or a model the door doesn't serve. 401 and 403 are avoided because Claude Code shows those as AWS credential errors.
- Turn and count paths accept `?beta=true`.
- Source: [DesktopRoutes.kt](../../app/src/main/kotlin/splice/app/control/DesktopRoutes.kt), [DesktopDoor.kt](../../features/desktop/src/main/kotlin/splice/desktop/DesktopDoor.kt), [DesktopCaller.kt](../../features/desktop/src/main/kotlin/splice/desktop/DesktopCaller.kt), [TerminalCaller.kt](../../features/desktop/src/main/kotlin/splice/desktop/lane/TerminalCaller.kt), [DaemonDesktop.kt](../../app/src/main/kotlin/splice/app/desktop/DaemonDesktop.kt).

| Method and path | Purpose |
| --- | --- |
| `GET /door/v1/models`, `GET /desktop/v1/models` | Model discovery; the answer depends on which key is presented (below). |
| `POST /door/v1/messages`, `POST /desktop/v1/messages` | A Messages turn, sent to the provider the request's `model` selects, for that caller. A model only Desktop runs (Antigravity) is refused for the terminal key and for Claude Code CLI requests. |
| `POST /door/v1/messages/count_tokens`, `POST /desktop/v1/messages/count_tokens` | Counts tokens for the selected model. |
| `POST /remote-door/v1/messages`, `POST /remote-door/v1/messages/count_tokens`, `GET /remote-door/v1/models` | The relay to another machine's door while `splice desktop on --door` put Claude (Splice) there: the Desktop key is required (as a bearer or `x-api-key`), held back, and replaced by `Authorization: Bearer splice-lan`; the request goes to the recorded door at the same path (only a machine on an older build that still shares takes it). 400 without the key, or while no other machine's door is recorded. |

**`GET /door/v1/models` answers each key differently.** For both keys, each provider lists only what its [serving mode](#gateway-model-serving) lets through: by default the newest model of each family, plus the models it pins, slots or declares by hand. A turn that names a model left off the list is still served.

*Terminal key:* one page of the gateway's list, in `splice claude --json` order. `limit` is clamped to 1–1000 (default 1000). `after_id` starts the page after the row with that ID; an unknown ID starts from the top.

```json
{
  "object": "list",
  "data": [
    { "id": "claude-opus-5-5", "display_name": "Claude Opus 5.5", "description": "…", "created_at": "2026-10-01T00:00:00Z",
      "type": "model", "object": "model", "created": 1790812800, "owned_by": "claude" },
    { "id": "claude-grok-4", "display_name": "Grok 4", "description": "…", "type": "model", "object": "model",
      "created": 1795046400, "created_at": "2026-11-19T00:00:00Z", "owned_by": "xai" }
  ],
  "has_more": false,
  "first_id": "claude-opus-5-5",
  "last_id": "claude-grok-4"
}
```

Each row is in Anthropic's list shape and OpenAI's at once. A row keeps the date (`created_at`, `created`) and owner (`owned_by`) its provider published, a date published in one shape given in the other too; a row whose provider published no date says `2026-11-19T00:00:00Z` (`1795046400`), a fixed placeholder, and one with no owner names the provider that runs it.

A selector without `claude` or `anthropic` in it is listed as `claude-<selector>`, because Claude Code drops other IDs. The door reads that spelling back as the selector.

*Desktop key:* Desktop's whole catalog in one answer, ignoring `limit` and `after_id` (`has_more` is always false). Claude's models come first, newest first, then the Desktop default when it belongs to another lab, then the rest. Each row keeps the provider's own properties and adds:
- `type`, `id`, `display_name`, and `description` when it isn't blank.
- For Claude models: `anthropic_family_tier`, and `is_family_default`.
- `supports_1m`, `prefer_1m` and `max_input_tokens`.
- `max_effort_level` and `supports_reasoning`.
- `capabilities.effort`.
- `object`, `created`, `created_at` and `owned_by`, as on the terminal key's rows, so an OpenAI client reads the list too.
- A `thinking` object `{"type": "effort", "effort_options": [{id, name, recommended?}]}` when the provider gave no `thinking`.
- `runtime` (`max_input_tokens`, `effort_levels`, `default_effort`).

Source: [GatewayDiscovery.kt](../../integrations/claude-code/src/main/kotlin/splice/client/desktop/GatewayDiscovery.kt), [GatewayModels.kt](../../features/desktop/src/main/kotlin/splice/desktop/GatewayModels.kt), [DoorCatalog.kt](../../features/desktop/src/main/kotlin/splice/desktop/catalog/DoorCatalog.kt), [DoorModelWire.kt](../../features/desktop/src/main/kotlin/splice/desktop/catalog/DoorModelWire.kt). For how the catalog is built, see [The model catalog and reasoning picker](claude-desktop.md#the-model-catalog-and-reasoning-picker).

**Head HTTP.** Head auth is separate from local control auth, and a head reads its credential from `Authorization: Bearer` or `x-api-key`:

- **Head caller.** On a head that holds its own upstream credential, the caller presents the turn key or the management key. A key a rotation retired is refused with 401.
- **Client-auth heads.** On a head that forwards the caller's own login, splice's keys are never accepted in any forwarded header. Such a call is refused with a sentence naming the environment variable that carried the key.
- **Heads with their own logins.** When such a head also holds logins of its own, the caller must prove it is splice's: `x-splice-launch-proof` must carry the turn key, or the caller must forward a login the pool already holds.
- **Forwarding-only heads.** A head that holds no credential of its own also needs some credential on a turn. It does not need one for the models list or a token count.

Foreign `Host` headers are refused with 403 before routing, by the same rule as the control port. There are no per-head `/mgmt/*`, console or `/api/*` routes.

| Method and path | Purpose, auth and reply | Source |
| --- | --- | --- |
| `GET /health` | **Open.** `{"ok": true, "port": <bound port>, "version", "head": "<key>"}`. | [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt); [HeadDiagnostics.kt](../../features/turns/src/main/kotlin/splice/head/HeadDiagnostics.kt) |
| `GET /v1/models` | **Head caller.** Head-local discovery: `{"object": "list", "data": [...]}`, one row per catalog model. | [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt); [ClientAuth.kt](../../features/turns/src/main/kotlin/splice/head/ClientAuth.kt) |
| `GET /wire` | **Management key only**, on every kind of head. The turn key and the console key are refused. Returns the last `last` upstream request bodies (default 0); 404, naming the knob, when the wire tap is off. | [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt); [ClientAuth.kt](../../features/turns/src/main/kotlin/splice/head/ClientAuth.kt) |
| `POST /v1/messages` | **Head caller**, plus a credential on a forwarding-only head. Runs a Messages turn. A request carrying `x-splice-liveness-probe` is refused before dispatch. | [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt); [ClientAuth.kt](../../features/turns/src/main/kotlin/splice/head/ClientAuth.kt) |
| `POST /v1/messages/count_tokens` | **Head caller.** A local estimate, `{"input_tokens": n}`. No upstream call is made. | [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt); [CountTokens.kt](../../features/turns/src/main/kotlin/splice/head/CountTokens.kt) |

### Remote server-mode listener

The listener routes each request itself:

1. It rewrites a first path segment named in `[server.aliases]` to the command or door that alias stands for. With `"/v1" = "claude-team"`, the path `/v1/chat/completions` is read as `/claude-team/v1/chat/completions`, and every check after that applies to the rewritten path.
2. It answers the open routes.
3. It checks the key on every other request, then hands it to the admin API, a mode, the team door or a served command.

**Server key** means a live key this server issued (minted, signed in or imported), sent in `x-api-key` or `Authorization: Bearer`; `x-api-key` wins if both are sent. A missing, unknown, revoked, superseded or expired key is a 401 `authentication_error`, whose message names the case and never repeats the key.

**Server admin** also requires the key's person to be in `[server].admins`. When `[server].admin_cidrs` is set, the client address must also fall in one of those ranges; the address is read from `X-Forwarded-For` only when the request comes from `[server].trusted_proxies`. Otherwise the request is a 403.

Errors use the Anthropic shape `{"type":"error","error":{"type":"…","message":"splice server: …"}}`, and the OpenAI-style routes use OpenAI's shape. While a stop drains (`[server].drain_seconds`), every request that carries a live key is a 503 with `Retry-After`. See [ServerRequests.kt](../../features/server/src/main/kotlin/splice/server/relay/ServerRequests.kt), [KeyAdmission.kt](../../features/server/src/main/kotlin/splice/server/caller/KeyAdmission.kt), [AdminAccess.kt](../../features/server/src/main/kotlin/splice/server/caller/AdminAccess.kt), [ClientAddresses.kt](../../features/server/src/main/kotlin/splice/server/caller/ClientAddresses.kt), [PathAliases.kt](../../features/server/src/main/kotlin/splice/server/path/PathAliases.kt), [DrainGate.kt](../../features/server/src/main/kotlin/splice/server/load/DrainGate.kt), [ShareErrors.kt](../../features/share/src/main/kotlin/splice/share/server/ShareErrors.kt), and [Routes the listener answers](team-server-mode.md#routes-the-listener-answers).

| Method and path | Purpose, auth and condition | Source |
| --- | --- | --- |
| `GET /health` | Open. `{"status":"ok"}`, or 503 `{"status":"draining"}` from the moment a stop begins. | [ServerRequests.kt](../../features/server/src/main/kotlin/splice/server/relay/ServerRequests.kt) |
| `GET /server/signin` | Open. `{"issuer","client_id","authorization_endpoint","scopes":["openid","email","profile"],"domains":[…],"key_days"}`; the client secret is never included. 502 if the provider's discovery document cannot be read. Without `[server.signin]`, both sign-in paths are 404. | [SigninRoute.kt](../../features/server/src/main/kotlin/splice/server/signin/SigninRoute.kt) |
| `POST /server/signin/token` | Open. Body `{"code","code_verifier","redirect_uri","nonce","device"}`. Each field is one non-blank line, `device` is at most 64 characters, and `redirect_uri` must be a loopback callback. Returns 200 with a key bound to the device, valid for `key_days`, in the same shape as a key create. Any failure is a 401 `sign-in refused: …` and mints nothing. More than `rate_per_minute` tries per client address per minute is a 429 with `Retry-After`. | [SigninRoute.kt](../../features/server/src/main/kotlin/splice/server/signin/SigninRoute.kt); [SigninAttempts.kt](../../features/server/src/main/kotlin/splice/server/signin/SigninAttempts.kt) |
| `GET /server/install` | Open. A POSIX `sh` bootstrap (`text/x-shellscript`). It sets `SPLICE_RELEASE_BASE_URL` to `[server.client].download_url`, and `SPLICE_VERSION` when `minimum` is set. It runs that release's `install.sh`, then `splice remote add <origin>`. 404 without `download_url`. | [ClientInstallRoute.kt](../../features/server/src/main/kotlin/splice/server/web/ClientInstallRoute.kt) |
| `GET /server/forward-auth`, `HEAD /server/forward-auth` | Open route that checks its own credential, for a reverse proxy's auth subrequest. It accepts a server key in a header, else the `splice_forward_auth` cookie (key-only mode) or the signed `__Host-splice-forward` session cookie (when `browser_origin` is set). An admitted caller gets an empty 200 with these headers: `X-Splice-Person`, `X-Splice-Team` (when known), `X-Splice-Admin`, the `email_header` (default `X-Auth-Request-Email`), and `role_header` (`admin` or `user`) when that is configured. A caller who is not an admin and is not matched by `allow` is a 403; a missing or invalid credential is a 401. 404 without `[server.forward_auth]`. Every answer is `Cache-Control: no-store`. | [ForwardAuthRoute.kt](../../features/server/src/main/kotlin/splice/server/web/ForwardAuthRoute.kt); [ServerPublicRoutes.kt](../../features/server/src/main/kotlin/splice/server/web/ServerPublicRoutes.kt) |
| `GET /server/forward-auth/login` | Open only when `[server.forward_auth].browser_origin` is set. Optional `return_to` (a local path; default `/`). Returns a 303 to the identity provider with PKCE and a five-minute flow cookie. 400 for a bad `return_to`; 502 if discovery fails. | [BrowserForwardAuth.kt](../../features/server/src/main/kotlin/splice/server/web/BrowserForwardAuth.kt); [BrowserAuthCookies.kt](../../features/server/src/main/kotlin/splice/server/web/BrowserAuthCookies.kt) |
| `GET /server/forward-auth/callback` | Same condition. Needs the flow cookie, a matching `state` and one `code` (otherwise 401); rate-limited like sign-in (429). A caller who is not an admin and is not matched by `allow` is a 403. On success it sets the session cookie for `session_seconds` and returns a 303 to `browser_origin` + `return_to`. | [BrowserForwardAuth.kt](../../features/server/src/main/kotlin/splice/server/web/BrowserForwardAuth.kt) |
| `GET /` | Server key. `{"machine","commands":[{"command","head","running","models":[…],"logins":[…]}]}` for the commands in `[server].commands`. | [ShareCatalog.kt](../../features/server/src/main/kotlin/splice/server/routes/ShareCatalog.kt) |
| `GET /server/profile` | Server key. `{"key":{"person","prefix","expires_at"},"commands":[{"command","models":[{"id","context_window"}]}],"signin":{"issuer","client_id","domains"},"telemetry":{"otlp":"<origin>/server/otlp"},"client":{"minimum","download_url"}}`. `signin` and `telemetry` are `null` when their section is not configured. `splice login --key-stdin`, `join`, `remote add` and `remote refresh` read this route. | [ProfileRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/ProfileRoute.kt); [ServerProfile.kt](../../core/src/main/kotlin/splice/core/server/ServerProfile.kt) |
| `POST /server/client/checkin` | Server key, only with `[server.client].checkin = true`. The body is strict JSON with exactly one string field, `{"version":"0.7.0"}`, at most 4 KiB (400 for any other body, 413 if larger). Returns `{"person","version","minimum","served"}`. The server keeps each person's latest report in memory. | [ClientCheckins.kt](../../features/server/src/main/kotlin/splice/server/client/ClientCheckins.kt) |
| `POST /server/otlp/v1/logs`, `/metrics`, `/traces` | Server key, only with `[server.telemetry]` (otherwise 404). OTLP/HTTP as `application/json`, `application/x-protobuf` or `application/protobuf`, plain or gzip, up to 8 MiB. The relay stamps the person and team on every resource and forwards to `forward_to`. The collector's 2xx passes through. A collector 429 or 503 becomes 503, other failures 502, and a timeout 504. A bad content type or encoding is 400; an oversized body is 413. | [TelemetryRelay.kt](../../features/server/src/main/kotlin/splice/server/telemetry/TelemetryRelay.kt); [ResourceStamp.kt](../../features/server/src/main/kotlin/splice/server/telemetry/ResourceStamp.kt) |
| `GET /server/metrics` | **Server admin.** Prometheus text (`text/plain; version=0.0.4`) of each person's live traffic, prefixed by `[server].metrics_prefix` (default `splice_server_`). | [ServerAdmin.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerAdmin.kt); [PrometheusExposition.kt](../../features/server/src/main/kotlin/splice/server/metrics/PrometheusExposition.kt) |
| `GET /server/api/keys[?person=<email>]` | **Server admin.** `{"keys":[row…]}`. | [ServerApi.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerApi.kt) |
| `POST /server/api/keys` | **Server admin.** `{"person","name"?,"expires"?}` returns 201 `{"key", …row}`. | [ServerApi.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerApi.kt) |
| `POST /server/api/keys/import` | **Server admin.** Admits a key by its hash, never the key itself. Body `{"person","prefix","hash","expires_at"?,"revoked_at"?,"team"?,"device"?,"name"?}`. `prefix` is 4–64 of `A-Z a-z 0-9 _ -`. `hash` is the 64-hex SHA-256 of the key. The times are ISO UTC. `device`, `name` and `team` are single lines (`device` and `name` at most 64 characters), and a `team` also becomes the person's team. Returns 201 with the row plus `team`. 400 for invalid input; 409 for a hash or prefix that already exists. | [ServerApi.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerApi.kt); [KeyImport.kt](../../features/server/src/main/kotlin/splice/server/keys/KeyImport.kt); [ServerKeyFormat.kt](../../core/src/main/kotlin/splice/core/topology/ServerKeyFormat.kt) |
| `DELETE /server/api/keys/{prefix}` | **Server admin.** The revoked row, or 404. | [ServerApi.kt](../../features/server/src/main/kotlin/splice/server/routes/ServerApi.kt) |
| `GET /server/api/usage` | **Server admin.** Same query and reply as the loopback `/api/server/usage` (`format` defaults to `json`). | [UsageApi.kt](../../features/server/src/main/kotlin/splice/server/ledger/UsageApi.kt) |
| `GET /server/api/audit[?tail=N]` | **Server admin.** `{"entries":[…]}`, default 100, clamped to 1–2,000. | [ServerAudit.kt](../../features/server/src/main/kotlin/splice/server/audit/ServerAudit.kt) |
| `POST /server/api/backup` | **Server admin.** `{"to","key","files","taken_at"}`. 409 with no `[server.backup].to`; 502 on failure. | [ServerBackupStore.kt](../../features/server/src/main/kotlin/splice/server/backup/ServerBackupStore.kt) |
| any method `/server/mod/{name}/...` | Server key. Served by mode `{name}` when `[modes.<name>].server_routes` is true. The mode gets the person, team and admin flag (never the key), only credential-free headers and query values, and a body of up to 1 MiB. With `server_admin_only`, a non-admin is a 403. An unserved mode or an unknown path is a 404; a handler that throws is a 500. | [ModRoute.kt](../../features/server/src/main/kotlin/splice/server/mod/ModRoute.kt); [ServerModRoutes.kt](../../core/src/main/kotlin/splice/core/server/ServerModRoutes.kt) |

Any other path under `/server/`, or another method on these paths, is a 404. The listener has no admin routes for people, teams, budgets, upstreams, usage rows or export; those exist only on the loopback `/api/server/*` routes.

**Remote team door and command relays.** Every row below needs a **server key**.

- **The team door** serves the providers that `[server].commands` names, either by provider key or by a head that runs the provider. It is limited further by the person's allowlist. It answers 503 while it is starting, and a model no served provider runs is a 400.
- **A command route** needs a command that `[server].commands` names. Any other name is a 404 that lists the offered commands. A head that is not running is a 503.
- **A turn** (`…/messages` or `…/chat/completions`) goes through admission. The first refusal that applies answers:
  - 403 when the person may not use that provider or command.
  - 500 when the usage ledger cannot be written.
  - 503 with `Retry-After` when no upstream is up.
  - 400 when a blocking budget is spent.
  - `busy_status` (default 429) with `Retry-After` past `inflight_total` or `inflight_per_upstream`.
  - 429 with `Retry-After` past the person's in-flight, per-minute or token caps.
- **An old client.** A client older than `[server.client].minimum` gets the upgrade notice instead (a 200 in the conversation, or the configured 400 or 426), and it takes no slot.
- **The relay.** `/{command}/v1/*` relays any method and path to the head on loopback, with this machine's turn key in place of the person's key. Forwarded headers that hold a key this server issued are withheld from the provider.

| Method and path | Purpose | Source |
| --- | --- | --- |
| `GET /door/v1/models` | The models of the served providers this person may use. | [TeamDoorRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/TeamDoorRoute.kt); [TeamDoor.kt](../../features/desktop/src/main/kotlin/splice/desktop/TeamDoor.kt) |
| `POST /door/v1/messages`, `POST /door/v1/messages/count_tokens` | A team turn routed by model, or a count. A count takes no slot but the allowlist still applies. There is no remote `/desktop/v1`; other `/door` paths are 404. | [TeamDoorRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/TeamDoorRoute.kt) |
| `GET /{command}/launch[?auth=&models=]` | The launch description for a served command. | [HeadCommandRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/HeadCommandRoute.kt); [ShareCatalog.kt](../../features/server/src/main/kotlin/splice/server/routes/ShareCatalog.kt) |
| `GET /{command}/v1/models`, `POST /{command}/v1/messages`, `POST /{command}/v1/messages/count_tokens` | Relayed to the head (see the head table). A count takes no slot. | [HeadCommandRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/HeadCommandRoute.kt); [HeadEngine.kt](../../features/turns/src/main/kotlin/splice/head/HeadEngine.kt) |
| `POST /{command}/v1/chat/completions`, `GET /{command}/v1/models`, `GET /{command}/v1/models/{model...}` | Only when the command's provider speaks `openai-chat`. A completion goes straight to the provider, not through the head; the models list and lookup are the provider's rows of the catalog the door serves, by the IDs a completion sends on (503 while the door is still starting). Errors are in OpenAI's shape. A completion is always taken here. The `GET`s are taken only without an `anthropic-version` header, so Claude Code's own models `GET` still reaches the head. Model IDs may contain slashes, and an unlisted ID is a 404. | [OpenAiRoute.kt](../../features/server/src/main/kotlin/splice/server/routes/OpenAiRoute.kt); [ProviderModelListing.kt](../../features/server/src/main/kotlin/splice/server/routes/ProviderModelListing.kt); [DaemonServer.kt](../../app/src/main/kotlin/splice/app/server/DaemonServer.kt) |

### Native MCP front

The front is a separate, optional loopback listener that serves only the paths below. It checks the bearer from the request head before it reads the body. A request to any other path, or with the wrong bearer, gets a 401 and the connection is closed. The bearer must be exactly `Authorization: Bearer <key>`:

- On `/mcp/*`: the MCP access key from `<state>/mcp-hub/access-key`.
- On `/mgmt/mcp/holders/*`: the management key from `<state>/mgmt-key`.

Neither the console key nor `x-api-key` is accepted. Its daemon callbacks are the `/api/mcp/hub/*` rows above.

Limits: 64 KiB of headers, 64 MiB of body, and 256 open connections.

A pending in-place upgrade refuses nothing: requests are served as usual until the front hands over, and one that arrives during the handover waits for the new program. See [Main.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/front/Main.kt), [Hub.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/front/Hub.kt), [Http.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/http/Http.kt), [Upgrade.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/lifecycle/Upgrade.kt) and [HolderDrainViews.kt](../../integrations/mcp-hub/src/linuxX64Main/kotlin/splice/hub/replace/HolderDrainViews.kt).

| Method and path | Auth | Purpose and reply |
| --- | --- | --- |
| `POST /mcp/{name}` | MCP access key | `{name}` is the non-empty rest of the path; an empty name is a 404. The body must be one JSON-RPC object (otherwise 400). `initialize` reads `X-Splice-Launch` to pick the route. Every other message needs the `Mcp-Session-Id` of a session on the same server, otherwise 404 `no such session; initialize again`. Notifications and client answers get 202, or 503 when the holder isn't ready or admission is paused. A `tools/call` from a client that accepts `text/event-stream` is answered as an event stream from the start: a comment every 15 s, that call's own progress, then the answer. A cancelled call's stream ends with no answer. A front that stops ends every other open one with an error. Every other request gets JSON. |
| `GET /mcp/{name}` | MCP access key | Opens the session's event stream; a new stream replaces the old one. 404 `no such session`. |
| `DELETE /mcp/{name}` | MCP access key | Ends the session if there is one. Always 200. |
| other methods on `/mcp/{name}` | MCP access key | 405. |
| `POST /mgmt/mcp/holders/drain` | management key | Body `{"server","launch"}` (400 if not an object with both). Pauses admission to that holder: 200 with the drain status, or 503 with what blocks it. |
| `DELETE /mgmt/mcp/holders/drain` | management key | Same body. Reopens admission: 200, or 503. |
| `POST /mgmt/mcp/holders/drain/status` | management key | Same body. 200 with the status, or 404 `no replacement drain for this target`. |
| `POST /mgmt/mcp/holders/drain/replace` | management key | Same body. Replaces the drained holder: 200, 503 or 404. Other methods on these three paths are 405. |

The drain status reply:

```json
{
  "target": { "server": "github", "launch": "L1" },
  "captured_socket": "...", "captured_generation": "...",
  "protocolVersion": "2025-11-25", "capabilities": {},
  "admission": "paused", "wire_outstanding": 0, "clients_attached": 1, "settled": true,
  "replacement": { "state": "paused", "candidate_socket": "...", "candidate_tuple": "...",
                   "candidate_generation": "...", "candidate_shared": true, "blocker": "..." }
}
```

`admission` is `paused` or `open`. The `candidate_*` fields appear only while a candidate holder exists, and `blocker` only when something blocks the replacement.

### Metrics at a glance

Neither the control port nor any head listener registers a `/metrics` route. The local Prometheus scrape is `GET /api/perf/metrics` on the control port (the metrics key or operator auth; 404 while the exporter is disabled, 503 while it is unavailable). The remote server's admin scrape is `GET /server/metrics` on the server-mode listener. Head listeners serve no metrics. See [Prometheus metrics](interpretability-and-observability.md#prometheus-metrics). Console assets, browser navigation and upstream or client URLs are not API routes. Temporary sign-in callback listeners, such as the one in [OAuthLoginFlow.kt](../../integrations/oauth/src/main/kotlin/splice/oauth/OAuthLoginFlow.kt), are not persistent daemon routes.

## Related pages

- [Getting Started](getting-started.md)
- [Configuration Reference](configuration-reference.md)
- [Door and Launchers](door-and-launchers.md)
- [Providers and Accounts](providers-and-accounts.md)
- [Console and Sessions](console-and-sessions.md)
- [Claude Desktop](claude-desktop.md)
- [MCP Hub and Sync](mcp-hub-and-sync.md)
- [Peers and Harnesses](peers-and-harnesses.md)
- [Team Server Mode](team-server-mode.md)
- [Modes and Extensions](modes-and-extensions.md)
- [Disk and Privacy](disk-and-privacy.md)
- [Interpretability and Observability](interpretability-and-observability.md)
- [Architecture and Troubleshooting](architecture-and-troubleshooting.md)
