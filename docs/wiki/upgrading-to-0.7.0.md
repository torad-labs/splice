[README](../../README.md) · [Wiki Home](README.md)

# Upgrading to v0.7.0

This guide takes a working 0.6.x install (0.6.4 most often) to v0.7.0. Nothing in it is mandatory: an unchanged 0.6.4 `splice.toml` boots on 0.7.0, your heads keep their commands, and your logins, keys and sessions stay where they are. Four commands cover the upgrade: `splice upgrade` installs the release, `splice check-config --fix` moves head-held values to their providers, `splice setup --update` offers what 0.7.0 adds, and `splice doctor` confirms the result.

The main change is that splice is now **one gateway with one model list**. Every provider in `splice.toml` is served at the door, and Claude Code, Claude Desktop, the LAN door and a team server all read the same catalog. Custom heads still work, but they are deprecated. The rest of this page lists what changed, who is affected and what to do. For the complete record, see the [CHANGELOG](../../CHANGELOG.md).

## What's new in 0.7.0

- **One door for every client.** Claude Code, Claude Desktop, the LAN door and a team server read one model list, served at `/door/v1`; see [Door and launchers](door-and-launchers.md#claude-on-splices-door).
- **The newest models by default, and a Gateway page to change that.** Each provider lists the newest model of each of its families plus the models you configured; a model left out still runs when you name it. The console's Gateway page switches a provider to `all` or `none` and single models on or off; see [Which models a provider lists](door-and-launchers.md#which-models-a-provider-lists-latest-all-none).
- **`seatd` ships with the release.** The `seatd` 0.1.0 runtime bundle is republished beside the jar, checked against a pinned hash, and installed only with your consent; see [The seatd runtime](getting-started.md#the-seatd-runtime).
- **Managed Claude Code policy for Desktop.** `splice desktop wrapper --install` merges the `processWrapper` and `parentSettingsBehavior` keys Desktop's Code tab needs, with a backup; see [Claude Desktop](claude-desktop.md#managed-code-tab-launcher).
- **Peers over sockets, and seatd-backed sessions.** `splice peer` gives any session or program a named mailbox, and `splice launch claude` starts a named `seatd` seat that `splice session list|read|screen|stop|resume` inspects and controls; see [Peers and harnesses](peers-and-harnesses.md#named-peers) and [Door and launchers](door-and-launchers.md).
- **Live provider availability.** `splice accounts [--available] [--json]` shows which signed-in accounts and models can serve a turn now, and `splice launch claude` reads the same answer before it starts a session: it warns when the model you ask for is spent and, with `--fail-if-exhausted`, refuses; see [Live account availability](providers-and-accounts.md#live-account-availability) and [Seat and availability options](door-and-launchers.md#seat-and-availability-options).
- **Mods and modes.** `splice mod` installs TypeScript mods that are told about sessions and turns, and modes add MCP Apps and door hooks that see a request or a response. A mode can now be hooks alone, with no tools, and `gather` is the first one that ships: it hands a session a short summary of its folder before the first turn; see [Modes and extensions](modes-and-extensions.md#which-extension-do-i-want).
- **Team Server Mode.** The console's Server page sets a server up, starts and stops it and imports keys ([Set up a server from the console](team-server-mode.md#set-up-a-server-from-the-console)). A restart hands over without cutting a turn, `[server.state]` lets your own automation mark an upstream up, starting or off, `[server.upstreams.<provider>]` re-reads a provider's server addresses without a restart, and keys from another gateway import under their own prefix; see [Team server mode](team-server-mode.md#restarting-without-cutting-turns).
- **Observability.** Per-head traces, wire capture, reasoning display and replay, OTLP export and `splice doctor --json` reports; see [Interpretability and observability](interpretability-and-observability.md).

## At a glance

| Area | What 0.7.0 brings | Read more |
| --- | --- | --- |
| Gateway and models | One model list for every client; provider tables carry `pinned_model`, `model_slots`, `context_window`, standing prompts and `overrides`; `splice add provider`; `[door.commands]` and `[door.selector_aliases]`; custom-provider keys (`credential_command`, `ca_file`, `served_window`, `error_messages`, `max_output_tokens`, `picker`) | [Providers and accounts](providers-and-accounts.md) |
| Custom heads | Deprecated; each head command now starts Claude Code through the gateway; `splice claude retire`, `restore` and `check` | [Door and launchers](door-and-launchers.md) |
| Launchers | `splice launch claude [--profile <name>]` and `splice launch claude-desktop` run splice beside your own `claude` and Desktop; `[launch.profiles.<name>]`; setup no longer wraps `claude` | [Door and launchers](door-and-launchers.md) |
| Claude Desktop | Opt in to `seatd`, then `splice desktop on` puts Chat, Cowork and the Code tab on splice with nothing to paste; managed `processWrapper` through `splice desktop wrapper [--print\|--check\|--install]`; console policy overrides and profile sync | [Claude Desktop](claude-desktop.md) |
| Antigravity (`agy`) | Gemini models in Desktop's Chat and Code tab, live `set_model` switching, subagent Task panes, skills in autocomplete, the Desktop harness map | [Claude Desktop](claude-desktop.md) |
| MCP | Opt-in import into a Splice MCP registry, console import UI, sync to agy, Codex and Desktop, daemon auto-sync, stale-entry pruning in agy | [MCP hub and sync](mcp-hub-and-sync.md) |
| Accounts, peers and sessions | Bare `splice login` and `/login` open the console's Accounts page; `splice accounts` shows live availability; `splice peer` mailboxes; `splice launch claude` seats and `splice session`; `splice setup` installs and migrates Codex peer hooks | [Providers and accounts](providers-and-accounts.md), [Peers and harnesses](peers-and-harnesses.md) |
| Team Server Mode | The team door at `/door/v1`, key prefixes and imported keys of another gateway's shape, key import, zero-cut restarts and long drains, `[server.state]`, `[server.upstreams.<provider>]`, `admin_cidrs`, forward auth with browser sign-in, client distribution, audit log, state snapshots, the console's Server page, OTLP relay, `metrics_prefix`, external cost meters | [Team server mode](team-server-mode.md) |
| Modes | `[modes.<name>]`, door hooks, MCP-kind modes, the `ccd_session` mode on by default, the `tableapp` sample | [Modes and extensions](modes-and-extensions.md) |
| Console | Rebuilt pages, old addresses redirect, the Server page, `/reply-view/`, live replies | [Console and sessions](console-and-sessions.md) |
| Lifecycle | Restarts and upgrades hand over at once (`--wait` brings the full wait back), `splice setup --update`, upgrade aftercare, an activated release that fails its checks is put back, rollback that checks your config first, the installer and `splice upgrade` verify every file | This page, [Getting started](getting-started.md) |
| Turns | LAN share is the door alone, compaction is refused only against a known ceiling, empty error tool results are repaired | [Door and launchers](door-and-launchers.md), [Architecture and troubleshooting](architecture-and-troubleshooting.md) |

## Linux with systemd: coming from 0.5.1

**Do not use 0.5.1's `splice upgrade` for a direct jump to the published 0.7.3.** The running updater is still 0.5.1. It can read the replacement jar's socket template and leave a literal `@ADDRESS@` in the unit files. A newer jar cannot change the rollback code already running.

Before migrating, save your working configuration, release directory and links, launcher and unit files, including any overrides. Record which TCP sockets systemd holds. To avoid running the old updater, use the [release installer](getting-started.md#install-a-release) pinned to a release containing the [socket template and symlink fixes](https://github.com/torad-labs/splice/pull/1040). If none is available, stay on the working build. Run `splice check-config`, then `splice restart` from a terminal if the installer left the old daemon running. Check `splice doctor` and the listeners below.

### If 0.5.1 already put itself back

Check the release links **before** considering another rollback, then compare the running version and listeners with the working installation:

```bash
releases="${SPLICE_SHARE_DIR:-$HOME/.local/share/splice}/releases"
ls -l "$releases/current" "$releases/previous"
splice version
splice listeners
systemctl --user show -p Id -p ActiveState -p Result -p Listen -p FragmentPath \
  splice.service splice-control.socket 'splice-head-*.socket'
ss -ltnp
curl -fsS http://127.0.0.1:3096/health    # repeat for each configured head port
```

- **Wrong rollback target:** 0.5.1 can leave `current` on 0.5.1 but `previous` on the rejected candidate. The rejection record stops automatic updates, not `--rollback`. Do not run `splice upgrade --rollback` in that state. Stay on the working release until a successful install makes it `previous`, or restore the known-good release **and** its link from your backup. The older updater may have pruned that release. A missing `previous` means there is no rollback target.
- **Healthy HTTP but failed sockets:** Java can hold every port alone. If the old daemon is running under `splice.service`, the socket files still match your working copies and the units failed with `service-start-limit-hit`, run `splice restart` once from a terminal and repeat the checks. Each formerly active socket should be active again, with systemd and Java sharing its port. Check the **new** startup entry in `~/.splice/logs/daemon.log`: for a control port and three inherited heads, expect `inherited=4 self-bound=0`.
- **Changed or invalid units:** the restart above was verified with intact unit files, not files containing `@ADDRESS@`. Compare `systemctl --user cat <unit>` with your backup before making changes. Do not remove custom services or socket overrides. The Linux ARM64 rehearsal needed external native epoll libraries; it did not establish that stock 0.5.1 can adopt sockets there.

When the updater itself includes the rollback repair, it keeps the earlier `previous` target and restores previously active Splice-owned TCP sockets before reporting recovery. It does not repair pre-existing damage.

## Upgrade step by step

### 1. Upgrade the release

Run the upgrade in a terminal:

```bash
splice upgrade --check   # optional: says whether a newer release is published
splice upgrade           # fetch, verify, check your config, activate, restart, run doctor
```

`splice upgrade` downloads the release from `https://splice.torad.ai/download` (or `SPLICE_RELEASE_BASE_URL`), streams each file through its SHA-256 from the release's `sha256sums.txt`, and stages it under `~/.local/share/splice/releases/`. It stages this platform's jar (`splice-linux-amd64.jar` and the like, about 121-127 MB) when the release lists one, the launch shim, and on Linux x86-64 the MCP hub pair. A SHA-256 mismatch refuses the upgrade and removes the download. [Verification](getting-started.md#verification) has the commands to check a release by hand.

When upgrading from 0.6.4, it then has the new release's own `doctor` and `check-config` read your install before anything stops. A release whose `check-config` refuses your `splice.toml` is never activated, and the running daemon stays as it was. After activation it restarts the daemon and requires `/health` to serve the new version with its heads ready and `splice doctor` to pass. When either fails, `splice upgrade` prints `putting back <old>, since <new> failed its checks`, activates the release you left again, restarts onto it, and records the failed release in `<state>/upgrade-rejected` so auto-update does not install it again.

The command you run belongs to the release you are leaving, so on this one hop **0.6.4's** `splice upgrade` does the work:

- 0.6.4's `upgrade` takes `--to vX.Y.Z`, `--now` and `--rollback`. Its default waits up to 30 minutes for in-flight turns to finish; `--now` skips that wait. `--wait` arrives with 0.7.0 and is refused by 0.6.4.
- An unchanged 0.6.4 file passes 0.7.0's check: head values that belong on a provider are warnings in 0.7.0, not refusals. If 0.7.0 does refuse your file, 0.6.4 prints every finding, removes the download and changes nothing. You can fix the findings by hand, or run 0.7.0's fix session from a downloaded copy of its jar, then run `splice upgrade` again:

  ```bash
  mkdir -p /tmp/splice-0.7.0 && cd /tmp/splice-0.7.0
  curl -fsSLO https://splice.torad.ai/download/v0.7.0/splice.jar
  curl -fsSLO https://splice.torad.ai/download/v0.7.0/sha256sums.txt
  grep ' splice.jar$' sha256sums.txt | sha256sum -c -   # macOS: shasum -a 256 -c -
  java -jar splice.jar check-config --fix
  ```

  Use the Java your install runs on. The fix session edits your usual `splice.toml` and backs it up first.

- 0.6.4 does not run 0.7.0's aftercare, so after this hop run `splice setup --update` yourself (step 3).

From 0.7.0 on, `splice upgrade` works as shown below. It has `--wait`, it offers the new release's fix session on a terminal, and it runs aftercare. Later upgrades use this behavior.

| Form | What it does |
| --- | --- |
| `splice upgrade` | Hands over at once under splice's systemd unit. Answers and compactions already arriving finish on the old daemon while the new one takes every new request. It still waits for compactions the restart would cut: on a provider that stops whole (Muse), on a local runtime with `slot_affinity` on, or on a daemon running outside the unit. A release with a new launcher version restarts the unit whole: that waits for every compaction and ends the other turns still running, unless you use `--wait`. |
| `splice upgrade --wait` | Waits for in-flight work on every command before restarting, up to the daemon's whole-turn cap (30 minutes by default). |
| `splice upgrade --now` | Still accepted; prints that it is no longer needed and upgrades without waiting. `--now` and `--wait` together are refused. |
| `splice upgrade --to vX.Y.Z` | Installs one version, including one listed in `upgrade-rejected`. |
| `splice upgrade --check` | Says what is installed and what is newest; stands alone. |
| `splice upgrade --rollback` | See [Roll back to 0.6.4](#roll-back-to-064). |

When a 0.7.x `splice upgrade` finds that the new release refuses your `splice.toml`, it runs that release's own `check-config --fix` in your terminal, checks again, and continues only when the file passes (`✓ config <version> accepts splice.toml now`). Without a terminal, for example from a script, it refuses and tells you to run `splice upgrade` in one. A successful upgrade also re-lays `splice.service` from the new jar, but a unit you override in `~/.config/systemd/user` stays yours. A launch shim you edited by hand is saved beside its release as `splice-launch.edited` and the diff against the new one is printed, so nothing is lost. Its aftercare (the new jar's `splice upgrade --aftercare`, run once the upgrade passed) refreshes `seatd` to the new release's pin when you opted in and an older `seatd` is installed, lays the Antigravity shim and the bundled Splice plugin files where they are missing or stale, and refreshes the MCP hub's units where the hub is installed. A step that fails is said and never fails the upgrade.

Aftercare never asks for consent. If you already opted in and still have `seatd` installed, the activated Splice release refreshes it to that release's pinned version. Otherwise, the interactive **What's new / action needed** list explains what's missing and points to `splice setup --update` or `splice desktop on`. Automatic aftercare skips the list and never opts you in.

The Desktop launcher and the Antigravity shim use that exact pin, not the newest binary on disk. Until it lands, a new launch passes through to Claude Code. After it lands, the next launch uses it without another restart. Sessions already running keep their original companion.

### 2. Read and move the configuration warnings

```bash
splice check-config          # read-only: exit 0 (clean or warnings), exit 3 (this build would refuse boot)
splice check-config --fix    # interactive: findings first, then warnings; nothing moves without your answer
```

A 0.6.4 head can hold values the gateway now reads from its provider. In 0.7.0 these are warnings: `check-config` prints them and exits 0, `splice doctor` shows them as WARN, and `daemon.log` names them with `[config] warning:` lines. Until you move them, the gateway serves the provider with a head's value when every head on it that says that value says the same one. If they disagree, the provider is served without the value and the warning says so.

| A 0.6.4 head holds | The move offered |
| --- | --- |
| `context_window` | To `[providers.<key>]` |
| `model_slots`, or `slot` on its `models` rows | To a `model_slots` map on `[providers.<key>]`; the head keeps its rows |
| `system_prompt`, `system_prompt_file`, `system_prompt_mode` | To `[providers.<key>]`, all three together in one move |
| An `overrides` knob a turn is served by (for example `maxInflight`) | To `[providers.<key>.overrides]` |
| A custom `discovery_prefix` | To `[door.selector_aliases]`; the head keeps its prefix |

The table is what `--fix` offers when the move is safe. A window, tier map, prompt or `overrides` knob moves only when the provider says none of it and every head on that provider would be served exactly what it is served now once the value is on the provider. When two heads on one provider hold different values, or another head says nothing and would start reading the moved value, the warning stays and no `[m]` is offered: moving either value would change how the other head is served. Nothing is written for such a warning unless you pick `[d]`, `[v]` or `[e]`, and each head keeps being served its own value meanwhile. To clear it, write the value the gateway should serve in `[providers.<key>]` yourself (`[e]` opens the file). A head that says the same value then stops warning. A head that says another keeps a warning ("says another, which the gateway serves; the head keeps its own") and keeps its own value until you remove its line, which serves it the provider's, or set it to the same value.

A head's `pinned_model` and its display and trace settings stay on the head. `model_slots` is not a new key: it existed on heads in 0.6.4. What's new is that a provider carries it and the door serves every mapped tier.

`--fix` works only in a terminal. Off one, it says so and only checks. It copies `splice.toml` once into `<state>/config-backups/` (by default `~/.splice/state/config-backups/`) before its first change. Each item offers these keys:

| Key | Action |
| --- | --- |
| `[m]` | Move the value (or a head's prompt keys together) to the table where the gateway reads it |
| `[d]` | Remove the line |
| `[v]` | Set a new value |
| `[e]` | Open your editor at the line (`$VISUAL`, else `$EDITOR`) |
| `[c]` | Clear a saved setting (offered only for one) |
| `[s]` | Skip this one for now |
| `[q]` | Quit |

The fix session checks a move before offering it. It offers `[m]` only when the result passes the same strict check boot uses. A standing prompt moves as one unit, and only if the provider has no prompt of its own and every head on that provider is served the same prompt, so one head's `append` never becomes another's `replace`. When a move isn't safe, including when sibling heads disagree, the warning says why and no `[m]` is offered. A key that isn't on offer, or a bare Enter, is answered with the keys that are, and the warning is not repeated. Multi-line strings move whole with their comments, and Windows line endings are kept.

Boot still refuses a provider `context_window` of zero or less, a provider that sets both `system_prompt` and `system_prompt_file`, and one whose `system_prompt_file` cannot be read. A retired knob saved in splice's state is cleared at daemon start after a copy to `config-backups/`. A retired knob set in your environment must be unset where you export it (a shell profile or a systemd unit).

### When the daemon refuses your configuration

**This describes 0.7.x.** From 0.8.0, [a part can be off while the rest runs](configuration-reference.md). In 0.7.x boot fails closed. A finding (an unknown key, a bad value, a `[modes.<name>]` table that names no mode) stops the daemon from starting, and every finding is listed at once, never one per attempt. A warning, such as the head-held values above, never stops it. Nothing ever boots past a finding and nothing fixes one silently.

| Who reads your file | What a finding does |
| --- | --- |
| `splice check-config` | prints every finding and exits 3; with only warnings it prints them and exits 0. It reads and never writes. Another exit code (1 or 2) means the build could not run the check at all |
| `splice upgrade` from 0.7.x | asks the new release's `check-config` before it stops anything. Exit 3 refuses the upgrade; any other answer is no verdict and also keeps the running daemon |
| `splice restart`, `POST /api/daemon/restart` and any launcher that must replace a stale daemon | refuse with the whole list and leave the running daemon up |
| Any other `splice` verb that loads `splice.toml` | prints the whole list and exits 1 |

On a terminal, each of these then offers the interactive fix session: `splice: a fix session can repair this now; your file is backed up before its first change`. It copies `splice.toml` once into `<state>/config-backups/` before its first edit, then walks each finding with the keys of the warning session above, each offered only where it applies (`[e]`, `[s]` and `[q]` always). When the file passes, the verb you ran runs again; a second failure is shown and never offered a second session. `splice check-config --fix` runs the session on demand, over findings first and then warnings, and ends with the check's own exit code. Without a terminal nothing is asked and nothing changes: the verb prints the list and exits non-zero, and `splice upgrade` tells you to run it in a terminal. After you fix a finding by hand, run `splice check-config` to see the exit 0 that means the next boot will succeed.

### 3. Set up what 0.7.0 adds

```bash
splice setup --update
```

This is the checkup for an existing install. It asks nothing about the plans and heads you already have, and offers only what this release adds, in this order:

1. Installing the optional `seatd` runtime bundle, if needed.
2. The side-by-side launchers you don't have yet: the `claude-splice` command and, where Claude Desktop is installed, the **Claude (Splice)** app.
3. Putting Claude Desktop on splice (`splice desktop on`) or moving it off the older Code-tab door.
4. Claude Code's managed `processWrapper` policy, when the managed settings do not name both keys: install or merge it now (the same steps as `splice desktop wrapper --install`: a timestamped backup, only the two splice keys changed, `sudo` where needed, and the `managed-settings.d/99-splice.json` drop-in where the main file can't be merged), show the commands, or skip.
5. MCP import and harness sync.
6. Codex peer hooks. Hooks written by hand for 0.6.4 that wrap the call in `sh -c '… jq …'`, set a SessionEnd timeout other than 3, use a matcher or repeat an entry are offered a migration to direct `splice peer codex attach|detach` lines. The old file is backed up to `hooks.json.bak` first.
7. Modes that are off. A running daemon restarts onto any mode you turn on.
8. `[daemon] auto_update`.
9. Antigravity readiness, when `agy` is installed: `seatd`, the managed policy, the shim and `agy`'s sign-in.

Declining `seatd` leaves terminal Claude and your other providers unchanged. Accepting installs the verified `seatd` release bundle republished with the Splice release you're running, powering Claude Desktop gateway mode, live model switching, Gemini through Antigravity, and Splice session launching and inspection. See [The seatd runtime](getting-started.md#the-seatd-runtime) for what it installs and where, and [Claude Desktop](claude-desktop.md#claude-desktop-on-splice) for what it enables. The full flow, including what runs without a terminal, is in [`splice setup --update`](getting-started.md#splice-setup---update).

The one gap the checkup only reports is systemd for the MCP hub, a program splice doesn't install: it prints what to do. Claude Code's managed settings are not in that group. Step 4 offers to install or merge them for you, through `sudo` where the file is not yours to write, after backing the file up. The checkup lays the Antigravity shim where it is missing and ends on `splice doctor`. Without a terminal, it only lists the gaps.

### 4. Check the result

```bash
splice doctor
splice claude check
```

`splice doctor` has a new **tools** section: Claude Desktop and its mode, Claude Code's managed settings for the Code tab, `agy` and `codex` with their Splice MCP sync, the Antigravity shim, Codex peer hooks, `seatd`, and systemd for the MCP hub. A missing `seatd` install is a warning when Desktop is enabled. These rows are OK, INFO or WARN only, so they never turn the exit code red. Each head your install still links prints a deprecation line with its replacement selector. `splice claude check` reports every way Claude Code still starts past the gateway and every model list it finds. It reads only, launches nothing, and ends on `one way, one list: claude on the Splice gateway` (exit 0) or `not yet one way, one list:` with what stands in the way (exit 1). `splice claude check --json` prints `one_way`, `one_list`, `starts` (each with `command`, `kind`, `path`, `gateway`, `gateway_list` and `why`) and `lists`. It lists three kinds of start: `claude` itself, each custom head whose command link is still in `~/.local/bin`, and each script on your PATH that runs Claude Code in front of the gateway (read as text, never run, and never edited). It also names every model list that would change a session's list: splice's own in a head's Claude folder (which retiring removes), and yours in `~/.claude`, a launcher's `CLAUDE_CONFIG_DIR` or Claude Code's managed settings (reported, never edited).

### The decision path

```mermaid
flowchart TD
    A["splice upgrade (run by 0.6.4)"] --> B{"0.7.0 check-config<br/>accepts splice.toml?"}
    B -->|"yes (warnings only)"| C["0.7.0 activated, daemon restarted, doctor run"]
    B -->|"no: findings printed,<br/>nothing changed"| D["fix by hand, or the 0.7.0 jar's<br/>check-config --fix"]
    D --> A
    C --> E["splice check-config --fix<br/>(move head values to providers)"]
    E --> F["splice setup --update"]
    F --> G{"Ready to drop<br/>custom heads?"}
    G -->|yes| H["splice claude retire --all"]
    G -->|not yet| I["Keep heads; each prints<br/>its /model selector"]
    H --> J["splice doctor · splice claude check"]
    I --> J
    J --> K{"Need 0.6.4 back?"}
    K -->|no| L["Done"]
    K -->|yes| M["restore heads, desktop off,<br/>remove 0.7.0-only keys"]
    M --> N["splice upgrade --rollback"]
```

## Breaking and behavioral changes

### Defaults that changed

| What you'll notice | Who it affects | What to do |
| --- | --- | --- |
| Head-held provider values are **warnings**, not refusals. | Every 0.6.4 file with `[heads.*]` | Optionally `splice check-config --fix` |
| Restart and upgrade **don't wait for compactions** by default, except where a restart would cut them | Scripts that relied on the full wait | Add `--wait` (or `?wait=1` on `POST /api/daemon/restart`) |
| Bare `splice login` opens the console's **Accounts** page; `--no-browser` prints its address | Scripts that ran bare `splice login` | Name the head: `splice login <head>` |
| `splice setup` no longer wraps plain `claude`; an existing wrap stays | New setups | Use `splice launch claude` beside it, or keep the wrap |
| LAN share is the **door alone**; per-command share addresses stop working | Machines that added another machine's command | Re-run `splice remote add http://<box>:<port> --as claude-remote` |
| **Antigravity is on** when `agy` is installed and signed in | Desktop users with `agy` | `[daemon] antigravity = false`, or the console switch |
| The **`ccdsession` mode is on**; other shipped modes are off | Door and head sessions | `[modes.ccdsession] on = false` to turn it off |
| Each provider lists its **newest models** (`latest`), not every model it offers | Anyone who picked an older model from `/model` or Desktop's picker | Name the model (it still runs), or switch the provider to `all` on the console's Gateway page |
| Console pages moved: `requests.html` and `usage.html` → `activity.html`, `models.html` → `providers.html`, `compare.html` → `providers.html?open=compare` | Bookmarks | Nothing; old addresses redirect with the query kept |
| Another lab's model id no longer repeats the lab: `claude-xai--4.7`, not `claude-xai--xai-4.7` | Pinned model ids | Nothing; old spellings still run |
| A turn-serving setting changed for one command in the console (concurrency, retry, reasoning) is written to the **provider's** table | Console users | Nothing; display and trace settings stay on the command |

### The gateway is one model list; heads are no longer supported

**What changed.** splice builds one catalog from what every provider in `splice.toml` serves and keeps it in `model-catalog.json` in the state directory. The catalog is rewritten at daemon start and on sign-in, sign-out or a provider-list change. Terminal `/model`, Desktop's picker, door discovery (`GET /door/v1/models`) and `splice claude` all read it. A `splice.toml` with no `[heads.*]` at all serves every provider. Claude models are listed under their own ids (`claude-opus-5-5`), and another lab's models under an id Claude's clients keep (`claude-codex--gpt-6.2-sol` is listed as `claude-oai--6.2-sol`). Old selectors keep working, and the built-in legacy prefixes (`claude-codex--`, `claude-grok--`, `claude-kimi--`, `claude-muse--`, `claude-openrouter--`, `claude-fireworks--`, `claude-deepseek--`) need no alias.

Heads are no longer supported. Type `claude` and `/model <selector>` for a head's model; every selector of today keeps working. A command an earlier release linked (`claudex`, `claude-grok`, …) is an old command, and no command writes a picker, allowlist, tier variables or model cache of its own any more. The commands below clear the old ones.

**Who is affected.** Everyone with `[heads.*]`. Nothing is cleared for you: an upgrade changes no lane and clears no old command by itself.

**What to do.** Put tier maps and windows on the provider, where the gateway reads them once the heads are gone. `splice check-config --fix` offers these moves; written by hand, a tier map looks like this:

```toml
[providers.codex]
pinned_model = "gpt-6-sol"
context_window = 272000
model_slots = { opus = "gpt-6-sol", sonnet = "gpt-5.6-terra", haiku = "gpt-6-luna", fable = "gpt-6-astra" }
```

Then try `claude` with `/model <selector>`, and clear the old commands when you are ready:

```bash
splice claude check                 # what still starts past the gateway, and every model list found
splice claude retire claudex        # one old command, by command or key (end its sessions first)
splice claude retire --all          # every old command not yet retired
splice claude restore claudex       # undo one
splice claude restore --all         # undo every recorded retirement
```

Retiring refuses a head with a live session and names the session. Otherwise it copies every file splice laid for the head into `<state>/head-backups/<key>/<timestamp>/` (with a `manifest.json`) **before** removing anything. Then it removes the command link, splice's files in the head's Claude folder, and splice's keys in that folder's `.claude.json`, and records the retirement in `<state>/command-retirements.json`. Sessions and transcripts stay. The head stays in `splice.toml`, its provider and login keep serving, and its models stay in `claude`'s list under the same selectors. Retiring the head plain `claude` runs on puts `claude` on the gateway. Restore puts each entry back exactly, refuses any path you changed since, and keeps the backup. `splice install`, `splice setup` and upgrades skip a retired command, and launching a retired command is refused with how to bring it back.

Both verbs print one `splice:` line per head and exit 0 only when every head you named was retired or restored (or already was), and 1 when any stayed as it was: a live session, a changed path, an unreadable backup or a name no head has. `retire --all` with nothing left to retire says so and exits 0. What the backup holds, per head:

| Backed up | Where |
| --- | --- |
| the command link in `~/.local/bin` | `<state>/head-backups/<key>/<timestamp>/` |
| every file and folder splice laid in the head's Claude folder (its `settings.json`, hook scripts, `commands/login.md`, the `/fast` and `/ultrafast` entries, and the links it made to items in your own `~/.claude`), and a copy of the folder's `.claude.json` before splice's keys (the picker cache, the custom-key approvals and the onboarding flag) are removed from it | the same folder, with a `manifest.json` naming each entry's original path, kind and SHA-256 (0600) |
| the record that the head is retired | `<state>/command-retirements.json` |

The backup is complete before anything is removed: a retirement that cannot finish its backup changes nothing. Files that are yours are never touched (the line `left as it is, not splice's:` names them). To undo, `splice claude restore <command|key>` or `--all`; a restore that finds a path changed since the retirement names it, leaves that head retired and changes nothing for it.

`splice add provider <file|https-url> [--check]` installs a team's published provider definition, checked as boot checks `splice.toml`. It isn't listed in `splice add`'s usage text. A provider can also have its own door command (`[door.commands.<name>]`) and old selector prefixes (`[door.selector_aliases]`). See [Providers and accounts](providers-and-accounts.md#custom-providers) and [Configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing).

### Side-by-side launchers and terminal launch profiles

**What changed.** `splice setup` no longer wraps plain `claude`. Your own `claude` and Claude Desktop stay on your personal account, and splice runs beside them:

```bash
splice launch claude                     # Claude Code on splice's door, beside your own claude
splice launch claude --profile work      # the same, over a filtered Claude folder of its own
splice launch claude-desktop             # a second, isolated "Claude (Splice)" Desktop
```

`splice launch claude` always runs on the door, whatever lane plain `claude` is on, and writes nothing into `~/.claude`. The optional `claude-splice` command starts the same door launch from the shell, with no seat and no availability check. `splice launch claude-desktop` starts the installed Desktop with its own profile (`~/.config/claude-splice` on Linux, `~/Library/Application Support/claude-splice` on macOS), leaving your own Desktop and its claude.ai sign-in alone. `splice launch claude` takes `--profile <name>`, `--model <model>`, `--name <seat>`, `--cwd <dir>` (or `--work-dir`), `--detach`, `--brief <text>`, `--json` (only with `--detach`), `--direct` and `--fail-if-exhausted`, and passes every other word, and everything after `--`, to Claude Code. `splice launch claude-desktop` takes no splice flags and passes its arguments to Desktop. The seat options need [`seatd`](getting-started.md#the-seatd-runtime); see [Door and launchers](door-and-launchers.md) for what each does.

A launch profile is a Claude folder of the profile's own, rebuilt from `~/.claude` before every launch (`~/.claude` is read, never written):

```toml
[launch.profiles.work]
dir = "~/.claude-work"         # default: ~/.splice/launch-profiles/<name>
keep_hooks = "own"             # "own", "all" or "none"
drop_hooks = ["SessionStart", "notify.sh"]
keep_plugins = ["code-review@claude-plugins-official"]
drop_blocks = ["team-notes"]
drop_names = ["team-", "old"]
```

Profiles are read at daemon start. Boot refuses a `dir` that is, holds or sits inside `~/.claude` or `~/.gemini`, a relative `dir`, or two profiles in one folder. Launch profiles are not Desktop profile sync (below).

Every launch on the door now sets what a head's launch sets: client timers, the window variables, `NO_PROXY`, and the starting model, written into the launch's `--settings` overlay. A model, tier or window left in `~/.claude/settings.json`'s `env` no longer wins on a door launch, so pass `--model` or use `/model` instead.

**Who is affected.** 0.6.4 setups that wrapped `claude` keep the wrap; `claude` stays on the door. No CLI verb removes the wrap.

**What to do.** To give plain `claude` back to your personal login, turn off **Send the claude command through splice** under **Providers → Anthropic** in the console. Then use `splice launch claude`, or let `splice setup --update` link `claude-splice`. See [Door and launchers](door-and-launchers.md).

### Claude Desktop on splice: full third-party mode

**What changed.** `splice desktop on` now puts all of Claude Desktop on splice (Chat, Cowork and the Code tab) in Desktop's third-party gateway mode, with nothing to paste. It writes splice's configuration into Desktop's `Claude-3p/configLibrary` and applies it. Desktop gets its key from `<state>/desktop-credential`, and no key is written into Desktop's files. `--model <id>` gives Desktop a starting model of its own again. 0.6.4's `on` printed five variables to paste into the Code tab; 0.7.0 has none.

```bash
splice desktop on            # in a terminal; offers to install `seatd` if missing
splice desktop               # mode, door, default model, picker, last turn
splice desktop off           # takes out exactly what on put in, and re-applies what was applied before
```

If `seatd` is missing, `on` asks whether to install it. When you decline or the install fails on a terminal, it offers three choices: retry the install, continue without `seatd` (Desktop is enabled, without the features that need it), or cancel and leave Desktop unchanged. When it can't ask (no terminal), it leaves Desktop unchanged. `--yes` does not grant consent to download it.

Quit Desktop completely and reopen it after `on`, `off` or an upgrade, because Desktop reads its configuration only at launch. Desktop on splice has no claude.ai sign-in: conversations stay on this computer, and Remote Control and Anthropic's cloud environments aren't offered. To keep claude.ai in your usual Desktop, use the side-by-side **Claude (Splice)** app instead. `on` refuses when Claude Desktop's own managed configuration exists (`/etc/claude-desktop/managed-settings.json` on Linux, Desktop's managed preferences on macOS). On a terminal that refusal opens a menu: launch the isolated Claude (Splice) app instead, use `splice launch claude`, or show the blocking path.

Other parts of the Desktop setup:

- **Managed `processWrapper`.** Antigravity in the Code tab and live model switches need Claude Code's managed settings to name splice's launcher (`processWrapper`), and the source that wins to set `parentSettingsBehavior` to `"merge"`; wherever managed settings exist, Desktop warns in every Code session unless it does. splice never changes that administrator-owned file unless you ask (`--install`, below). `splice desktop wrapper` shows both keys, reads the main file and its `managed-settings.d` drop-ins in the order Claude Code merges them, names for each key the last file that mentions it and what that file holds (a `null` there is reported as a value that is not text, which Claude Code takes as the key cleared), and names the places it could not read. It names the file to edit only where a key does not come out as wanted: the file holding a wrong value, or the main file for a key no file sets, on the condition that no unread place sets it; where both keys come out as wanted, it asks only for a check of the places it could not read. It gives the commands that create the file only where nothing is at its path and no drop-in was read, and asks for a restart only after a change:

  ```bash
  splice desktop wrapper --print    # bare "splice desktop wrapper" is the same
  splice desktop wrapper --check    # exit 0 when the merged managed files name splice's laid desktop-launch; its lines say the rest
  splice desktop wrapper --install  # merge both keys into the managed settings, with a backup
  ```

  Use one flag or the other, not two. `--install` merges only `processWrapper` and `parentSettingsBehavior: "merge"`, so no other key of the file changes. It first copies an existing file to `<file>.splice-backup-<timestamp>`, then writes directly when you can write the file and through `sudo` when you cannot. When the main file is unreadable or owned by an organization, or a drop-in overrides splice's keys, it writes `managed-settings.d/99-splice.json` instead, and when it cannot do either it prints the exact commands to run by hand and exits 1. It reports `already hold both Splice keys` and exits 0 when nothing needs to change. `splice setup`, `splice setup --update`, `splice desktop on` and `splice launch claude-desktop` offer the same install on a terminal. Restart Claude Desktop afterwards. The paths are `/etc/claude-code/managed-settings.json` (Linux), `/Library/Application Support/ClaudeCode/managed-settings.json` (macOS) and `C:\Program Files\ClaudeCode\managed-settings.json` (Windows). This is Claude Code's managed file, not Claude Desktop's.
- **Policy overrides.** Settings → **Claude Code Desktop Policy** in the console sets 28 Desktop keys (surfaces, effort, permissions, MCP, browser, import) over splice's defaults. A change applies when Desktop is reopened. Hand edits to splice's Desktop configuration were lost at the next `on`; make them here. The file is `~/.splice/state/desktop-policy-overrides.json`.
- **Profile sync.** Each time splice publishes its configuration, it fills Desktop's third-party profile with Splice's MCP servers (hosted ones through `<state>/desktop-mcp`), your missing MCP entries, preferences and extensions from your usual Desktop, and your `~/.claude/skills`. It only fills in; it never overwrites your own entries.
- **Session import.** Desktop keeps offering to import your Claude Code CLI sessions; accepting is your choice.

**Who is affected.** A Code tab set up in 0.6.4 by pasting variables ("standard" mode) keeps working until `on` or `off` replaces it.

**What to do.** Run `splice desktop on`, or accept **Move Claude Desktop from the older Code-tab door** in `splice setup --update`, then quit and reopen Desktop. If you run `splice desktop off` on an old standard door, it tells you to remove the five pasted variables yourself under **Claude Desktop → Settings → Claude Code → Environment variables** (`CLAUDE_CODE_USE_MANTLE`, `ANTHROPIC_BEDROCK_MANTLE_BASE_URL`, `AWS_BEARER_TOKEN_BEDROCK`, `CLAUDE_CODE_MAX_CONTEXT_TOKENS`, `CLAUDE_CODE_AUTO_MODE_SERVER`), because splice can't write that encrypted store. Windows support for `splice desktop on` and the side-by-side app isn't documented. See [Claude Desktop](claude-desktop.md).

### Antigravity (`agy`) in Claude Desktop

**What changed.** With Google's `agy` installed and signed in, the daemon asks it at start which models it offers. Desktop's picker then lists them as `claude-antigravity--*` rows in Chat and the Code tab, each with agy's own reasoning levels. These rows exist only in Desktop: they never appear in the terminal's `/model`, the LAN or team door, or a starting model.

- **Chat** on a Gemini model runs through the door on a pool of `agy acp` sessions, and Desktop's Chat tools reach agy through a local bridge.
- **The Code tab** on a Gemini model runs Google's unmodified `agy acp` through `seatd`, not on Claude Code. The bridge translates streaming replies, tool cards, permission prompts and Stop. It writes transcripts in Claude Code's format for Desktop's session history.
- **Live `set_model`**: with the managed `processWrapper` in place, `seatd` can switch a running Code-tab session between Claude Code, Gemini and Codex CLI (if selected for GPT) on the same session ID. The handoff loses context: messages, text and tool calls carry over, but thinking and tool results don't.
- **Subagents**: when agy delegates, Desktop draws a **Task** card and a subagent pane.
- **Autocomplete** lists your Claude Code skills and slash commands from `~/.claude` (or `CLAUDE_CONFIG_DIR`) and the project's `.claude` and `.agents` folders.
- **Harness routing**: Settings → **Desktop harnesses** chooses which program each Desktop family runs on. GPT runs on Claude Code through Splice by default, with Codex CLI as an opt-in entry in the map, and Antigravity can be switched on or off. `[harnesses.<id>]` declares an extra local ACP harness for the map only.

The Code-tab bridge does not read Google's sign-in store or send the Code tab's system prompt to agy. It reads limited local Gemini session and settings data for features such as history and MCP. Chat's system text goes to agy as the opening instructions. `desktop-sandbox` is a contributor tool under `tools/`, not a `splice` verb.

**Who is affected.** Desktop users with `agy` installed and signed in see the rows after the upgrade.

**What to do.** For Gemini in the Code tab, opt in to `seatd` and install the managed wrapper (above). If a Gemini submission reaches the Code-tab gateway instead of the bridge, the Code tab explains how to set it up. To sign agy in, run `agy acp --login` in a terminal, then `splice restart`. To keep agy out entirely:

```toml
[daemon]
antigravity = false
```

or turn it off in Settings → Desktop harnesses (once set, the console switch decides in place of the key until you reset it there). Either takes effect at the next daemon start. `splice doctor` reports `agy` and **antigravity shim** rows, and `splice install --all` re-lays the shim. See [Claude Desktop](claude-desktop.md).

### MCP: import, sync and pruning

**What changed.** splice can bring the MCP servers you already have in other apps into one Splice MCP registry it hosts and syncs. This is **opt-in**: nothing is imported until you ask.

```bash
splice mcp status                          # Splice MCP servers, connected and detected harnesses, what can be imported
splice mcp import                          # every source; or --from claude-code|claude-desktop|agy|codex and --server NAME
splice mcp sync --to agy,codex             # or --to claude, --to all; --import imports first
```

`splice mcp` works but is deliberately left out of `splice --help`. The sources it reads are `~/.claude.json`, Claude Desktop's `claude_desktop_config.json`, agy's `~/.gemini/config/mcp_config.json` and Codex's `config.toml`. The console's Settings → **MCP servers** has the same import and sync controls.

- **Sync** writes agy's and Codex's files in their own shapes, keeps your unrelated entries, and backs up each file first under `~/.splice/state/`. `--to claude` fills every Claude Desktop third-party profile that already exists.
- **Auto-sync.** Once a harness has been synced, the daemon keeps it in sync, re-syncing when `~/.claude.json`, the registry or an installed MCP service registration changes. A harness you never connected is never touched.
- **Pruning applies to agy only.** A server splice managed that is gone is removed; one splice never managed is removed only when it is demonstrably dead (an absolute command path or script that is gone). Codex sync only adds and updates.
- **URL key normalization is for Exa only.** An `https://mcp.exa.ai/...` URL carrying `?exaApiKey=` is rewritten so the key travels as an `x-api-key` header. Every other URL passes through unchanged.

**Who is affected.** Only people who opt in.

**What to do.** Nothing is required. To opt in, run the commands above or accept the MCP offer in `splice setup --update`. No verb disconnects a harness or undoes a sync, so restore from the backups under `~/.splice/state/` by hand if needed. See [MCP hub and sync](mcp-hub-and-sync.md).

### Console Accounts, `/login` and Codex peer hooks

**What changed.** Sign-in now happens in one place, the console's **Accounts** page:

- Bare `splice login` opens it (`--no-browser` prints its address; on Linux with no `DISPLAY` or `WAYLAND_DISPLAY` it prints instead of opening a browser). In 0.6.4 bare `splice login` picked the only sign-in head or asked which. `splice login <head>` and `splice login <server>` are unchanged, and `splice login <claude-head>` without `--label` now runs the same Claude Code sign-in the console runs.
- `/login` (and `/splice:login`) in a `claude` session on the door, and in an Antigravity session in Desktop, opens Accounts before the turn reaches a model.
- Door launches also stage hooks for `/fast` and `/ultrafast` on ChatGPT models and a session-start hook for Teams binding.

splice can now write `~/.codex/hooks.json` (or `$CODEX_HOME/hooks.json`) itself: `SessionStart` and `UserPromptSubmit` run `splice peer codex attach`, and `SessionEnd` runs `splice peer codex detach`. Hooks written by hand from 0.6.4's `docs/peers.md` that match exactly are reported current. Older shapes are offered a migration, with the file backed up to `hooks.json.bak` first. An unreadable file is never overwritten.

**Who is affected.** Scripts that ran bare `splice login`, and Codex users with hand-written peer hooks.

**What to do.** Change scripts to name the head. For Codex, run `splice setup --update` and accept **Migrate Codex peer hooks**. The `codex peer hooks` row in `splice doctor` shows the state. There is no separate hook verb; the migration happens only in `splice setup` and `splice setup --update`. See [Providers and accounts](providers-and-accounts.md#one-place-to-sign-in-console-accounts) and [Peers and harnesses](peers-and-harnesses.md).

### Team Server Mode

**What changed.** Existing `[server]` keys are still supported, and every `spk_…` key keeps working. If `splice check-config` reports that a served head command matches another provider's key, rename either the command or the provider key before starting 0.7.0. 0.7.0 adds:

- **The team door.** The keyed listener answers `POST /door/v1/messages`, `POST /door/v1/messages/count_tokens` and `GET /door/v1/models` with a person's key. Allowlists, caps, budgets and the ledger apply to the provider the model resolves to. `[server] commands` may name a provider key. The `/<command>/` routes keep working beside the door.
- **Keys.** `[server] key_prefix` (default `"spk_"`) brands new keys, which stay 40 characters; a key the server minted keeps working under any prefix it was minted with. A key imported from another gateway may keep its own shape: a prefix of 4 to 64 letters, digits, `_` and `-`, and a presented key of 16 to 256 printable characters, verified by the SHA-256 of the whole key. `POST /server/api/keys/import` imports a key from its hash without the secret ever traveling, with an optional `team` and `device` label ([Key format and import](team-server-mode.md#key-format-and-import)). Key-shaped text in headers and query strings is hash-checked, and only real server keys are withheld from upstream. A gateway turn never forwards the caller's own credential.
- **`admin_cidrs`** restricts the listener's admin routes to the listed addresses.
- **Forward auth.** `[server.forward_auth]` makes `/server/forward-auth` a reverse proxy's auth check for your dashboards. With `browser_origin`, browsers sign in through `[server.signin]`'s OIDC and get signed `__Host-` cookies. A server restart ends every browser session. `[server.signin] hosted_domain` adds a Workspace domain check.
- **Client distribution.** `[server.client] download_url` lets a new laptop join through the [HTTPS bootstrap](team-server-mode.md#client-distribution). The server serves only the bootstrap script; the release files live at your HTTPS URL.
- **Audit log.** Every admin action goes to `<state>/server/audit.jsonl`. Read it with `splice server audit [--tail N] [--json]`.
- **Durable state snapshots.** `[server.backup]` snapshots keys, people, budgets, the ledger, the audit log and cost-meter intervals to a folder or an S3-compatible bucket, and restores them on a fresh disk. `splice server backup --now` takes one at once.
- **The console's Server page** mints and revokes keys, sets people, teams and budgets, shows usage and the audit log, and triggers a backup.
- **OTLP relay (new in 0.7.0).** `[server.telemetry] forward_to` relays each person's Claude Code telemetry to your collector, stamped with identity. `[server.telemetry.identity_attributes]` renames the person, email and team attributes.
- **Zero-cut restarts and long drains.** `[server] drain_seconds` (up to 900 seconds by default, `drain_max_seconds` moves that bound) lets answers already begun finish before the listener closes, and under `splice.service` the team listener is handed to the new daemon through systemd socket activation (`splice-server.socket`), so the new daemon takes new turns while the old one finishes its own. See [Pool limits, draining and stalled streams](team-server-mode.md#pool-limits-draining-and-stalled-streams).
- **Upstream state and readiness.** `[server.state]` reads a file, a URL or a command that reports an upstream `up`, `starting` or `off`, and a turn on a `starting` or `off` upstream is refused with a 503 and `Retry-After` before it reaches the model. See [External upstream state and readiness](team-server-mode.md#external-upstream-state-and-readiness).
- **`metrics_prefix`** (default `"splice_server_"`) renames the admin Prometheus scrape's metrics.
- **External cost meters.** `[server.cost_meters.<name>]` bills a GPU box, storage or a worker by the hour, for confirmed running intervals only.

**Who is affected.** Team server operators; each addition is opt-in.

**What to do.** Nothing is required. To move a server to a new disk, set `[server.backup]`, run `splice server backup --now` on the old machine, and let the new one restore on first start. See [Team server mode](team-server-mode.md) and [Configuration reference](configuration-reference.md#server-mode).

### Splice Modes

**What changed.** A mode is a folder under `modes/` built into the jar. It gives the model a set of tools that splice answers itself, on Anthropic, Chat Completions and Responses providers. Modes ship on or off by default:

| Mode | Kind | Default | What it does |
| --- | --- | --- | --- |
| `ccdsession` | door | **on** | `ccd_session` tools for suggested tasks and chapters, shown on the console's Sessions page; door and head sessions, not Desktop's own |
| `template` | door | off | A sample door mode |
| `templateapp` | mcp | off | A sample MCP App |
| `tableapp` | mcp | off | Turns a Markdown table into a sortable MCP App page |
| `visual` | mcp | **on** in Claude Desktop only | Lets the model draw charts, diagrams, small tools and whole pages in clients that draw MCP Apps |

A mode can hook the door at six moments: `session_start`, `before_tool_call`, `after_tool_call`, `on_stop`, `request` and `response`. An `mcp` mode is served by the daemon at `/mcp/<server>` and handed to launches as an extra MCP config. Turn modes on and off in Settings → **Splice Mods** (per command, and for `visual` also for every session), through `splice setup --update` (it offers the modes that are off), or in `splice.toml` (the table is keyed by the mode's folder name):

```toml
[modes.ccdsession]
on = false

[modes.tableapp]
on = true
```

**Who is affected.** Door and head sessions get the `ccd_session` tools unless you turn the mode off. If Claude Desktop runs on the gateway, the first start of the new version gives it an MCP server named `visual`, with three tools (`read_me`, `show_widget`, `html_render`) that let the model draw charts, diagrams and pages in the conversation. Terminal sessions do not get it, since a terminal draws nothing.

**What to do.** Nothing is required. To turn `visual` off in Claude Desktop, choose **Off** on its **Every session** switch in Settings → **Splice Mods**, or add these two lines to `splice.toml` and run `splice restart` (the daemon reads a hand edit only when it starts):

```toml
[modes.visual]
on = false
```

The console's switch takes effect at once, with no restart. Either way, quit Claude Desktop and reopen it: it reads its MCP servers only when it starts. `on = true` (or **On**) gives `visual` to every session, terminals included, for a machine with an app that draws from a session's transcript; **Default**, or deleting the table, puts it back on in Claude Desktop only. A per-head switch (`heads = { <head> = false }`) applies to heads declared in `splice.toml`; for a provider served without a head, rely on `on`. See [Modes and extensions](modes-and-extensions.md) and [`modes/README.md`](../../modes/README.md).

### LAN share is the door alone

**What changed.** `splice share on` puts this machine's **door** on its LAN, with no per-command addresses. `splice share status` prints the door address, how many models it serves, the one line to run on another machine, and the variables a Claude Code without splice can use. `splice remote add` refuses an address that names one command or asks for a login (`?auth=`) or a model list (`?models=`).

**Who is affected.** Machines that added a per-command share from another machine.

**What to do.** Nothing changes on the sharing machine. On each client, re-add the door. A leftover `[remote.<command>]` still loads, and use a free alias alongside your personal Claude:

```bash
splice remote add http://devbox.lan:3097 --as claude-remote
```

Sharing has no login, token or encryption, so share only on a network you trust. See [Door and launchers](door-and-launchers.md).

### Compaction and tool-result repairs

- **Compaction against a known ceiling only.** splice's pre-flight no longer refuses a compaction request against the client's compaction target. It refuses one only when the request exceeds a known maximum (a published or configured `max_context_window`). A model with no known ceiling is not refused. Ordinary first requests are still checked against the serve window.
- **Empty error tool results.** On the Anthropic passthrough, a `tool_result` with `is_error: true` and no content is sent as `"Tool failed with no output."`, so resuming a session with an old empty failure is no longer rejected upstream.
- **Retry-After.** An overload answer carries `Retry-After` in whole seconds, rounded up, so Claude Code and Desktop back off correctly.

None of these needs any action. See [Architecture and troubleshooting](architecture-and-troubleshooting.md#long-session-reliability).

## After the upgrade

- [ ] `splice version` prints `splice 0.7.0`.
- [ ] `splice check-config` exits 0. Warnings are fine; `--fix` moves the ones that are safe to move when you're ready. A value that sibling heads on one provider disagree on is not moved: set the value you want in the provider's table yourself, or leave the warning.
- [ ] `splice doctor` is green, and its tools rows read as you expect.
- [ ] `claude`, then `/model`, lists every signed-in provider, each with its newest models (the `latest` default; the console's Gateway page lists more or fewer).
- [ ] Each head you still use prints its replacement selector, and `splice claude check` reports what still starts past the gateway.
- [ ] `splice setup --update` has offered what you want: `seatd`, launchers, Desktop, the managed policy, MCP, Codex hooks, modes, auto-update.
- [ ] `seatd`, if you opted in: `splice doctor` shows `seatd` as `installed (0.1.0)`, and `splice session list` answers.
- [ ] Claude Desktop, if you use it: after `splice desktop on`, Desktop was quit fully and reopened, and `splice desktop` shows mode `app`.
- [ ] Gemini in the Code tab, if you want it: `splice desktop wrapper --check` exits 0 (the launcher is laid and the managed files it read name it) and asks for no edit: its `what to do:` line, if it prints one, is only the check of the places it did not read. So the files it read give both keys as on the `wanted:` line, `parentSettingsBehavior` to `"merge"` included, and you have checked that the places it names set neither key to another value.
- [ ] Other machines using your LAN share have re-run `splice remote add http://<box>:<port> --as claude-remote`.
- [ ] Scripts that ran bare `splice login`, or relied on restart waiting for every compaction, are updated.
- [ ] Team servers: `splice server audit` answers, and any new `[server]` tables pass `splice check-config`.

## Roll back to 0.6.4

### How releases are kept

Releases live under `~/.local/share/splice/releases/<version>/`, with two links: `releases/current` and `releases/previous`. The live jar points into `current`. Each upgrade makes the release you left `previous` and prunes every other release, so **exactly one** rollback target is kept; rolling back twice doesn't reach 0.6.3.

### What `splice upgrade --rollback` does

```bash
splice upgrade --rollback     # also takes --wait or --now; never --to
```

1. Prints `splice upgrade --rollback: <installed> -> <previous>`. With no `previous` link it refuses: "no previous release to roll back to".
2. In 0.7.x, runs the **previous** release's own `check-config` on your current `splice.toml` before anything stops. If 0.6.4 would refuse the file, the rollback refuses, changes nothing and prints every finding. 0.6.4 has no fix session, so none is offered.
3. With `--wait`, waits for in-flight work first.
4. Activates the previous release, records the release you left in `<state>/upgrade-rejected` so auto-update skips it, refreshes `splice.service`, restarts the daemon and runs `splice doctor`.

**What it restores.** The previous release's jar (the live `splice.jar` link), its launch shim, and on Linux x86-64 its MCP hub pair, with `releases/current` and `releases/previous` pointing at the right releases. The change is one transaction: when any step fails, every pointer is put back and the output names the one it could not. If you had edited the 0.7.0 launch shim, your edit is saved beside that release as `splice-launch.edited` and is not active.

**What it does not restore or remove.** Your `splice.toml` and its backups, credentials and sign-ins, state and transcripts, the `seatd` bundle, everything 0.7.0 laid for Desktop and for MCP sync, and the retirement backups. [What a rollback leaves behind](#what-a-rollback-leaves-behind) lists them, and [Before you roll back](#before-you-roll-back) says what to undo first.

### Before you roll back

Starting in 0.8.0 the upgrade command offers to comment out settings an older release does not know, after testing a copy and before it switches. It backs up the file first. See [upgrade and rollback choices](cli-reference.md) for `--set-aside`, `--leave-out-broken` and `--unchecked`. On 0.7.x, use the manual procedure below.

Save a copy of your current `splice.toml` and have your pre-upgrade copy ready to restore before running the rollback. If `check-config --fix` changed the file during the upgrade, its first backup may be in `<state>/config-backups/` (normally `~/.splice/state/config-backups/`).

0.6.4 cannot undo what 0.7.0 laid down. While still on 0.7.0, run:

```bash
splice claude restore --all     # 0.6.4 has no restore verb; retired heads would stay removed
splice desktop off              # 0.6.4 can't remove the third-party configuration or its helpers
```

Restore the pre-upgrade `splice.toml`. If you don't have it, use the table below to remove 0.7.0-only settings and put any value `--fix` moved to a provider back on its head. The rollback runs 0.6.4's own configuration check before it changes anything:

```bash
splice upgrade --rollback
```

Compatibility with the 0.6.4 configuration schema (the rollback prints the exact findings for your file):

| 0.7.0-only content in `splice.toml` | 0.6.4 says |
| --- | --- |
| A provider-only file with no `[heads.*]` | Accepted |
| `[daemon] antigravity` | `daemon.antigravity … is not a splice.toml setting; remove the line` |
| `[providers.<key>]` `pinned_model`, `model_slots`, `context_window`, `overrides`, `system_prompt`, `system_prompt_file`, `system_prompt_mode`, `picker`, `served_window`, `ca_file`, `error_messages` | `providers.<key>.<name> … is not a splice.toml setting` |
| `auth = { kind = "command", credential_command = …, login_command = … }` | "the file cannot be decoded" |
| `max_output_tokens` on a provider's model rows | `providers.<key>.models.max_output_tokens … is not a splice.toml setting` |
| `picker` on a head, `readable` under `[heads.<key>.claude]` | `… is not a splice.toml setting` |
| `[door]`, `[door.commands.<name>]`, `[door.selector_aliases]` | "the file cannot be decoded" |
| `[launch.profiles.<name>]` | "the file cannot be decoded" |
| `[harnesses.<id>]` | "the file cannot be decoded" |
| `[modes.<name>]` | "the file cannot be decoded" |
| `[server]` `admin_cidrs`, `key_prefix`, `metrics_prefix`, `drain_seconds`, `stream_idle_seconds`; `[server.signin] hosted_domain` | `server.<name> … is not a splice.toml setting` |
| `[server.limits]` `inflight_total`, `inflight_per_upstream`, `busy_status`, `busy_retry_after`, `busy_message` | Unknown settings; remove these keys, not the whole table |
| `[server.client]` `download_url`, `version_header`, `outdated_status`, `outdated_message`, `checkin` | Unknown settings; remove these keys, not the whole table |
| `[server.aliases]` | Unsupported table; remove it entirely |
| `[server.forward_auth]`, `[server.backup]`, `[server.telemetry]` (and its `identity_attributes`), `[server.cost_meters.<name>]` | "the file cannot be decoded" |

"The file cannot be decoded" names no line, so search for the table yourself.

#### What a rollback leaves behind


- MCP entries splice synced into agy, Codex and Desktop stay; 0.6.4 neither syncs nor prunes them. The backups are under `~/.splice/state/`.
- A migrated `~/.codex/hooks.json` keeps its new shape; the old file is `hooks.json.bak`.
- The side-by-side profile folder, the Antigravity shim and 0.7.0's state files stay on disk; 0.6.4 doesn't use them.
- The `seatd` bundle in `~/.local/share/splice/seatd/`, its two links in `~/.local/bin` and the record `~/.splice/state/seatd.json` stay; 0.6.4 does not use them. Remove them by hand if you want them gone ([Uninstall and reinstall](getting-started.md#uninstall-and-reinstall)).
- Claude Code's managed settings keep the `processWrapper` and `parentSettingsBehavior` keys, which `splice desktop wrapper --install` merged (the backup sits beside the file as `<file>.splice-backup-<timestamp>`).
- The retirement backups under `<state>/head-backups/` and `<state>/command-retirements.json` stay, and `<state>/upgrade-rejected` now names the release you left, so auto-update does not install it again.

### Returning to 0.7.0

```bash
splice upgrade --to v0.7.0
```

An explicit `--to` installs a release listed in `upgrade-rejected` and takes it off the list. Auto-update skips a rejected release, but a newer release is still offered.

## Uninstall and clean reinstall

Use this when an upgrade or a rollback leaves an install you would rather rebuild. It keeps your configuration unless you remove it.

1. Stop your `seatd` seats with `splice session list` and `splice session stop <name>`; uninstalling does not stop them.
2. `splice uninstall`. It removes every command link in `~/.local/bin` (a wrapped `claude` is put back on Claude Code unless you choose `--keep-claude`), the systemd user units on Linux, Splice's `/login`, the bundled plugin files, the `Claude (Splice)` app launcher and what `splice desktop on` changed in Claude Desktop. It leaves the jar, your topology, keys, sign-ins, state and the `seatd` bundle.
3. To keep nothing, move `~/.local/share/splice`, `~/.config/splice` and `~/.splice` to the trash as [Clean uninstall](disk-and-privacy.md#clean-uninstall) lists them, and remove the two `seatd` links if `ls -l ~/.local/bin/seatd ~/.local/bin/seat` shows they point into the folder you removed.
4. Install again with the one-liner from [Getting started](getting-started.md#install-a-release). With your configuration kept it ends on `splice setup --update`; on a clean machine it ends on `splice setup`.

[Uninstall and reinstall](getting-started.md#uninstall-and-reinstall) has the commands.

## Compatibility

splice follows SemVer and is still `0.x`. A patch release (0.7.0 → 0.7.1) never breaks what is
listed below. A minor release (0.6 → 0.7) may, and when it does its [CHANGELOG](../../CHANGELOG.md)
entry says so under "Upgrading", with the steps.

What stays stable across releases, and the check that holds it:

| Contract | Held by |
| --- | --- |
| `splice.toml` keys | build tests parse the example configuration and reject unknown keys |
| where state and credentials live | the `StatePaths` header; a pre-0.4 install keeps `~/.claude-codex/state` |
| the `splice` verbs | a build test checks that every shipped verb still parses |
| the Anthropic `/v1` surface every head serves | saved request and reply fixtures checked byte for byte |
| [shared Responses conversion and executor isolation](../architecture/responses-conversion.md) | `SharedResponsesContractTest` and the behavioral checks named in that contract |
| `splice doctor --json` | its `schema_version` (1); a breaking change bumps it |
| the `/api/*` payload fields | build tests pin each payload's fields |

Not a contract: log wording, the format of files under the state directory,
and the Kotlin module API (splice publishes no library).

**Claude Code.** Each release is tested against one Claude Code version in a fresh-machine e2e.
When a session runs a newer version, `splice doctor`, `splice status` and
the status line say so.

**Security fixes** land on the latest release only. Report a vulnerability privately, as
[SECURITY.md](../../.github/SECURITY.md) describes.

## Related pages

- [Wiki home](README.md)
- [Getting started](getting-started.md)
- [Providers and accounts](providers-and-accounts.md)
- [Door and launchers](door-and-launchers.md)
- [Claude Desktop](claude-desktop.md)
- [Console and sessions](console-and-sessions.md)
- [MCP hub and sync](mcp-hub-and-sync.md)
- [Peers and harnesses](peers-and-harnesses.md)
- [Team server mode](team-server-mode.md)
- [Modes and extensions](modes-and-extensions.md)
- [Configuration reference](configuration-reference.md)
- [CLI reference](cli-reference.md)
- [Disk and privacy](disk-and-privacy.md)
- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
